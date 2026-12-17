using System.Buffers.Binary;
using System.Net.Sockets;
using System.Numerics;
using System.Security.Cryptography;

namespace Conduit.Core.Networking;

/// <summary>One authenticated, unidirectional H.264 stream on a dedicated socket.</summary>
public sealed class VideoTransport : IDisposable
{
    public const int MaxFrameSize = 8 * 1024 * 1024;
    private const int TagSize = 16;
    private static readonly TimeSpan HandshakeTimeout = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan FrameTimeout = TimeSpan.FromSeconds(15);
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly CancellationToken _closed;
    private readonly AesGcm _cipher;
    private readonly bool _sending;
    private readonly byte[] _nonce = new byte[12];
    private readonly byte[] _length = new byte[4];
    private ulong _sequence;
    private byte[] _wire = [];
    private byte[] _plain = [];

    private VideoTransport(TcpClient client, VideoRequest request)
    {
        _client = client;
        _stream = client.GetStream();
        _closed = request.Session.Closed;
        _sending = request.Sending;
        var key = request.Session.Derive("Conduit/4 video sender frames"u8, request.Kind, request.Id);
        try { _cipher = new AesGcm(key, TagSize); }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    public static async Task<VideoTransport> ConnectAsync(string host, int port, VideoRequest request,
        CancellationToken stop = default)
    {
        if (!request.Sending || !request.TryClaim()) throw new InvalidDataException("Inactive video request");
        using var deadline = Deadline(request, stop, HandshakeTimeout);
        var client = new TcpClient { NoDelay = true, SendTimeout = 5000 };
        try
        {
            await client.ConnectAsync(host, port, deadline.Token).ConfigureAwait(false);
            var stream = client.GetStream();
            var hello = RandomNumberGenerator.GetBytes(48);
            request.Id.CopyTo(hello, 0);
            await stream.WriteAsync(hello, deadline.Token).ConfigureAwait(false);
            var challenge = new byte[32];
            await stream.ReadExactlyAsync(challenge, deadline.Token).ConfigureAwait(false);
            var transcript = new byte[80];
            hello.CopyTo(transcript, 0);
            challenge.CopyTo(transcript, 48);
            await stream.WriteAsync(Proof(request, transcript, sender: true), deadline.Token).ConfigureAwait(false);
            var proof = new byte[32];
            await stream.ReadExactlyAsync(proof, deadline.Token).ConfigureAwait(false);
            VerifyProof(request, transcript, proof, sender: false);
            deadline.Token.ThrowIfCancellationRequested();
            return new VideoTransport(client, request);
        }
        catch { client.Dispose(); throw; }
    }

    public static async Task<VideoTransport> AcceptAsync(TcpListener listener, VideoRequest request,
        CancellationToken stop)
    {
        if (request.Sending) throw new InvalidDataException("Inactive video listener");
        using var pending = Deadline(request, stop, VideoRequest.Lifetime);
        using var accepted = CancellationTokenSource.CreateLinkedTokenSource(pending.Token);
        // Multiple bounded handshakes keep a silent connection from owning the listen socket.
        var candidates = Enumerable.Range(0, 4).Select(_ => AcceptCandidateAsync()).ToArray();
        Task<VideoTransport>? winner = null;
        try
        {
            winner = await Task.WhenAny(candidates).ConfigureAwait(false);
            return await winner.ConfigureAwait(false);
        }
        finally
        {
            await accepted.CancelAsync().ConfigureAwait(false);
            foreach (var candidate in candidates)
            {
                if (candidate == winner) continue;
                try { (await candidate.ConfigureAwait(false)).Dispose(); }
                catch (OperationCanceledException) when (accepted.IsCancellationRequested) { }
                catch (SocketException) when (accepted.IsCancellationRequested) { }
            }
        }

        async Task<VideoTransport> AcceptCandidateAsync()
        {
            while (true)
            {
                var client = await listener.AcceptTcpClientAsync(accepted.Token).ConfigureAwait(false);
                try
                {
                    client.NoDelay = true;
                    using var deadline = Deadline(request, accepted.Token, HandshakeTimeout);
                    var stream = client.GetStream();
                    var transcript = new byte[80];
                    await stream.ReadExactlyAsync(transcript.AsMemory(0, 48), deadline.Token).ConfigureAwait(false);
                    if (!transcript.AsSpan(0, 16).SequenceEqual(request.Id))
                        throw new InvalidDataException("Unexpected video request");
                    RandomNumberGenerator.Fill(transcript.AsSpan(48));
                    await stream.WriteAsync(transcript.AsMemory(48), deadline.Token).ConfigureAwait(false);
                    var proof = new byte[32];
                    await stream.ReadExactlyAsync(proof, deadline.Token).ConfigureAwait(false);
                    VerifyProof(request, transcript, proof, sender: true);
                    deadline.Token.ThrowIfCancellationRequested();
                    if (!request.TryClaim()) throw new InvalidDataException("Inactive video request");
                    // A claimed request stays consumed if writing the acknowledgement fails.
                    try
                    {
                        await stream.WriteAsync(Proof(request, transcript, sender: false), deadline.Token)
                            .ConfigureAwait(false);
                        pending.Token.ThrowIfCancellationRequested();
                        return new VideoTransport(client, request);
                    }
                    catch { await pending.CancelAsync().ConfigureAwait(false); throw; }
                }
                catch (Exception ex) when (ex is IOException or InvalidDataException or SocketException
                    or CryptographicException or OperationCanceledException)
                {
                    client.Dispose();
                    accepted.Token.ThrowIfCancellationRequested();
                }
                catch { client.Dispose(); throw; }
            }
        }
    }

    private static CancellationTokenSource Deadline(VideoRequest request, CancellationToken stop, TimeSpan limit)
    {
        var deadline = CancellationTokenSource.CreateLinkedTokenSource(request.Session.Closed, stop);
        var remaining = request.Remaining;
        if (remaining <= TimeSpan.Zero) deadline.Cancel();
        else deadline.CancelAfter(remaining < limit ? remaining : limit);
        return deadline;
    }

    internal static byte[] Proof(VideoRequest request, byte[] transcript, bool sender)
    {
        var key = request.Session.Derive(sender ? "Conduit/4 video sender proof"u8 :
            "Conduit/4 video receiver proof"u8, request.Kind, request.Id);
        try { return HMACSHA256.HashData(key, transcript); }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    private static void VerifyProof(VideoRequest request, byte[] transcript, byte[] proof, bool sender)
    {
        if (!CryptographicOperations.FixedTimeEquals(proof, Proof(request, transcript, sender)))
            throw new CryptographicException("Video connection authentication failed");
    }

    public void WriteFrame(byte[] frame, int length)
    {
        if (!_sending) throw new InvalidOperationException("Video connection is receive-only");
        _closed.ThrowIfCancellationRequested();
        ValidateLength(length);
        if (_wire.Length < length + 4 + TagSize) _wire = new byte[Capacity(length) + 4 + TagSize];
        BinaryPrimitives.WriteInt32BigEndian(_wire, length);
        NextNonce();
        _cipher.Encrypt(_nonce, frame.AsSpan(0, length), _wire.AsSpan(4, length),
            _wire.AsSpan(4 + length, TagSize), _wire.AsSpan(0, 4));
        _stream.Write(_wire, 0, length + 4 + TagSize);
    }

    public async Task ReadFramesAsync(Action<byte[], int> onFrame, CancellationToken stop)
    {
        if (_sending) throw new InvalidOperationException("Video connection is send-only");
        using var frameDeadline = CancellationTokenSource.CreateLinkedTokenSource(_closed, stop);
        while (true)
        {
            frameDeadline.CancelAfter(FrameTimeout);
            await _stream.ReadExactlyAsync(_length, frameDeadline.Token).ConfigureAwait(false);
            int length = BinaryPrimitives.ReadInt32BigEndian(_length);
            ValidateLength(length);
            if (_wire.Length < length + TagSize) _wire = new byte[Capacity(length) + TagSize];
            if (_plain.Length < length) _plain = new byte[Capacity(length)];
            await _stream.ReadExactlyAsync(_wire.AsMemory(0, length + TagSize), frameDeadline.Token)
                .ConfigureAwait(false);
            frameDeadline.CancelAfter(Timeout.InfiniteTimeSpan);
            NextNonce();
            _cipher.Decrypt(_nonce, _wire.AsSpan(0, length), _wire.AsSpan(length, TagSize),
                _plain.AsSpan(0, length), _length);
            frameDeadline.Token.ThrowIfCancellationRequested();
            onFrame(_plain, length);
        }
    }

    internal static void ValidateLength(int length)
    {
        if (length is <= 0 or > MaxFrameSize) throw new InvalidDataException("Invalid video frame length");
    }

    private static int Capacity(int length) => (int)BitOperations.RoundUpToPowerOf2((uint)length);

    private void NextNonce()
    {
        if (_sequence > uint.MaxValue) throw new InvalidDataException("Video frame limit reached");
        BinaryPrimitives.WriteUInt64BigEndian(_nonce.AsSpan(4), _sequence++);
    }

    // Close the socket before joining a capture thread, then dispose the cipher after it exits.
    public void CloseSocket() => _client.Dispose();

    public void Dispose()
    {
        CloseSocket();
        _cipher.Dispose();
    }
}
