using System.Buffers.Binary;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using Conduit.Core.Logging;
using Conduit.Core.Networking;

namespace Conduit.App.Services;

/// <summary>The authenticated binary data plane for an accepted transfer.</summary>
internal sealed class FileStreamService(ConduitNode node, FileTransferService files, int port)
{
    private const int Tag = 16;
    private const int Hash = 32;
    private static readonly byte[] Magic = "CFS2"u8.ToArray();
    private readonly Serilog.ILogger _log = ConduitLog.For("FileStream");
    private readonly SemaphoreSlim _handshakes = new(8);
    private readonly CancellationTokenSource _stop = new();
    private TcpListener? _listener;
    internal bool Listening => Volatile.Read(ref _listener) is not null;

    internal void Start()
    {
        if (_stop.IsCancellationRequested || Listening) return;
        var listener = new TcpListener(IPAddress.Any, port);
        try
        {
            listener.Start(16);
            Volatile.Write(ref _listener, listener);
            _ = AcceptAsync(listener, _stop.Token);
        }
        catch (SocketException ex)
        {
            listener.Stop();
            _log.Warning("File listener unavailable ({ErrorType})", ex.SocketErrorCode);
        }
    }

    internal void Stop()
    {
        _stop.Cancel();
        Interlocked.Exchange(ref _listener, null)?.Stop();
    }

    internal async Task SendAsync(FileTransferService.Transfer t, Stream source)
    {
        using var client = new TcpClient();
        await client.ConnectAsync(t.Session.RemoteAddress!, port, t.Token);
        using var network = client.GetStream();
        byte[] context;
        using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(t.Token))
        {
            deadline.CancelAfter(TimeSpan.FromSeconds(5));
            var ct = deadline.Token;
            await FrameCodec.WriteFrameAsync(network, Magic, ct);
            await FrameCodec.WriteFrameAsync(network, Encoding.UTF8.GetBytes(node.Self.DeviceId), ct);
            await FrameCodec.WriteFrameAsync(network, Encoding.ASCII.GetBytes(t.Id), ct);
            var challenge = new byte[32];
            await network.ReadExactlyAsync(challenge, ct);
            context = Context(t.Id, t.Grant!, challenge);
            await network.WriteAsync(Key(t.Session, context, "Conduit/4 file sender proof"u8), ct);
            await VerifyAsync(network, Key(t.Session, context, "Conduit/4 file receiver proof"u8), ct);
        }
        using var records = new Records(network, Key(t.Session, context, "Conduit/4 file records"u8), t.Block);
        var buffer = new byte[t.Block];
        long remaining = t.Size;
        while (remaining > 0)
        {
            int count = (int)Math.Min(remaining, buffer.Length);
            await source.ReadExactlyAsync(buffer.AsMemory(0, count), t.Token);
            files.RecordSent(t, buffer.AsSpan(0, count));
            await records.WriteAsync(buffer.AsMemory(0, count), t.Token);
            remaining -= count;
        }
        if (await source.ReadAsync(buffer.AsMemory(0, 1), t.Token) != 0)
            throw new InvalidDataException("Source size changed");
        await records.WriteAsync(files.MarkSent(t), t.Token);
        client.Client.Shutdown(SocketShutdown.Send);
    }

    private async Task AcceptAsync(TcpListener listener, CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await _handshakes.WaitAsync(ct);
                TcpClient client;
                try { client = await listener.AcceptTcpClientAsync(ct); }
                catch { _handshakes.Release(); throw; }
                _ = ReceiveAsync(client, ct);
            }
        }
        catch (Exception ex)
        {
            if (!ct.IsCancellationRequested) _log.Warning("File listener stopped ({ErrorType})", ex.GetType().Name);
        }
        finally
        {
            Interlocked.CompareExchange(ref _listener, null, listener);
            listener.Stop();
        }
    }

    private async Task ReceiveAsync(TcpClient client, CancellationToken stop)
    {
        using var socket = client;
        FileTransferService.Transfer? claimed = null;
        try
        {
            using var network = client.GetStream();
            using var header = CancellationTokenSource.CreateLinkedTokenSource(stop);
            header.CancelAfter(TimeSpan.FromSeconds(5));
            var ct = header.Token;
            var magic = await FrameCodec.ReadFrameAsync(network, ct, Magic.Length, Magic.Length);
            if (!Magic.AsSpan().SequenceEqual(magic)) return;
            var peerId = Encoding.UTF8.GetString(await FrameCodec.ReadFrameAsync(network, ct, 1024, 1) ?? []);
            var id = Encoding.ASCII.GetString(await FrameCodec.ReadFrameAsync(network, ct, 32, 32) ?? []);
            if (!FileTransferPolicy.IsHex(id, 32) ||
                node.AuthenticatedSessionFor(peerId) is not { SupportsVerifiedFiles: true } session ||
                files.Find(session, id, sending: false) is not { } t ||
                files.StreamGrant(t) is not { } grant) return;

            var challenge = RandomNumberGenerator.GetBytes(32);
            var context = Context(id, grant, challenge);
            await network.WriteAsync(challenge, ct);
            await VerifyAsync(network, Key(session, context, "Conduit/4 file sender proof"u8), ct);
            if (!files.ClaimStream(t)) return;
            claimed = t;
            _handshakes.Release();
            await network.WriteAsync(Key(session, context, "Conduit/4 file receiver proof"u8), t.Token);

            using var records = new Records(network, Key(session, context, "Conduit/4 file records"u8), t.Block);
            long remaining = t.Size;
            long sequence = 0;
            while (remaining > 0)
            {
                var data = await records.ReadAsync((int)Math.Min(remaining, t.Block), 1, t.Token);
                files.ReceiveBytes(t, sequence++, data.Span);
                remaining -= data.Length;
            }
            var digest = await records.ReadAsync(Hash, Hash, t.Token);
            if (await network.ReadAsync(new byte[1], t.Token) != 0)
                throw new InvalidDataException("Unexpected data after file checksum");
            files.VerifyAndSave(t, t.Size, digest.ToArray());
        }
        catch (Exception ex)
        {
            if (claimed is not null) files.FailTransfer(claimed, ex);
            else if (!stop.IsCancellationRequested) _log.Debug("File stream handshake rejected ({ErrorType})", ex.GetType().Name);
        }
        finally
        {
            if (claimed is null) _handshakes.Release();
            else files.FinishWorker(claimed);
        }
    }

    internal static byte[] Context(string id, byte[] grant, byte[] challenge) =>
        [.. Convert.FromHexString(id), .. grant, .. challenge];

    private static byte[] Key(PeerConnection session, byte[] context, ReadOnlySpan<byte> label) =>
        session.DeriveVerifiedFileKey(label, context);

    private static async Task VerifyAsync(Stream stream, byte[] expected, CancellationToken ct)
    {
        var remote = new byte[expected.Length];
        await stream.ReadExactlyAsync(remote, ct);
        if (!CryptographicOperations.FixedTimeEquals(expected, remote))
            throw new CryptographicException("Invalid file stream proof");
    }

    /// <summary>Uses a fresh AES-GCM key per handshake and monotonically increasing record nonces.</summary>
    internal sealed class Records : IDisposable
    {
        private readonly Stream _stream;
        private readonly AesGcm _cipher;
        private readonly byte[] _wire;
        private readonly byte[] _plain;
        private readonly byte[] _nonce = new byte[12];
        private ulong _sequence;

        internal Records(Stream stream, byte[] key, int block, bool sending = false)
        {
            _stream = stream;
            try { _cipher = new AesGcm(key, Tag); }
            finally { CryptographicOperations.ZeroMemory(key); }
            _wire = new byte[4 + block + Tag];
            _plain = sending ? [] : new byte[block];
        }

        internal async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct)
        {
            BinaryPrimitives.WriteInt32BigEndian(_wire, data.Length);
            NextNonce();
            _cipher.Encrypt(_nonce, data.Span, _wire.AsSpan(4, data.Length),
                _wire.AsSpan(4 + data.Length, Tag), _wire.AsSpan(0, 4));
            await _stream.WriteAsync(_wire.AsMemory(0, 4 + data.Length + Tag), ct);
        }

        internal async Task<ReadOnlyMemory<byte>> ReadAsync(int max, int min, CancellationToken ct)
        {
            await _stream.ReadExactlyAsync(_wire.AsMemory(0, 4), ct);
            int length = BinaryPrimitives.ReadInt32BigEndian(_wire);
            if (length < min || length > max || length > _plain.Length)
                throw new InvalidDataException("Invalid file record length");
            await _stream.ReadExactlyAsync(_wire.AsMemory(4, length + Tag), ct);
            NextNonce();
            _cipher.Decrypt(_nonce, _wire.AsSpan(4, length), _wire.AsSpan(4 + length, Tag),
                _plain.AsSpan(0, length), _wire.AsSpan(0, 4));
            return _plain.AsMemory(0, length);
        }

        private void NextNonce()
        {
            if (_sequence > uint.MaxValue) throw new InvalidDataException("File record limit reached");
            BinaryPrimitives.WriteUInt64BigEndian(_nonce.AsSpan(4), _sequence++);
        }

        public void Dispose() => _cipher.Dispose();
    }
}
