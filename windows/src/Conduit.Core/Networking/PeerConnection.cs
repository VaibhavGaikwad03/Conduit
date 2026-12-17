using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Channels;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Serilog;

namespace Conduit.Core.Networking;

/// <summary>
/// A single encrypted TCP session with one peer. Performs the identity handshake
/// (PROTOCOL.md §5), derives the AES session key, then pumps encrypted packets.
/// </summary>
public sealed class PeerConnection : IAsyncDisposable
{
    private readonly ILogger _log = ConduitLog.For("Connection");
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly CryptoService _crypto;
    private readonly DeviceInfo _self;
    private readonly OutgoingPackets _outgoing;
    private readonly Channel<(Packet Packet, int Bytes)> _incoming = Channel.CreateBounded<(Packet, int)>(
        new BoundedChannelOptions(32) { SingleWriter = true });
    private int _incomingBytes;
    private readonly AppStore _store;
    private readonly string? _expectedPeerId;
    private readonly bool _manualConnect;
    private readonly TaskCompletionSource _handshakeFinished = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly CancellationTokenSource _closed = new();
    private readonly object _stateLock = new();
    private readonly TimeProvider _clock;
    private volatile ConnectionState _state = ConnectionState.Handshaking;
    private volatile bool _ready;
    private string? _closeReason;
    private volatile PendingHeartbeat? _heartbeat;
    private sealed class PendingHeartbeat
    {
        public volatile HeartbeatProbe? Probe;
        public TaskCompletionSource<long> Reply { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }
    private volatile SessionCipher? _sendCipher;
    private SessionCipher? _receiveCipher;
    private byte[]? _fileStreamKey;
    private readonly CancellationTokenSource _videoClosed = new();
    private VideoSession? _video;
    internal byte[] PairingKey { get; private set; } = [];
    internal bool PairingStarted { get; set; } // guarded by the node's pairing lock

    public DeviceInfo? Peer { get; private set; }
    internal string? PeerPublicKey { get; private set; }
    public string? RemoteAddress { get; }
    public CancellationToken Closed => _closed.Token;
    public ConnectionState State => _state;
    public bool IsConnected => _state is not (ConnectionState.Disconnecting or ConnectionState.Disconnected);
    public bool IsEncrypted => IsConnected && _sendCipher is not null;
    internal bool HasPinnedIdentity => Peer is { } peer &&
        _store.GetPaired(peer.DeviceId) is { } paired && paired.PublicKey == PeerPublicKey;
    internal bool IsReady => _ready && IsEncrypted;
    public bool IsAuthenticated => State == ConnectionState.Authenticated && IsReady && HasPinnedIdentity;
    internal Task PairingAcknowledgment { private get; set; } = Task.CompletedTask;
    internal bool RemoteManualConnect { get; private set; }
    internal bool Duplicate { get; private set; }
    private bool SupportsSelection { get; set; }
    internal bool WasAuthenticated { get; private set; }
    internal Func<PeerConnection, bool>? ReserveSession { get; set; }
    public TimeSpan? RoundTripLatency
    {
        get
        {
            long ms = Interlocked.Read(ref _roundTripMs);
            return ms >= 0 ? TimeSpan.FromMilliseconds(ms) : null;
        }
    }
    public SendQueueMetrics SendQueue => _outgoing.Metrics;
    private long _roundTripMs = -1;

    public byte[]? FileStreamKey => IsAuthenticated ? _fileStreamKey?.ToArray() : null;
    public bool SupportsVerifiedFiles { get; private set; }

    public byte[] DeriveVerifiedFileKey(ReadOnlySpan<byte> label, byte[] context) =>
        IsAuthenticated && SupportsVerifiedFiles && _fileStreamKey is { } key
            ? CryptoService.DeriveSessionKey(key, label, context)
            : throw new IOException("Verified file session unavailable");
    internal VideoSession? Video => IsAuthenticated && !_videoClosed.IsCancellationRequested ? _video : null;
    internal void RevokeVideo() => _videoClosed.Cancel();
    internal Task HandshakeFinished => _handshakeFinished.Task;

    private static ReadOnlySpan<byte> KeyConfirmation => "Conduit/3 key confirmation"u8;

    public event EventHandler<Packet>? PacketReceived;
    public event EventHandler<DeviceInfo>? Handshaked;
    public event EventHandler? Disconnected;

    public PeerConnection(TcpClient client, CryptoService crypto, DeviceInfo self, AppStore store,
        string? expectedPeerId = null)
        : this(client, crypto, self, store, expectedPeerId, false, TimeProvider.System) {}

    internal PeerConnection(TcpClient client, CryptoService crypto, DeviceInfo self, AppStore store,
        string? expectedPeerId, bool manualConnect, TimeProvider clock)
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
        _manualConnect = manualConnect;
        _clock = clock;
        _outgoing = new OutgoingPackets(clock);
    }

    /// <summary>Run the handshake then loop reading packets until the peer disconnects.</summary>
    public async Task RunAsync(CancellationToken external)
    {
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(external, _closed.Token);
        Task? heartbeat = null;
        Task? writer = null;
        Task? dispatch = null;
        try
        {
            try
            {
                using var handshake = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                handshake.CancelAfter(TimeSpan.FromSeconds(10));
                await HandshakeAsync(handshake.Token).ConfigureAwait(false);
                if (!await SelectSessionAsync(handshake.Token).ConfigureAwait(false)) return;
            }
            catch (OperationCanceledException) when (!lifetime.IsCancellationRequested)
            {
                Close("handshake-timeout");
                return;
            }
            catch (InvalidDataException ex)
            {
                _log.Warning("Rejected session: {Reason}", ex.Message);
                Close("invalid-handshake");
                return;
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _log.Warning("Rejected session: malformed or incomplete handshake ({ErrorType})", ex.GetType().Name);
                Close("handshake-failed");
                return;
            }
            if (Handshaked is { } handler) handler(this, Peer!);
            else MarkReady();
            _handshakeFinished.TrySetResult();
            if (!IsReady) return;
            writer = WriteLoopAsync(lifetime.Token);
            dispatch = Task.Run(() => DispatchAsync(lifetime.Token), CancellationToken.None);
            heartbeat = HeartbeatAsync(lifetime.Token);
            await ReadLoopAsync(lifetime.Token).ConfigureAwait(false);
            _incoming.Writer.TryComplete();
            await dispatch.ConfigureAwait(false);
            Close("remote-eof");
        }
        catch (OperationCanceledException) { /* expected on shutdown */ }
        catch (Exception ex)
        {
            if (IsConnected && !external.IsCancellationRequested)
                _log.Warning("Session {DeviceId} read error {ErrorType}", Peer?.DeviceId, ex.GetType().Name);
            Close("read-failed");
        }
        finally
        {
            Close(external.IsCancellationRequested ? "shutdown" : "session-ended");
            _handshakeFinished.TrySetResult();
            if (heartbeat is not null) await heartbeat.ConfigureAwait(false);
            if (writer is not null) await writer.ConfigureAwait(false);
            if (dispatch is not null) await dispatch.ConfigureAwait(false);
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
            if (ReserveSession is not null) b["sessionLifecycle"] = 1;
            b["verifiedFiles"] = 1;
            if (_manualConnect) b["manualConnect"] = true;
        });
        byte[] localIdentity = Encoding.UTF8.GetBytes(identity.ToJson());
        await FrameCodec.WriteFrameAsync(_stream, localIdentity, ct).ConfigureAwait(false);
        var frame = await FrameCodec.ReadFrameAsync(_stream, ct, PacketScheduling.HandshakeFrameLimit, 1).ConfigureAwait(false)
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
        int proofSize = KeyConfirmation.Length + SessionCipher.Overhead;
        var proof = await FrameCodec.ReadFrameAsync(_stream, ct, proofSize, proofSize).ConfigureAwait(false);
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
            State = ConnectionState.Encrypted
        };
        PeerPublicKey = peerKey;
        PairingKey = pairingKey;
        _fileStreamKey = fileStreamKey;
        _receiveCipher = receiveCipher;
        _sendCipher = sendCipher;
        SupportsSelection = packet.GetLong("sessionLifecycle") == 1;
        SupportsVerifiedFiles = packet.Body["verifiedFiles"] is System.Text.Json.Nodes.JsonValue capability &&
            capability.TryGetValue<long>(out var version) && version == 1;
        RemoteManualConnect = SupportsSelection && packet.GetBool("manualConnect");
        lock (_stateLock)
            if (IsConnected) Transition(ConnectionState.Encrypted);
    }

    private async Task<bool> SelectSessionAsync(CancellationToken ct)
    {
        if (!IsEncrypted) return false;
        if (ReserveSession is null || !SupportsSelection)
            return ReserveSession?.Invoke(this) ?? true;

        if (ConnectionPolicy.IsSelector(_self.DeviceId, Peer!.DeviceId))
        {
            bool selected = ReserveSession(this);
            await WritePacketAsync(Packet.Create(ConnectionPolicy.SelectionPacket, b =>
            {
                b["selected"] = selected;
                b["duplicate"] = Duplicate;
            }), ct).ConfigureAwait(false);
            if (!selected)
            {
                Close(Duplicate ? "duplicate" : "selection-declined");
                return false;
            }
            return (await ReadSelectionAsync(ct).ConfigureAwait(false))?.GetBool("ack") == true;
        }

        var decision = await ReadSelectionAsync(ct).ConfigureAwait(false);
        if (decision is null) return false;
        if (decision.GetBool("selected"))
        {
            if (!ReserveSession(this)) return false;
            await WritePacketAsync(Packet.Create(ConnectionPolicy.SelectionPacket, b => b["ack"] = true), ct)
                .ConfigureAwait(false);
            return true;
        }
        Duplicate = decision.GetBool("duplicate");
        Close(Duplicate ? "duplicate" : "selection-declined");
        return false;
    }

    private async Task<Packet?> ReadSelectionAsync(CancellationToken ct)
    {
        var frame = await FrameCodec.ReadFrameAsync(_stream, ct, PacketScheduling.HandshakeFrameLimit,
            SessionCipher.Overhead + 1).ConfigureAwait(false);
        if (frame is null) return null;
        var decision = Packet.FromJson(Encoding.UTF8.GetString(_receiveCipher!.Decrypt(frame)));
        return decision.Type == ConnectionPolicy.SelectionPacket ? decision :
            throw new InvalidDataException("Expected encrypted session selection");
    }

    internal void MarkDuplicate() => Duplicate = true;

    internal void MarkReady()
    {
        lock (_stateLock)
        {
            if (!IsEncrypted) return;
            _ready = true;
            if (HasPinnedIdentity) MarkAuthenticated();
        }
    }

    internal void MarkAuthenticated()
    {
        lock (_stateLock)
        {
            if (!IsReady || !HasPinnedIdentity) return;
            WasAuthenticated = true;
            Transition(ConnectionState.Authenticated);
        }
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
            bool authenticated = State == ConnectionState.Authenticated;
            var frame = await FrameCodec.ReadFrameAsync(_stream, ct,
                authenticated ? FrameCodec.MaxFrameSize : PacketScheduling.MaxOutgoingFrame,
                SessionCipher.Overhead + 1).ConfigureAwait(false);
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
            catch (Exception ex) when (ex is CryptographicException or FormatException or
                System.Text.Json.JsonException or InvalidOperationException)
            {
                Close("invalid-packet");
                return;
            }

            if (packet.Type == PacketType.Ping)
            {
                var reply = Enqueue(Packet.Create(PacketType.Pong, b => b["replyTo"] = packet.Id), waitForSpace: false);
                if (reply.Admission != SendStatus.Accepted)
                {
                    Close("heartbeat-reply-overload");
                    return;
                }
                continue;
            }
            if (packet.Type == PacketType.Pong)
            {
                var pending = _heartbeat;
                string? replyTo = null;
                if (packet.Body.ContainsKey("replyTo"))
                {
                    if (packet.Body["replyTo"] is not System.Text.Json.Nodes.JsonValue value ||
                        !value.TryGetValue(out replyTo) || replyTo is null) continue;
                }
                if (pending?.Probe?.RoundTripMs(replyTo, NowMs()) is { } ms)
                    pending.Reply.TrySetResult(ms);
                continue;
            }

            int dispatchLimit = authenticated ? FrameCodec.MaxFrameSize : 2 * PacketScheduling.MaxOutgoingFrame;
            if (Interlocked.Add(ref _incomingBytes, frame.Length) <= dispatchLimit &&
                _incoming.Writer.TryWrite((packet, frame.Length))) continue;
            Interlocked.Add(ref _incomingBytes, -frame.Length);
            Close("packet-dispatch-overload");
            return;
        }
    }

    private async Task DispatchAsync(CancellationToken ct)
    {
        try
        {
            await foreach (var (packet, bytes) in _incoming.Reader.ReadAllAsync(ct).ConfigureAwait(false))
            {
                try
                {
                    if (IsReady) PacketReceived?.Invoke(this, packet);
                    await PairingAcknowledgment.WaitAsync(ct).ConfigureAwait(false);
                }
                finally { Interlocked.Add(ref _incomingBytes, -bytes); }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        catch (Exception ex)
        {
            _log.Warning("Packet dispatch failed for {DeviceId} ({ErrorType})", Peer?.DeviceId, ex.GetType().Name);
            Close("packet-dispatch-failed");
        }
    }

    private long NowMs() => (long)_clock.GetElapsedTime(0, _clock.GetTimestamp()).TotalMilliseconds;

    private async Task HeartbeatAsync(CancellationToken ct)
    {
        long connectedAt = NowMs();
        try
        {
            while (true)
            {
                await Task.Delay(TimeSpan.FromMilliseconds(ConnectionPolicy.HeartbeatIntervalMs), _clock, ct)
                    .ConfigureAwait(false);
                if (!IsAuthenticated && NowMs() - connectedAt >= ConnectionPolicy.UnauthenticatedLifetimeMs)
                {
                    Close("unauthenticated-session-expired");
                    return;
                }
                var ping = Packet.Create(PacketType.Ping);
                var pending = new PendingHeartbeat();
                _heartbeat = pending;
                using var timeout = new CancellationTokenSource(
                    TimeSpan.FromMilliseconds(ConnectionPolicy.HeartbeatTimeoutMs), _clock);
                using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct, timeout.Token);
                try
                {
                    var send = Enqueue(ping, waitForSpace: false,
                        starting: () => pending.Probe = new HeartbeatProbe(ping.Id, NowMs(), !SupportsSelection));
                    RequireTransmitted(await send.Completion.WaitAsync(deadline.Token).ConfigureAwait(false));
                    long ms = await pending.Reply.Task.WaitAsync(deadline.Token).ConfigureAwait(false);
                    Interlocked.Exchange(ref _roundTripMs, ms);
                    _log.Debug("Heartbeat acknowledged for {DeviceId} in {RoundTripMs} ms", Peer?.DeviceId, ms);
                }
                catch (OperationCanceledException) when (timeout.IsCancellationRequested && !ct.IsCancellationRequested)
                {
                    _log.Warning("Heartbeat timed out for {DeviceId}", Peer?.DeviceId);
                    Close("heartbeat-timeout");
                    return;
                }
                finally { _heartbeat = null; }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        catch (Exception ex)
        {
            if (!ct.IsCancellationRequested)
                _log.Debug("Heartbeat send failed for {DeviceId} ({ErrorType})", Peer?.DeviceId, ex.GetType().Name);
            Close("heartbeat-write-failed");
        }
    }

    public PacketSend Enqueue(Packet packet, bool waitForSpace = true) => Enqueue(packet, waitForSpace, null);

    private PacketSend Enqueue(Packet packet, bool waitForSpace, Action? starting) => IsReady
        ? _outgoing.Submit(packet, waitForSpace, starting: starting)
        : PacketSend.Ended(IsConnected ? SendStatus.Rejected : SendStatus.Cancelled);

    public Task<SendStatus> SendResultAsync(Packet packet, CancellationToken ct = default) => IsReady
        ? _outgoing.SendAsync(packet, ct)
        : Task.FromResult(IsConnected ? SendStatus.Rejected : SendStatus.Cancelled);

    public async Task SendAsync(Packet packet, CancellationToken ct = default) =>
        RequireTransmitted(await SendResultAsync(packet, ct).ConfigureAwait(false));

    public Task SendAuthenticatedAsync(Packet packet, CancellationToken ct = default)
    {
        if (!IsAuthenticated) throw new IOException("Authenticated session ended");
        return SendAsync(packet, ct);
    }

    private static void RequireTransmitted(SendStatus status)
    {
        if (status == SendStatus.Cancelled) throw new OperationCanceledException("Packet send cancelled");
        if (status != SendStatus.Transmitted) throw new IOException($"Packet send {status}");
    }

    private Task WritePacketAsync(Packet packet, CancellationToken ct) =>
        FrameCodec.WriteFrameAsync(_stream, _sendCipher!.Encrypt(Encoding.UTF8.GetBytes(packet.ToJson())), ct);

    private async Task WriteLoopAsync(CancellationToken ct)
    {
        try
        {
            while (await _outgoing.TakeAsync(ct).ConfigureAwait(false) is { } entry)
            {
                try
                {
                    entry.Starting?.Invoke();
                    await FrameCodec.WriteFrameAsync(_stream, _sendCipher!.Encrypt(entry.Data), ct).ConfigureAwait(false);
                    _outgoing.Complete(entry, SendStatus.Transmitted);
                }
                catch (Exception ex)
                {
                    _outgoing.Complete(entry, ct.IsCancellationRequested || State == ConnectionState.Disconnected
                        ? SendStatus.Cancelled : SendStatus.Failed);
                    if (IsConnected) _log.Warning("Session {DeviceId} write failed ({ErrorType})", Peer?.DeviceId, ex.GetType().Name);
                    Close("write-failed");
                    return;
                }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
    }

    internal bool BeginDisconnect(string reason)
    {
        lock (_stateLock)
        {
            if (!IsConnected) return false;
            _closeReason = reason;
            Transition(ConnectionState.Disconnecting);
        }
        RevokeVideo();
        return true;
    }

    internal async Task CloseWithAsync(Packet packet)
    {
        try
        {
            using var farewell = new CancellationTokenSource(TimeSpan.FromSeconds(1));
            RequireTransmitted(await _outgoing.Submit(packet, waitForSpace: false, farewell: true)
                .Completion.WaitAsync(farewell.Token).ConfigureAwait(false));
        }
        catch (Exception ex) { _log.Debug("Farewell failed ({ErrorType})", ex.GetType().Name); }
        finally { Close("farewell"); }
    }

    internal void Close(string reason)
    {
        lock (_stateLock)
        {
            if (_state == ConnectionState.Disconnected) return;
            if (_state != ConnectionState.Disconnecting)
            {
                _closeReason = reason;
                Transition(ConnectionState.Disconnecting);
            }
            _client.Dispose();
            Transition(ConnectionState.Disconnected);
        }
        _outgoing.Close();
        _incoming.Writer.TryComplete();
        while (_incoming.Reader.TryRead(out var pending)) Interlocked.Add(ref _incomingBytes, -pending.Bytes);
        _closed.Cancel();
        RevokeVideo();
    }

    private void Transition(ConnectionState next)
    {
        if (_state == next) return;
        _log.Information("Session {DeviceId}: {PreviousState} -> {State} ({Reason})",
            Peer?.DeviceId ?? _expectedPeerId, _state, next, _closeReason);
        _state = next;
    }

    public ValueTask DisposeAsync()
    {
        Close("disposed");
        return ValueTask.CompletedTask;
    }
}
