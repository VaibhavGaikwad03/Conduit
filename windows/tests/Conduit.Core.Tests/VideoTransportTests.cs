using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using Conduit.Core.Models;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Xunit;

namespace Conduit.Core.Tests;

public sealed class VideoTransportTests
{
    private static readonly byte[] Root = Bytes(32);
    private static readonly byte[] Id = Convert.FromHexString("00000000000000010203040506070809");
    private static readonly byte[] Frame = Convert.FromHexString("000000016580");
    private static readonly byte[] Record = Convert.FromHexString("00000006663f4281762c2cdb1f676782252bf52dfc53d825cc07");

    [Theory]
    [InlineData(VideoKind.Webcam)]
    [InlineData(VideoKind.Screen)]
    [InlineData(VideoKind.Desktop)]
    public async Task LiveStreamSurvivesStalledAndWrongSessionCandidatesThenCloses(VideoKind kind)
    {
        using var control = new CancellationTokenSource();
        using var testTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        var receiverSession = Session(control.Token);
        var receiver = receiverSession.Create(kind);
        var accepting = VideoTransport.AcceptAsync(listener, receiver, testTimeout.Token);

        using var silent = new TcpClient();
        await silent.ConnectAsync(IPAddress.Loopback, port, testTimeout.Token);
        var senderSession = Session(testTimeout.Token);
        byte[] wrongId = [.. receiver.Id];
        wrongId[^1] ^= 1;
        await Assert.ThrowsAnyAsync<IOException>(() => VideoTransport.ConnectAsync("127.0.0.1", port,
            new VideoRequest(senderSession, kind, wrongId, sending: true)));
        var wrongPeer = new VideoSession(Bytes(32).Reverse().ToArray(), "other-paired-peer", testTimeout.Token);
        await Assert.ThrowsAnyAsync<IOException>(() => VideoTransport.ConnectAsync("127.0.0.1", port,
            new VideoRequest(wrongPeer, kind, receiver.Id, sending: true)));

        var sender = new VideoRequest(senderSession, kind, receiver.Id, sending: true);
        using var outgoing = await VideoTransport.ConnectAsync("127.0.0.1", port, sender);
        using var incoming = await accepting;
        var delivered = new TaskCompletionSource<byte[]>(TaskCreationOptions.RunContinuationsAsynchronously);
        var reading = incoming.ReadFramesAsync((buffer, size) => delivered.SetResult(buffer[..size]), testTimeout.Token);
        outgoing.WriteFrame(Frame, Frame.Length);
        Assert.Equal(Frame, await delivered.Task.WaitAsync(testTimeout.Token));
        await Assert.ThrowsAsync<InvalidDataException>(() => VideoTransport.ConnectAsync("127.0.0.1", port, sender));
        await control.CancelAsync();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => reading);
    }

    [Theory]
    [InlineData("replay")]
    [InlineData("tamper")]
    [InlineData("oversize")]
    public async Task InvalidRecordsNeverReachDecoder(string fault)
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        var request = new VideoRequest(Session(timeout.Token), VideoKind.Desktop, Id, sending: false);
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var accepting = VideoTransport.AcceptAsync(listener, request, timeout.Token);
        using var client = new TcpClient();
        await client.ConnectAsync(IPAddress.Loopback, ((IPEndPoint)listener.LocalEndpoint).Port, timeout.Token);
        var stream = client.GetStream();
        byte[] transcript = [.. Id, .. Bytes(32), .. new byte[32]];
        await stream.WriteAsync(transcript.AsMemory(0, 48), timeout.Token);
        await stream.ReadExactlyAsync(transcript.AsMemory(48), timeout.Token);
        await stream.WriteAsync(VideoTransport.Proof(request, transcript, sender: true), timeout.Token);
        var ack = new byte[32];
        await stream.ReadExactlyAsync(ack, timeout.Token);
        Assert.Equal(VideoTransport.Proof(request, transcript, sender: false), ack);
        using var receiver = await accepting;
        var delivered = new List<byte[]>();
        var reading = receiver.ReadFramesAsync((data, size) => delivered.Add(data[..size]), timeout.Token);

        if (fault == "replay")
        {
            await stream.WriteAsync(Record, timeout.Token);
            await stream.WriteAsync(Record, timeout.Token);
            await Assert.ThrowsAnyAsync<CryptographicException>(() => reading);
            Assert.Equal(Frame, Assert.Single(delivered));
        }
        else if (fault == "tamper")
        {
            byte[] modified = [.. Record];
            modified[4] ^= 1;
            await stream.WriteAsync(modified, timeout.Token);
            await Assert.ThrowsAnyAsync<CryptographicException>(() => reading);
            Assert.Empty(delivered);
        }
        else
        {
            await stream.WriteAsync(Convert.FromHexString("00800001"), timeout.Token);
            await Assert.ThrowsAsync<InvalidDataException>(() => reading);
            Assert.Empty(delivered);
        }
    }

    [Fact]
    public void ProofsMatchSharedVectorsAndBindRoleKindAndRequest()
    {
        var transcript = Bytes(80);
        var request = new VideoRequest(Session(), VideoKind.Desktop, Id, sending: false);
        var sender = VideoTransport.Proof(request, transcript, sender: true);
        Assert.Equal("8b2ccee1423d4a644af89d470e2ec327427478bf5a6ead216298b56960061c89",
            Convert.ToHexStringLower(sender));
        Assert.Equal("6247b9e34dd4bbb03028f52a3b3d4385e6378ea05ba35bf30deb6cf68ad77c65",
            Convert.ToHexStringLower(VideoTransport.Proof(request, transcript, sender: false)));
        var otherKind = new VideoRequest(request.Session, VideoKind.Screen, Id, sending: false);
        var otherId = new VideoRequest(request.Session, VideoKind.Desktop, Bytes(16), sending: false);
        Assert.False(sender.SequenceEqual(VideoTransport.Proof(otherKind, transcript, sender: true)));
        Assert.False(sender.SequenceEqual(VideoTransport.Proof(otherId, transcript, sender: true)));
    }

    [Fact]
    public void RequestsRejectDuplicatesExpiredAndRevokedSessions()
    {
        using var control = new CancellationTokenSource();
        var session = Session(control.Token);
        var start = Packet.Create(PacketType.DesktopStart, b => b["streamId"] = Convert.ToHexStringLower(Id));
        var accepted = Assert.IsType<VideoRequest>(session.Accept(VideoKind.Desktop, start));
        Assert.Null(session.Accept(VideoKind.Desktop, start));
        Assert.Null(session.Accept(VideoKind.Desktop, Packet.Create(PacketType.DesktopStart, b => b["streamId"] = 7)));
        Assert.False(accepted.Matches(Session(), start));
        var clock = new ManualClock();
        var expired = new VideoRequest(session, VideoKind.Desktop, Id, sending: true, clock);
        clock.Elapsed = TimeSpan.FromSeconds(60);
        Assert.False(expired.TryClaim());
        control.Cancel();
        Assert.False(accepted.TryClaim());
    }

    [Fact]
    public async Task RealControlSessionKeepsPinningAndFileTrafficAndRevokesVideoOnClose()
    {
        var pcKey = new CryptoService();
        var phoneKey = new CryptoService();
        var pc = new DeviceInfo { DeviceId = "fixture-pc", Name = "Test PC", Type = DeviceType.Windows };
        var phone = new DeviceInfo { DeviceId = "fixture-phone", Name = "Test phone", Type = DeviceType.Android };
        var pcStore = new AppStore();
        var phoneStore = new AppStore();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        byte[]? previousProof = null;

        for (int attempt = 0; attempt < 3; attempt++)
        {
            if (attempt == 1)
            {
                pcStore.Config.PairedDevices.Add(new PairedDevice
                {
                    DeviceId = phone.DeviceId, Name = phone.Name, PublicKey = phoneKey.PublicKeyBase64
                });
                phoneStore.Config.PairedDevices.Add(new PairedDevice
                {
                    DeviceId = pc.DeviceId, Name = pc.Name, PublicKey = pcKey.PublicKeyBase64
                });
            }
            var outgoing = new TcpClient();
            await outgoing.ConnectAsync(IPAddress.Loopback, ((IPEndPoint)listener.LocalEndpoint).Port, timeout.Token);
            await using var pcControl = new PeerConnection(outgoing, pcKey, pc, pcStore, phone.DeviceId);
            await using var phoneControl = new PeerConnection(await listener.AcceptTcpClientAsync(timeout.Token),
                phoneKey, phone, phoneStore);
            var gotFilePacket = new TaskCompletionSource<Packet>(TaskCreationOptions.RunContinuationsAsynchronously);
            phoneControl.PacketReceived += (_, packet) => gotFilePacket.TrySetResult(packet);
            var pcRun = pcControl.RunAsync(timeout.Token);
            var phoneRun = phoneControl.RunAsync(timeout.Token);
            await Task.WhenAll(pcControl.HandshakeFinished, phoneControl.HandshakeFinished).WaitAsync(timeout.Token);
            Assert.True(pcControl.IsEncrypted && phoneControl.IsEncrypted);
            if (attempt == 0)
            {
                Assert.Null(pcControl.Video);
                Assert.Null(phoneControl.Video);
            }
            else
            {
                var video = Assert.IsType<VideoSession>(pcControl.Video);
                Assert.NotNull(phoneControl.Video);
                Assert.NotNull(pcControl.FileStreamKey);
                Assert.Equal(pcControl.FileStreamKey, phoneControl.FileStreamKey);
                var request = new VideoRequest(video, VideoKind.Webcam, Id, sending: false);
                var proof = VideoTransport.Proof(request, Bytes(80), sender: true);
                if (previousProof is not null) Assert.False(previousProof.SequenceEqual(proof));
                previousProof = proof;

                await pcControl.SendAsync(Packet.Create(PacketType.FileChunk, body => body["data"] = "YQ=="), timeout.Token);
                Assert.Equal("YQ==", (await gotFilePacket.Task.WaitAsync(timeout.Token)).GetString("data"));
                if (attempt == 1)
                {
                    pcControl.RevokeVideo();
                    Assert.True(pcControl.IsAuthenticated); // The farewell can still use the control channel.
                    Assert.Null(pcControl.Video);
                    Assert.True(video.Closed.IsCancellationRequested);
                }
                await pcControl.DisposeAsync();
                Assert.True(video.Closed.IsCancellationRequested);
                Assert.False(request.TryClaim());
            }
            await pcControl.DisposeAsync();
            await phoneControl.DisposeAsync();
            await Task.WhenAll(pcRun, phoneRun).WaitAsync(timeout.Token);
        }
    }

    private static VideoSession Session(CancellationToken token = default) => new(Root, "fixture-peer", token);
    private static byte[] Bytes(int size) => Enumerable.Range(0, size).Select(i => (byte)i).ToArray();

    private sealed class ManualClock : TimeProvider
    {
        public TimeSpan Elapsed { get; set; }
        public override long TimestampFrequency => TimeSpan.TicksPerSecond;
        public override long GetTimestamp() => Elapsed.Ticks;
    }
}
