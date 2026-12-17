using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Serilog;

namespace Conduit.Core.Networking;

/// <summary>
/// A single encrypted TCP session with one peer. Performs the identity handshake
/// (PROTOCOL.md §6), derives the AES session key, then pumps encrypted packets.
/// </summary>
public sealed class PeerConnection : IAsyncDisposable
{
    private readonly ILogger _log = ConduitLog.For("Connection");
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly CryptoService _crypto;
    private readonly DeviceInfo _self;
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly AppStore _store;
    private readonly string? _expectedPeerId;
    private readonly TaskCompletionSource _handshakeFinished = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private volatile SessionCipher? _sendCipher;
    private SessionCipher? _receiveCipher;
    private byte[]? _fileStreamKey;
    private readonly CancellationTokenSource _videoClosed = new();
    private VideoSession? _video;
    private int _closed;
    internal byte[] PairingKey { get; private set; } = [];
    internal bool PairingStarted { get; set; } // guarded by the node's pairing lock

    public DeviceInfo? Peer { get; private set; }
    internal string? PeerPublicKey { get; private set; }
    internal string? RemoteAddress { get; }
    public bool IsConnected => Volatile.Read(ref _closed) == 0;
    public bool IsEncrypted => IsConnected && _sendCipher is not null;
    public bool IsAuthenticated => IsEncrypted && Peer is { } peer &&
        _store.GetPaired(peer.DeviceId) is { } paired && paired.PublicKey == PeerPublicKey;

    internal byte[]? FileStreamKey => IsAuthenticated ? _fileStreamKey?.ToArray() : null;
    internal VideoSession? Video => IsAuthenticated && !_videoClosed.IsCancellationRequested ? _video : null;
    internal void RevokeVideo() => _videoClosed.Cancel();
    internal Task HandshakeFinished => _handshakeFinished.Task;

    private static ReadOnlySpan<byte> KeyConfirmation => "Conduit/3 key confirmation"u8;

    public event EventHandler<Packet>? PacketReceived;
    public event EventHandler<DeviceInfo>? Handshaked;
    public event EventHandler? Disconnected;

    public PeerConnection(TcpClient client, CryptoService crypto, DeviceInfo self, AppStore store,
        string? expectedPeerId = null)
    {
        _client = client;
        _client.NoDelay = true;
        _stream = client.GetStream();
        var address = (client.Client.RemoteEndPoint as System.Net.IPEndPoint)?.Address;
        RemoteAddress = address is { IsIPv4MappedToIPv6: true }
            ? address.MapToIPv4().ToString()
            : address?.ToString();
        _crypto = crypto;
        _self = self;
        _store = store;
        _expectedPeerId = expectedPeerId;
    }

    /// <summary>Run the handshake then loop reading packets until the peer disconnects.</summary>
    public async Task RunAsync(CancellationToken external)
    {
        try
        {
            try
            {
                using var handshake = CancellationTokenSource.CreateLinkedTokenSource(external);
                handshake.CancelAfter(TimeSpan.FromSeconds(10));
                await HandshakeAsync(handshake.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!external.IsCancellationRequested)
            {
                _log.Warning("Rejected session: handshake timed out");
                return;
            }
            catch (InvalidDataException ex)
            {
                _log.Warning("Rejected session: {Reason}", ex.Message);
                return;
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _log.Warning("Rejected session: malformed or incomplete handshake ({ErrorType})", ex.GetType().Name);
                return;
            }
            _log.Information("Encrypted session established (authenticated={Authenticated})", IsAuthenticated);
            Handshaked?.Invoke(this, Peer!);
            _handshakeFinished.TrySetResult();
            await ReadLoopAsync(external).ConfigureAwait(false);
        }
        catch (OperationCanceledException) { /* expected on shutdown */ }
        catch (Exception ex)
        {
            if (IsConnected && !external.IsCancellationRequested)
                _log.Warning(ex, "Session with {Peer} ended with error", Peer);
        }
        finally
        {
            await DisposeAsync().ConfigureAwait(false);
            _handshakeFinished.TrySetResult();
            _log.Information("Disconnected from {Peer}", Peer);
            Disconnected?.Invoke(this, EventArgs.Empty);
        }
    }

    private async Task HandshakeAsync(CancellationToken ct)
    {
        var identity = Packet.Create(PacketType.Identity, b =>
        {
            b["deviceId"] = _self.DeviceId;
            b["name"] = _self.Name;
            b["deviceType"] = "windows";
            b["protocol"] = ConduitPorts.ProtocolVersion;
            b["publicKey"] = _crypto.PublicKeyBase64;
            b["challenge"] = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32));
        });
        byte[] localIdentity = Encoding.UTF8.GetBytes(identity.ToJson());
        await FrameCodec.WriteFrameAsync(_stream, localIdentity, ct).ConfigureAwait(false);
        var frame = await FrameCodec.ReadFrameAsync(_stream, ct).ConfigureAwait(false)
                    ?? throw new IOException("Peer closed during handshake");
        var packet = Packet.FromJson(Encoding.UTF8.GetString(frame));
        if (packet.Type != PacketType.Identity)
            throw new InvalidDataException("Expected an identity packet");
        if (packet.GetLong("protocol") != ConduitPorts.ProtocolVersion)
            throw new InvalidDataException("Unsupported handshake protocol version");

        string? peerId = packet.GetString("deviceId");
        if (string.IsNullOrWhiteSpace(peerId) || peerId == _self.DeviceId ||
            (_expectedPeerId is not null && peerId != _expectedPeerId))
            throw new InvalidDataException("Missing or unexpected peer device ID");
        string peerKey = packet.GetString("publicKey")
                         ?? throw new InvalidDataException("Identity missing publicKey");
        CheckPairedKey(peerId, peerKey);
        var challenge = packet.GetString("challenge");
        if (challenge?.Length != 44 || !Convert.TryFromBase64String(challenge, new byte[32], out int size)
            || size != 32)
            throw new InvalidDataException("Missing or invalid handshake challenge");

        byte[] sharedKey;
        try { sharedKey = _crypto.DeriveSharedKey(peerKey); }
        catch (Exception ex) when (ex is CryptographicException or FormatException or ArgumentException)
        {
            throw new InvalidDataException("Invalid peer public key");
        }

        // Both sides hash the original wire bytes in client, server order.
        bool isClient = _expectedPeerId is not null;
        byte[] localHash = SHA256.HashData(localIdentity);
        byte[] remoteHash = SHA256.HashData(frame);
        byte[] transcriptHash = SHA256.HashData(isClient ? [.. localHash, .. remoteHash] : [.. remoteHash, .. localHash]);
        SessionCipher sendCipher;
        SessionCipher receiveCipher;
        byte[] fileStreamKey;
        byte[] pairingKey;
        try
        {
            var clientCipher = new SessionCipher(CryptoService.DeriveSessionKey(sharedKey, "Conduit/3 client-to-server"u8, transcriptHash));
            var serverCipher = new SessionCipher(CryptoService.DeriveSessionKey(sharedKey, "Conduit/3 server-to-client"u8, transcriptHash));
            (sendCipher, receiveCipher) = isClient ? (clientCipher, serverCipher) : (serverCipher, clientCipher);
            fileStreamKey = CryptoService.DeriveSessionKey(sharedKey, "Conduit/3 file-stream"u8, transcriptHash);
            pairingKey = CryptoService.DeriveSessionKey(sharedKey, "Conduit/3 pairing"u8, transcriptHash);
            _video = new VideoSession(CryptoService.DeriveSessionKey(sharedKey,
                "Conduit/4 video"u8, transcriptHash), peerId, _videoClosed.Token);
        }
        finally { CryptographicOperations.ZeroMemory(sharedKey); }

        await FrameCodec.WriteFrameAsync(_stream, sendCipher.Encrypt(KeyConfirmation.ToArray()), ct).ConfigureAwait(false);
        var proof = await FrameCodec.ReadFrameAsync(_stream, ct).ConfigureAwait(false);
        try
        {
            if (proof is null || proof.Length != KeyConfirmation.Length + SessionCipher.Overhead ||
                !receiveCipher.Decrypt(proof).AsSpan().SequenceEqual(KeyConfirmation))
                throw new InvalidDataException("Missing or invalid peer key confirmation");
        }
        catch (CryptographicException)
        {
            throw new InvalidDataException("Invalid peer key confirmation");
        }
        CheckPairedKey(peerId, peerKey);

        Peer = new DeviceInfo
        {
            DeviceId = peerId,
            Name = packet.GetString("name") ?? "Unknown",
            Type = packet.GetString("deviceType") == "android" ? DeviceType.Android : DeviceType.Windows,
            IpAddress = RemoteAddress,
            Protocol = ConduitPorts.ProtocolVersion,
            State = ConnectionState.Connected
        };
        PeerPublicKey = peerKey;
        PairingKey = pairingKey;
        _fileStreamKey = fileStreamKey;
        _receiveCipher = receiveCipher;
        _sendCipher = sendCipher;
    }

    private void CheckPairedKey(string peerId, string peerKey)
    {
        if (_store.GetPaired(peerId) is { } paired && paired.PublicKey != peerKey)
            throw new InvalidDataException("Public key does not match the stored pairing");
    }

    private async Task ReadLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            var frame = await FrameCodec.ReadFrameAsync(_stream, ct).ConfigureAwait(false);
            if (frame is null)
            {
                _log.Debug("Peer {Peer} closed the stream", Peer);
                break;
            }

            Packet packet;
            try
            {
                byte[] plain = _receiveCipher!.Decrypt(frame);
                packet = Packet.FromJson(Encoding.UTF8.GetString(plain));
            }
            catch (Exception ex)
            {
                _log.Error(ex, "Failed to decrypt/parse frame from {Peer}", Peer);
                continue;
            }

            if (packet.Type == PacketType.Ping)
            {
                await SendAsync(Packet.Create(PacketType.Pong), ct).ConfigureAwait(false);
                continue;
            }
            if (packet.Type == PacketType.Pong)
                continue; // heartbeat ack — nothing to route

            _log.Verbose("Recv {Type} from {Peer}", packet.Type, Peer);
            PacketReceived?.Invoke(this, packet);
        }
    }

    /// <summary>Encrypt and send a packet to the peer.</summary>
    public async Task SendAsync(Packet packet, CancellationToken ct = default)
    {
        if (!IsEncrypted || _sendCipher is not { } cipher)
            throw new InvalidOperationException("Cannot send before handshake completes");

        byte[] cipherFrame = cipher.Encrypt(Encoding.UTF8.GetBytes(packet.ToJson()));
        await _writeLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await FrameCodec.WriteFrameAsync(_stream, cipherFrame, ct).ConfigureAwait(false);
            _log.Verbose("Sent {Type} to {Peer}", packet.Type, Peer);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    public ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _closed, 1) == 0)
        {
            RevokeVideo();
            _client.Dispose();
        }
        return ValueTask.CompletedTask;
    }
}
