using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Channels;
using Conduit.App.Services;
using Conduit.Core.Models;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;
using Conduit.Core.Storage;
using Xunit;

namespace Conduit.Core.Tests;

public sealed class FileTransferTests
{
    [Fact]
    public async Task ConcurrentTransfersAndEmptyFilesPublishWithoutOverwritingAndRequireAcknowledgements()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var first = f.Source("first", "資料.bin", RandomNumberGenerator.GetBytes(2 * 1024 * 1024 + 57));
        var second = f.Source("second", "資料.bin", RandomNumberGenerator.GetBytes(81 * 1024 + 23));
        var empty = f.Source("third", "empty.dat", []);
        var existing = Path.Combine(f.Destination, "資料.bin");
        File.WriteAllText(existing, "existing");
        var send = Task.WhenAll(f.Sender.SendFileAsync(sender, first), f.Sender.SendFileAsync(sender, second),
            f.Sender.SendFileAsync(sender, empty));
        var results = new List<Packet>();
        for (int i = 0; i < 3; i++) results.Add(await f.NextAsync(PacketType.FileResult));
        Assert.All(results, result => Assert.True(result.GetBool("ok")));
        Assert.False(send.IsCompleted);
        Assert.Contains(f.SenderProgress, p => p.State == TransferState.Verifying);
        Assert.DoesNotContain(f.SenderProgress, p => p.State == TransferState.Completed);
        Assert.Equal("existing", File.ReadAllText(existing));
        Assert.Empty(Directory.GetFiles(f.Destination, "*.part"));
        var downloads = Directory.GetFiles(f.Destination).Where(path => path != existing).ToArray();
        Assert.Equal(3, downloads.Length);
        foreach (var source in new[] { first, second, empty })
        {
            var expected = SHA256.HashData(File.ReadAllBytes(source));
            Assert.Single(downloads, path => SHA256.HashData(File.ReadAllBytes(path)).SequenceEqual(expected));
        }
        foreach (var result in results) f.Sender.HandlePacket(result, sender);
        await send.WaitAsync(f.Token);
        Assert.Equal(3, f.SenderProgress.Count(p => p.State == TransferState.Completed));
    }

    [Theory]
    [InlineData("wrong-hash")]
    [InlineData("wrong-size")]
    [InlineData("duplicate")]
    [InlineData("missing")]
    [InlineData("reordered")]
    [InlineData("malformed")]
    public async Task InvalidControlTransfersFailAndDiscardThePartialFile(string mode)
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var id = await f.OfferAsync(sender, 4);
        if (mode is "wrong-hash" or "wrong-size" or "duplicate")
            await sender.SendAuthenticatedAsync(Chunk(id, 0, "AQIDBA=="), f.Token);
        switch (mode)
        {
            case "duplicate":
                await sender.SendAuthenticatedAsync(Chunk(id, 0, "AQIDBA=="), f.Token);
                break;
            case "reordered":
                await sender.SendAuthenticatedAsync(Chunk(id, 1, "AQIDBA=="), f.Token);
                break;
            case "malformed":
                await sender.SendAuthenticatedAsync(Chunk(id, 0, "!!!"), f.Token);
                break;
            default:
                await sender.SendAuthenticatedAsync(Message(PacketType.FileComplete, id, p =>
                {
                    p["size"] = mode == "wrong-size" ? 3 : 4;
                    p["chunks"] = 1;
                    p["sha256"] = mode == "wrong-hash" ? new string('0', 64) :
                        Convert.ToHexStringLower(SHA256.HashData(new byte[] { 1, 2, 3, 4 }));
                }), f.Token);
                break;
        }
        var response = await f.NextAsync(PacketType.FileResult);
        Assert.False(response.GetBool("ok", true));
        Assert.Equal("integrity", response.GetString("reason"));
        Assert.Empty(Directory.GetFiles(f.Destination));
        Assert.DoesNotContain(f.ReceiverProgress, p => p.Done);
    }

    [Fact]
    public async Task UnsolicitedAndReplayedStreamProofsCannotClaimAnOffer()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var unknown = Guid.NewGuid().ToString("N");
        using (var socket = await f.RawAsync(unknown))
            Assert.Equal(0, await socket.GetStream().ReadAsync(new byte[1], f.Token));

        var id = await f.OfferAsync(sender, 4, raw: true);
        byte[] grant = Convert.FromHexString(f.Accepted!.GetString("grant")!);
        byte[] firstProof;
        using (var socket = await f.RawAsync(id))
        {
            var stream = socket.GetStream();
            var context = await ContextAsync(stream);
            firstProof = sender.DeriveVerifiedFileKey("Conduit/4 file sender proof"u8, context);
            await stream.WriteAsync(new byte[32], f.Token);
            Assert.Equal(0, await stream.ReadAsync(new byte[1], f.Token));
        }
        using (var socket = await f.RawAsync(id))
        {
            var stream = socket.GetStream();
            var context = await ContextAsync(stream);
            Assert.NotEqual(firstProof, sender.DeriveVerifiedFileKey("Conduit/4 file sender proof"u8, context));
            await stream.WriteAsync(firstProof, f.Token);
            Assert.Equal(0, await stream.ReadAsync(new byte[1], f.Token));
        }

        using (var socket = await f.RawAsync(id))
        {
            var stream = socket.GetStream();
            var context = await ContextAsync(stream);
            await stream.WriteAsync(sender.DeriveVerifiedFileKey("Conduit/4 file sender proof"u8, context), f.Token);
            var proof = new byte[32];
            await stream.ReadExactlyAsync(proof, f.Token);
            Assert.Equal(sender.DeriveVerifiedFileKey("Conduit/4 file receiver proof"u8, context), proof);
            using var records = new FileStreamService.Records(stream,
                sender.DeriveVerifiedFileKey("Conduit/4 file records"u8, context), FileTransferLimits.MaxBlock, sending: true);
            byte[] data = [1, 2, 3, 4];
            await records.WriteAsync(data, f.Token);
            await records.WriteAsync(SHA256.HashData(data), f.Token);
        }
        Assert.True((await f.NextAsync(PacketType.FileResult)).GetBool("ok"));
        using (var replay = await f.RawAsync(id))
            Assert.Equal(0, await replay.GetStream().ReadAsync(new byte[1], f.Token));
        await f.SendOfferAsync(sender, id, 4, raw: true);
        Assert.Single(Directory.GetFiles(f.Destination));

        async Task<byte[]> ContextAsync(Stream stream)
        {
            var challenge = new byte[32];
            await stream.ReadExactlyAsync(challenge, f.Token);
            return FileStreamService.Context(id, grant, challenge);
        }
    }

    [Fact]
    public async Task ExpiredOffersRejectLaterStreamsAndRemoveTheirPartials()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture(new(IdleTimeout: TimeSpan.FromSeconds(1)));
        var sender = await f.StartAsync();
        var id = await f.OfferAsync(sender, 4, raw: true);
        Assert.Equal("timeout", (await f.NextAsync(PacketType.FileResult)).GetString("reason"));
        Assert.Empty(Directory.GetFiles(f.Destination));
        using var socket = await f.RawAsync(id);
        Assert.Equal(0, await socket.GetStream().ReadAsync(new byte[1], f.Token));
    }

    [Theory]
    [InlineData("checksum")]
    [InlineData("trailing")]
    [InlineData("truncated")]
    public async Task RawIntegrityFailuresDiscardPartials(string mode)
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var id = await f.OfferAsync(sender, 4, raw: true);
        byte[] grant = Convert.FromHexString(f.Accepted!.GetString("grant")!);
        using (var socket = await f.RawAsync(id))
        {
            var stream = socket.GetStream();
            var challenge = new byte[32];
            await stream.ReadExactlyAsync(challenge, f.Token);
            var context = FileStreamService.Context(id, grant, challenge);
            await stream.WriteAsync(sender.DeriveVerifiedFileKey("Conduit/4 file sender proof"u8, context), f.Token);
            var proof = new byte[32];
            await stream.ReadExactlyAsync(proof, f.Token);
            Assert.Equal(sender.DeriveVerifiedFileKey("Conduit/4 file receiver proof"u8, context), proof);
            using var records = new FileStreamService.Records(stream,
                sender.DeriveVerifiedFileKey("Conduit/4 file records"u8, context), FileTransferLimits.MaxBlock, sending: true);
            byte[] data = [1, 2, 3, 4];
            await records.WriteAsync(data, f.Token);
            if (mode != "truncated")
                await records.WriteAsync(mode == "checksum" ? new byte[32] : SHA256.HashData(data), f.Token);
            if (mode == "trailing") await records.WriteAsync(data, f.Token);
            socket.Client.Shutdown(SocketShutdown.Send);
        }
        Assert.False((await f.NextAsync(PacketType.FileResult)).GetBool("ok", true));
        Assert.Empty(Directory.GetFiles(f.Destination));
        Assert.DoesNotContain(f.ReceiverProgress, p => p.Done);
    }

    [Fact]
    public async Task BothCancellationDirectionsAndDisconnectCleanPartials()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var fromSender = await f.OfferAsync(sender, 4);
        await sender.SendAuthenticatedAsync(Chunk(fromSender, 0, "AQI="), f.Token);
        await sender.SendAuthenticatedAsync(Message(PacketType.FileCancel, fromSender, b =>
        {
            b["sending"] = true;
            b["failed"] = false;
        }), f.Token);
        var cancelled = await f.NextProgressAsync(TransferState.Cancelled);
        Assert.Equal("Cancelled by peer", cancelled.Reason);
        Assert.Empty(Directory.GetFiles(f.Destination));

        var fromReceiver = await f.OfferAsync(sender, 4);
        var ui = f.ReceiverProgress.Last(p => p.State == TransferState.Accepted);
        f.Receiver.Cancel(ui.Id);
        var notification = await f.NextAsync(PacketType.FileCancel);
        Assert.Equal(fromReceiver, notification.GetString("transferId"));
        Assert.False(notification.GetBool("sending", true));
        Assert.Empty(Directory.GetFiles(f.Destination));

        var interrupted = await f.OfferAsync(sender, 4);
        await sender.SendAuthenticatedAsync(Chunk(interrupted, 0, "AQI="), f.Token);
        var offline = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        f.Right.PeerDisconnected += (_, _) => offline.TrySetResult();
        await f.Left.DisconnectAsync(f.Right.Self.DeviceId);
        await offline.Task.WaitAsync(f.Token);
        var failed = await f.NextProgressAsync(TransferState.Failed);
        Assert.Equal("Connection ended", failed.Reason);
        Assert.Empty(Directory.GetFiles(f.Destination));
        var replacement = await f.ReconnectAsync();
        Assert.NotSame(sender, replacement);
        await replacement.SendAuthenticatedAsync(Chunk(interrupted, 1, "AwQ="), f.Token);
        Assert.Empty(Directory.GetFiles(f.Destination));
    }

    [Fact]
    public async Task DiskAndPendingLimitsRejectBeforeCreatingAnotherPartial()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using (var f = new Fixture(new(FreeSpaceReserve: long.MaxValue)))
        {
            var sender = await f.StartAsync();
            await f.SendOfferAsync(sender, Guid.NewGuid().ToString("N"), 1);
            Assert.Equal("disk-space", (await f.NextAsync(PacketType.FileResult)).GetString("reason"));
            Assert.Empty(Directory.GetFiles(f.Destination));
        }
        await using (var f = new Fixture(new(PendingOffers: 1)))
        {
            var sender = await f.StartAsync();
            await f.OfferAsync(sender, 4);
            await f.SendOfferAsync(sender, Guid.NewGuid().ToString("N"), 4);
            Assert.Equal("busy", (await f.NextAsync(PacketType.FileResult)).GetString("reason"));
            Assert.Single(Directory.GetFiles(f.Destination, "*.part"));
        }
    }

    [Fact]
    public async Task AStorageWriteFailureRemovesThePartialAndSendsAFailureResult()
    {
        if (!OperatingSystem.IsWindows()) return;
        await using var f = new Fixture();
        var sender = await f.StartAsync();
        var id = await f.OfferAsync(sender, 4);
        var session = Assert.IsType<PeerConnection>(f.Right.AuthenticatedSessionFor(f.Left.Self.DeviceId));
        var transfer = Assert.IsType<FileTransferService.Transfer>(f.Receiver.Find(session, id, sending: false));
        lock (transfer.Gate) transfer.Output!.Dispose();
        await sender.SendAuthenticatedAsync(Chunk(id, 0, "AQIDBA=="), f.Token);
        Assert.Equal("storage", (await f.NextAsync(PacketType.FileResult)).GetString("reason"));
        Assert.Empty(Directory.GetFiles(f.Destination));
    }

    [Fact]
    public async Task ReorderedOrReplayedRawRecordsFailAuthenticationAndLengthsAreBounded()
    {
        var key = RandomNumberGenerator.GetBytes(32);
        using var wire = new MemoryStream();
        using var sender = new FileStreamService.Records(wire, key.ToArray(), 1024, sending: true);
        await sender.WriteAsync(new byte[] { 1 }, CancellationToken.None);
        await sender.WriteAsync(new byte[] { 2 }, CancellationToken.None);
        var data = wire.ToArray();
        using var reordered = new MemoryStream(data[21..].Concat(data[..21]).ToArray());
        using var receiver = new FileStreamService.Records(reordered, key.ToArray(), 1024);
        await Assert.ThrowsAnyAsync<CryptographicException>(() => receiver.ReadAsync(1024, 1, CancellationToken.None));
        using var replayed = new MemoryStream(data[..21].Concat(data[..21]).ToArray());
        using var other = new FileStreamService.Records(replayed, key.ToArray(), 1024);
        Assert.Equal(1, (await other.ReadAsync(1024, 1, CancellationToken.None)).Span[0]);
        await Assert.ThrowsAnyAsync<CryptographicException>(() => other.ReadAsync(1024, 1, CancellationToken.None));
        using var oversized = new MemoryStream(new byte[] { 0, 0, 4, 1 });
        using var capped = new FileStreamService.Records(oversized, key.ToArray(), 1024);
        await Assert.ThrowsAsync<InvalidDataException>(() => capped.ReadAsync(1024, 1, CancellationToken.None));
    }

    [Fact]
    public void FilenameAndLongSizeValidationUsePortableRules()
    {
        Assert.True(FileTransferPolicy.SafeName("🗂資料 é.txt"));
        foreach (var name in new[] { "../test", "..\\test", "C:foo", "CON.txt", "LPT¹.log", "test. ", "fake\u202Etxt", "file\0" })
            Assert.False(FileTransferPolicy.SafeName(name));
        const long size = (4L << 30) + 1;
        Assert.True(FileTransferPolicy.HasSpace(size + 2, 1, size, 1));
        Assert.False(FileTransferPolicy.HasSpace(size + 1, 1, size, 1));
        using var integrity = new FileIntegrity(size);
        Assert.Throws<InvalidDataException>(() => integrity.Finish(size));
    }

    private static Packet Chunk(string id, long seq, string data) => Message(PacketType.FileChunk, id, p =>
    {
        p["seq"] = seq;
        p["dataB64"] = data;
    });

    private static Packet Message(string type, string id, Action<System.Text.Json.Nodes.JsonObject> build) =>
        Packet.Create(type, body => { body["transferId"] = id; build(body); });

    private sealed class Fixture : IAsyncDisposable
    {
        private readonly string _root = Path.Combine(Path.GetTempPath(), "ConduitFileTest-" + Guid.NewGuid().ToString("N"));
        private readonly CancellationTokenSource _deadline = new(TimeSpan.FromSeconds(20));
        private readonly Channel<Packet> _packets = Channel.CreateUnbounded<Packet>();
        private readonly Channel<TransferProgress> _states = Channel.CreateUnbounded<TransferProgress>();
        private readonly int _port;
        internal readonly ConduitNode Left;
        internal readonly ConduitNode Right;
        internal readonly FileTransferService Sender;
        internal readonly FileTransferService Receiver;
        internal readonly System.Collections.Concurrent.ConcurrentQueue<TransferProgress> SenderProgress = new();
        internal readonly System.Collections.Concurrent.ConcurrentQueue<TransferProgress> ReceiverProgress = new();
        internal string Destination => Path.Combine(_root, "downloads");
        internal CancellationToken Token => _deadline.Token;
        internal Packet? Accepted;

        internal Fixture(FileTransferLimits? limits = null)
        {
            var first = new AppStore(Path.Combine(_root, "one", "config.json")).Load();
            var second = new AppStore(Path.Combine(_root, "two", "config.json")).Load();
            Pin(first, second);
            Pin(second, first);
            Left = new ConduitNode(first, 0, TimeProvider.System, false);
            Right = new ConduitNode(second, 0, TimeProvider.System, false);
            var temporary = new TcpListener(IPAddress.Loopback, 0);
            temporary.Start();
            _port = ((IPEndPoint)temporary.LocalEndpoint).Port;
            temporary.Stop();
            Sender = new FileTransferService(Left, Path.Combine(_root, "left-downloads"), null, _port);
            Receiver = new FileTransferService(Right, Destination, limits, _port);
            Right.PacketReceived += (_, e) => Receiver.HandlePacket(e.Packet, e.Session);
            Left.PacketReceived += (_, e) =>
            {
                // Exercise sender behavior with the final ACK deliberately withheld.
                if (e.Packet.Type == PacketType.FileAccept) Sender.HandlePacket(e.Packet, e.Session);
                _packets.Writer.TryWrite(e.Packet);
            };
            Sender.Progress += (_, p) => SenderProgress.Enqueue(p);
            Receiver.Progress += (_, p) => { ReceiverProgress.Enqueue(p); _states.Writer.TryWrite(p); };
        }

        internal async Task<PeerConnection> StartAsync()
        {
            await Left.StartAsync();
            await Right.StartAsync();
            Receiver.Start();
            return await ReconnectAsync();
        }

        internal async Task<PeerConnection> ReconnectAsync()
        {
            var online = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            Right.PeerConnected += (_, _) => online.TrySetResult();
            var endpoint = new DeviceInfo
            {
                DeviceId = Right.Self.DeviceId, Name = Right.Self.Name, Type = Right.Self.Type,
                IpAddress = "127.0.0.1", TcpPort = Right.Self.TcpPort
            };
            Left.ObserveEndpoint(endpoint);
            await Left.ConnectAsync(endpoint).WaitAsync(Token);
            await online.Task.WaitAsync(Token);
            return Assert.IsType<PeerConnection>(Left.AuthenticatedSessionFor(Right.Self.DeviceId));
        }

        internal string Source(string subfolder, string name, byte[] content)
        {
            var folder = Path.Combine(_root, subfolder);
            Directory.CreateDirectory(folder);
            var path = Path.Combine(folder, name);
            File.WriteAllBytes(path, content);
            return path;
        }

        internal async Task<string> OfferAsync(PeerConnection session, long size, bool raw = false)
        {
            var id = Guid.NewGuid().ToString("N");
            await SendOfferAsync(session, id, size, raw);
            Accepted = await NextAsync(PacketType.FileAccept);
            Assert.Equal(id, Accepted.GetString("transferId"));
            Assert.Single(Directory.GetFiles(Destination, "*.part"));
            Assert.DoesNotContain(Directory.GetFiles(Destination), path => !path.EndsWith(".part"));
            return id;
        }

        internal Task SendOfferAsync(PeerConnection session, string id, long size, bool raw = false) =>
            session.SendAuthenticatedAsync(Message(PacketType.FileOffer, id, b =>
            {
                b["name"] = "test.bin";
                b["size"] = size;
                b["stream"] = raw;
            }), Token);

        internal async Task<Packet> NextAsync(string type)
        {
            while (true)
            {
                var packet = await _packets.Reader.ReadAsync(Token);
                if (packet.Type == type) return packet;
            }
        }

        internal async Task<TransferProgress> NextProgressAsync(TransferState state)
        {
            while (true)
            {
                var progress = await _states.Reader.ReadAsync(Token);
                if (progress.State == state) return progress;
            }
        }

        internal async Task<TcpClient> RawAsync(string id)
        {
            var socket = new TcpClient();
            try
            {
                await socket.ConnectAsync(IPAddress.Loopback, _port, Token);
                var stream = socket.GetStream();
                await FrameCodec.WriteFrameAsync(stream, "CFS2"u8.ToArray(), Token);
                await FrameCodec.WriteFrameAsync(stream, Encoding.UTF8.GetBytes(Left.Self.DeviceId), Token);
                await FrameCodec.WriteFrameAsync(stream, Encoding.ASCII.GetBytes(id), Token);
                return socket;
            }
            catch { socket.Dispose(); throw; }
        }

        private static void Pin(AppStore local, AppStore remote) => Assert.True(local.TryAddPaired(new PairedDevice
        {
            DeviceId = remote.Config.DeviceId, Name = remote.Config.DeviceName, Type = DeviceType.Windows,
            PublicKey = remote.Identity.PublicKeyBase64
        }));

        public async ValueTask DisposeAsync()
        {
            Sender.Stop();
            Receiver.Stop();
            await Left.DisposeAsync();
            await Right.DisposeAsync();
            _deadline.Dispose();
            Directory.Delete(_root, recursive: true);
        }
    }
}
