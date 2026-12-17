using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Serilog;

namespace Conduit.Core.Networking;

public sealed class PacketEventArgs(DeviceInfo peer, Packet packet, VideoSession? video) : EventArgs
{
    public DeviceInfo Peer { get; } = peer;
    public Packet Packet { get; } = packet;
    public VideoSession? Video { get; } = video;
}

public sealed class PairingRequestEventArgs(DeviceInfo peer, string code, Action<bool> respond,
    CancellationToken closed) : EventArgs
{
    public DeviceInfo Peer { get; } = peer;
    public string Code { get; } = code;
    public CancellationToken Closed { get; } = closed;
    /// <summary>
    /// Called by the UI with the user's decision. The decision is delivered asynchronously (the
    /// UI can show a non-blocking prompt), and only the first call is honoured.
    /// </summary>
    public Action<bool> Respond { get; } = respond;
}

/// <summary>
/// The engine that ties discovery, connections, pairing and the encrypted session together.
/// The UI layer creates one of these, subscribes to its events, and calls SendToAsync.
/// </summary>
public sealed class ConduitNode : IAsyncDisposable
{
    private readonly ILogger _log = ConduitLog.For("Node");
    private readonly AppStore _store;
    private readonly CryptoService _crypto;
    private readonly DeviceInfo _self;
    private readonly DeviceDiscovery _discovery;
    private readonly ConcurrentDictionary<string, PeerConnection> _peers = new();
    private readonly ConcurrentDictionary<string, DeviceInfo> _known = new();
    private readonly object _pairingLock = new();
    private readonly Queue<long> _pairingStarts = new();
    private PairingAttempt? _pairing;

    private sealed record PairingAttempt(PeerConnection Connection, PairingTransaction Transaction)
    {
        public CancellationTokenSource Closed { get; } = new();
    }

    // Devices the user manually disconnected: don't auto-reconnect until they reconnect.
    private readonly ConcurrentDictionary<string, byte> _suppressReconnect = new();

    // Devices with an outbound dial already in flight — stops a second beacon from
    // opening a duplicate connection before the first has finished its handshake.
    private readonly ConcurrentDictionary<string, TaskCompletionSource> _connecting = new();

    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptTask;
    private Task? _heartbeatTask;

    public IReadOnlyCollection<DeviceInfo> KnownDevices => _known.Values.ToList();
    public DeviceInfo Self => _self;

    public event EventHandler? DevicesChanged;
    public event EventHandler<DeviceInfo>? PeerConnected;
    public event EventHandler<DeviceInfo>? PeerDisconnected;
    public event EventHandler<PacketEventArgs>? PacketReceived;
    public event EventHandler<PairingRequestEventArgs>? PairingRequested;

    public ConduitNode(AppStore store)
    {
        _store = store;
        _crypto = CryptoService.LoadOrCreate(store.Config.PrivateKey, out var privateKey);
        if (store.Config.PrivateKey != privateKey)
        {
            store.Config.PrivateKey = privateKey;
            store.Save();
        }

        _self = new DeviceInfo
        {
            DeviceId = store.Config.DeviceId,
            Name = store.Config.DeviceName,
            Type = DeviceType.Windows,
            TcpPort = ConduitPorts.Tcp
        };
        _discovery = new DeviceDiscovery(_self);
        _discovery.BeaconReceived += OnBeaconReceived;
    }

    public async Task StartAsync()
    {
        _cts = new CancellationTokenSource();

        // Surface remembered peers up front (as offline) so the user can see and manage
        // them before any beacon arrives — including stale ones left by a peer reinstall.
        foreach (var p in _store.Config.PairedDevices)
            _known.TryAdd(p.DeviceId, new DeviceInfo
            {
                DeviceId = p.DeviceId, Name = p.Name, Type = p.Type, IsPaired = true
            });

        _listener = new TcpListener(IPAddress.Any, ConduitPorts.Tcp);
        _listener.Start();
        _acceptTask = Task.Run(() => AcceptLoopAsync(_cts.Token));

        _discovery.Start();
        await _discovery.AnnounceAsync().ConfigureAwait(false);

        _heartbeatTask = Task.Run(() => HeartbeatLoopAsync(_cts.Token));
        _log.Information("Conduit node '{Name}' started on TCP {Port}", _self.Name, ConduitPorts.Tcp);
    }

    // ---- Incoming connections -------------------------------------------------

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var client = await _listener!.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                _log.Debug("Incoming TCP from {Remote}", client.Client.RemoteEndPoint);
                _ = HandleConnectionAsync(client, ct);
            }
            catch (OperationCanceledException) { break; }
            catch (Exception ex)
            {
                _log.Warning(ex, "Accept loop error");
            }
        }
    }

    private async Task HandleConnectionAsync(TcpClient client, CancellationToken ct)
    {
        var conn = new PeerConnection(client, _crypto, _self, _store);
        WireConnection(conn);
        await conn.RunAsync(ct).ConfigureAwait(false);
    }

    // ---- Outgoing connections (triggered by beacons) --------------------------

    private void OnBeaconReceived(object? sender, BeaconEventArgs e)
    {
        var device = e.Device;
        device.IsPaired = _store.IsPaired(device.DeviceId);
        bool isNew = !_known.ContainsKey(device.DeviceId);
        _known.AddOrUpdate(device.DeviceId, device, (_, existing) =>
        {
            existing.Name = device.Name;
            existing.IpAddress = device.IpAddress;
            existing.TcpPort = device.TcpPort;
            existing.LastSeen = DateTimeOffset.UtcNow;
            // Refresh pairing status on the retained entry too, so forget/pair on the other
            // side is reflected even when we only ever hear beacons from this peer.
            existing.IsPaired = device.IsPaired;
            return existing;
        });

        if (isNew)
        {
            _log.Information("Discovered {Device}", device);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        }

        // Auto-connect to paired peers that aren't connected yet — unless the user
        // manually disconnected this one. Only one side dials (the smaller DeviceId);
        // the other only accepts. Both sides auto-dialing races to open two sockets at
        // once and can "glare" — each keeps a different one and closes the other — which
        // churns the session and breaks transfers. Explicit/pairing connects bypass this.
        if (device.IsPaired && !_peers.ContainsKey(device.DeviceId) && device.IpAddress is not null
            && !_suppressReconnect.ContainsKey(device.DeviceId)
            && string.CompareOrdinal(_self.DeviceId, device.DeviceId) < 0)
            _ = ConnectAsync(device);
    }

    public async Task ConnectAsync(DeviceInfo device)
    {
        // An explicit connect clears any manual-disconnect suppression.
        _suppressReconnect.TryRemove(device.DeviceId, out _);
        if (_peers.ContainsKey(device.DeviceId) || device.IpAddress is null) return;
        // Pairing and discovery can share the same in-flight handshake.
        var ready = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var pending = _connecting.GetOrAdd(device.DeviceId, ready);
        if (pending != ready)
        {
            await pending.Task.ConfigureAwait(false);
            return;
        }
        var client = new TcpClient();
        try
        {
            _log.Information("Connecting to {Device} @ {Ip}:{Port}", device, device.IpAddress, device.TcpPort);
            var ct = _cts!.Token;
            using var dialTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            dialTimeout.CancelAfter(TimeSpan.FromSeconds(5));
            await client.ConnectAsync(device.IpAddress, device.TcpPort, dialTimeout.Token).ConfigureAwait(false);
            var conn = new PeerConnection(client, _crypto, _self, _store, device.DeviceId);
            WireConnection(conn);
            _ = conn.RunAsync(ct);
            await conn.HandshakeFinished.ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            client.Dispose();
            _log.Warning(ex, "Failed to connect to {Device}", device);
        }
        finally
        {
            _connecting.TryRemove(device.DeviceId, out _);
            ready.TrySetResult();
        }
    }

    private void WireConnection(PeerConnection conn)
    {
        conn.Handshaked += (_, peer) =>
        {
            // A completed session means someone reconnected on purpose — allow auto-reconnect again.
            _suppressReconnect.TryRemove(peer.DeviceId, out byte _);
            peer.IsPaired = conn.IsAuthenticated;

            // Keep exactly one live session per peer. A burst of duplicate connections
            // (both sides dialing, or several beacons before the first handshake lands)
            // would otherwise let a single file's packets race across sockets and
            // truncate session-based transfers. Adopt the first connection to arrive and
            // drop any later duplicate — never the established one, which may be mid-transfer.
            if (!_peers.TryAdd(peer.DeviceId, conn))
            {
                _log.Information("Duplicate session with {Peer}; dropping the redundant connection", peer);
                _ = conn.DisposeAsync();
                return;
            }

            _known[peer.DeviceId] = peer;
            PruneStaleDuplicates(peer);
            _log.Information("Peer connected: {Peer} (paired={Paired})", peer, peer.IsPaired);
            PeerConnected?.Invoke(this, peer);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        };
        conn.PacketReceived += (_, packet) => OnPacket(conn, packet);
        conn.Disconnected += (_, _) =>
        {
            InvalidatePairing(conn);
            if (conn.Peer is not { } p) return;

            // Only the currently-registered connection owns the peer entry. A superseded
            // duplicate that closes must not evict the live session or fire "disconnected".
            bool wasCurrent = ((ICollection<KeyValuePair<string, PeerConnection>>)_peers)
                .Remove(new KeyValuePair<string, PeerConnection>(p.DeviceId, conn));
            if (!wasCurrent) return;

            p.State = ConnectionState.Disconnected;
            PeerDisconnected?.Invoke(this, p);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        };
    }

    private void OnPacket(PeerConnection conn, Packet packet)
    {
        if (conn.Peer is not { } peer || !IsCurrentSession(conn, peer)) return;

        switch (packet.Type)
        {
            case PacketType.PairRequest:
            case PacketType.PairCommit:
            case PacketType.PairNonce:
            case PacketType.PairResponse:
            case PacketType.PairFinalize:
            case PacketType.PairCancel:
                HandlePairingPacket(conn, peer, packet);
                return;
            case PacketType.Disconnect:
                InvalidatePairing(conn);
                _log.Information("{Peer} disconnected", peer);
                _suppressReconnect[peer.DeviceId] = 1;
                _ = conn.DisposeAsync();
                return;
            case PacketType.Unpair:
                lock (_pairingLock)
                {
                    if (!conn.IsAuthenticated)
                    {
                        _log.Warning("Rejected unpair from an unauthenticated session");
                        return;
                    }
                    _suppressReconnect[peer.DeviceId] = 1;
                    _store.RemovePaired(peer.DeviceId);
                    peer.IsPaired = false;
                    _ = conn.DisposeAsync();
                }
                _log.Information("{Peer} asked to unpair", peer);
                DevicesChanged?.Invoke(this, EventArgs.Empty);
                return;
            default:
                if (!conn.IsAuthenticated)
                {
                    _log.Warning("Dropped {Type} from an unauthenticated session", packet.Type);
                    return;
                }
                PacketReceived?.Invoke(this, new PacketEventArgs(peer, packet, conn.Video));
                return;
        }
    }

    // ---- Pairing --------------------------------------------------------------

    private void HandlePairingPacket(PeerConnection conn, DeviceInfo peer, Packet packet)
    {
        bool paired = false;
        lock (_pairingLock)
        {
            if (!IsCurrentSession(conn, peer)) return;
            if (packet.Type == PacketType.PairRequest)
            {
                if (!PairingTransaction.IsRequestId(packet.Id) ||
                    PairingTransaction.StringField(packet, "requestId") != packet.Id) return;
                bool isCurrentAttempt = _pairing is { } current && ReferenceEquals(current.Connection, conn);
                if (isCurrentAttempt && _pairing!.Transaction.Id == packet.Id) return;

                var attempt = BeginPairing(conn, packet.Id, initiator: false);
                _ = SendPairingAsync(conn, attempt is not null ? attempt.Transaction.Commit() :
                    Packet.Create(PacketType.PairCancel, b => b["requestId"] = packet.Id),
                    closeAfter: attempt is null && !isCurrentAttempt && !conn.IsAuthenticated);
            }
            else if (_pairing is { } attempt && ReferenceEquals(attempt.Connection, conn))
            {
                paired = ApplyPairingUpdate(attempt, peer, attempt.Transaction.Receive(packet, Environment.TickCount64));
            }
            else
            {
                _log.Debug("Ignored pairing message without a current transaction");
            }
        }
        if (paired) NotifyPaired(peer);
    }

    // All pairing transitions and trust writes are serialized under _pairingLock.
    private PairingAttempt? BeginPairing(PeerConnection conn, string id, bool initiator)
    {
        long now = Environment.TickCount64;
        while (_pairingStarts.TryPeek(out long start) && now - start >= PairingTransaction.LifetimeMs)
            _pairingStarts.Dequeue();

        if (_pairing is not null || conn.PairingStarted || conn.IsAuthenticated ||
            _pairingStarts.Count >= 3 || (_pairingStarts.Count > 0 && now - _pairingStarts.Last() < 3_000))
        {
            _log.Debug("Pairing attempt rejected by session or rate limit");
            return null;
        }

        conn.PairingStarted = true;
        _pairingStarts.Enqueue(now);
        var attempt = new PairingAttempt(conn, new PairingTransaction(id, initiator, conn.PairingKey, now));
        _pairing = attempt;
        _ = ExpirePairingAsync(attempt);
        return attempt;
    }

    private async Task ExpirePairingAsync(PairingAttempt attempt)
    {
        try
        {
            await Task.Delay(PairingTransaction.LifetimeMs, attempt.Closed.Token).ConfigureAwait(false);
            lock (_pairingLock)
            {
                if (ReferenceEquals(_pairing, attempt))
                    ApplyPairingUpdate(attempt, attempt.Connection.Peer!, attempt.Transaction.Cancel());
            }
        }
        catch (OperationCanceledException) when (attempt.Closed.IsCancellationRequested) { }
    }

    private bool ApplyPairingUpdate(PairingAttempt attempt, DeviceInfo peer, PairingUpdate update)
    {
        var conn = attempt.Connection;
        switch (update.Outcome)
        {
            case PairingOutcome.Ignored:
                _log.Debug("Ignored out-of-sequence or mismatched pairing message");
                return false;
            case PairingOutcome.Cancelled:
                EndPairing(attempt);
                if (update.Reply is { } cancellation) _ = SendPairingAsync(conn, cancellation, closeAfter: true);
                else _ = conn.DisposeAsync();
                return false;
            case PairingOutcome.Confirmed:
                if (attempt.Transaction.HasExpired(Environment.TickCount64) || !TrustPeer(conn, peer))
                {
                    EndPairing(attempt);
                    _ = SendPairingAsync(conn, attempt.Transaction.Cancel().Reply!, closeAfter: true);
                    return false;
                }
                if (update.Reply is { } approval) _ = SendPairingAsync(conn, approval);
                EndPairing(attempt);
                return true;
            default:
                Task<bool> sent = update.Reply is { } reply ? SendPairingAsync(conn, reply) : Task.FromResult(true);
                if (update.Code is { } code)
                    _ = Task.Run(async () =>
                    {
                        if (await sent.ConfigureAwait(false) && !attempt.Closed.IsCancellationRequested)
                            ShowPairingPrompt(attempt, peer, code);
                    });
                return false;
        }
    }

    private void ShowPairingPrompt(PairingAttempt attempt, DeviceInfo peer, string code)
    {
        void Respond(bool accepted)
        {
            bool paired;
            lock (_pairingLock)
            {
                if (!ReferenceEquals(_pairing, attempt) || !IsCurrentSession(attempt.Connection, peer)) return;
                paired = ApplyPairingUpdate(attempt, peer, attempt.Transaction.Respond(accepted, Environment.TickCount64));
            }
            if (paired) NotifyPaired(peer);
        }

        if (PairingRequested is { } handler)
            handler(this, new PairingRequestEventArgs(peer, code, Respond, attempt.Closed.Token));
        else
            Respond(false);
    }

    private async Task<bool> SendPairingAsync(PeerConnection conn, Packet packet, bool closeAfter = false)
    {
        try
        {
            await conn.SendAsync(packet).ConfigureAwait(false);
            return true;
        }
        catch (Exception ex)
        {
            _log.Debug("Pairing send failed ({ErrorType})", ex.GetType().Name);
            await conn.DisposeAsync().ConfigureAwait(false);
            return false;
        }
        finally
        {
            if (closeAfter) await conn.DisposeAsync().ConfigureAwait(false);
        }
    }

    private void EndPairing(PairingAttempt attempt)
    {
        _pairing = null;
        attempt.Closed.Cancel();
    }

    private void InvalidatePairing(PeerConnection conn)
    {
        lock (_pairingLock)
        {
            if (_pairing is { } attempt && ReferenceEquals(attempt.Connection, conn))
                EndPairing(attempt);
        }
    }

    private bool IsCurrentSession(PeerConnection conn, DeviceInfo peer) =>
        conn.IsEncrypted && _peers.TryGetValue(peer.DeviceId, out var current) && current == conn;

    private bool TrustPeer(PeerConnection conn, DeviceInfo peer)
    {
        if (!IsCurrentSession(conn, peer) || conn.PeerPublicKey is not { } publicKey)
            return false;
        if (!_store.TryAddPaired(new PairedDevice
        {
            DeviceId = peer.DeviceId, Name = peer.Name, Type = peer.Type, PublicKey = publicKey
        }))
        {
            _log.Warning("Rejected pairing because the stored identity key differs");
            return false;
        }
        peer.IsPaired = true;
        return true;
    }

    private void NotifyPaired(DeviceInfo peer)
    {
        PruneStaleDuplicates(peer);
        DevicesChanged?.Invoke(this, EventArgs.Empty);
    }


    /// <summary>
    /// Trim stale discovery entries while retaining every stored pairing.
    /// </summary>
    private void PruneStaleDuplicates(DeviceInfo live)
    {
        if (!live.IsPaired) return;
        var stale = _known.Values
            .Where(d => d.DeviceId != live.DeviceId
                        && !_peers.ContainsKey(d.DeviceId)
                        && !_store.IsPaired(d.DeviceId)
                        && d.Type == live.Type
                        && string.Equals(d.Name, live.Name, StringComparison.OrdinalIgnoreCase))
            .ToList();
        if (stale.Count == 0) return;

        foreach (var d in stale)
        {
            _known.TryRemove(d.DeviceId, out _);
            _suppressReconnect.TryRemove(d.DeviceId, out _);
            _log.Information("Pruned stale duplicate {Old}, superseded by {New}", d, live);
        }
        DevicesChanged?.Invoke(this, EventArgs.Empty);
    }

    /// <summary>Begin numeric comparison with a discovered device.</summary>
    public async Task StartPairingAsync(DeviceInfo device)
    {
        if (!_peers.TryGetValue(device.DeviceId, out var conn))
        {
            await ConnectAsync(device).ConfigureAwait(false);
            _peers.TryGetValue(device.DeviceId, out conn);
        }
        if (conn is null) throw new InvalidOperationException("Not connected to device");

        Task<bool> sent;
        lock (_pairingLock)
        {
            var request = Packet.Create(PacketType.PairRequest);
            request.Body["requestId"] = request.Id;
            if (!IsCurrentSession(conn, device) || BeginPairing(conn, request.Id, initiator: true) is null)
                throw new InvalidOperationException("Pairing is unavailable right now. If an attempt is active, finish it before retrying.");
            sent = SendPairingAsync(conn, request);
        }
        if (!await sent.ConfigureAwait(false))
            throw new IOException("Could not send pairing request");
    }


    // ---- Sending --------------------------------------------------------------

    public bool IsConnected(string deviceId) => _peers.ContainsKey(deviceId);

    /// <summary>The address of the live authenticated peer for opening feature side channels.</summary>
    public string? IpFor(string deviceId) =>
        _peers.TryGetValue(deviceId, out var conn) && conn.IsAuthenticated ? conn.RemoteAddress : null;

    /// <summary>
    /// The file-stream key for a live, authenticated session.
    /// </summary>
    public byte[]? SessionKeyFor(string deviceId) =>
        _peers.TryGetValue(deviceId, out var conn) ? conn.FileStreamKey : null;

    public VideoRequest? CreateVideoRequest(string deviceId, VideoKind kind) =>
        _peers.TryGetValue(deviceId, out var conn) ? conn.Video?.Create(kind) : null;

    public async Task<bool> SendVideoAsync(VideoRequest request, Packet packet)
    {
        if (!_peers.TryGetValue(request.Session.DeviceId, out var conn) ||
            !ReferenceEquals(conn.Video, request.Session))
            return false;
        packet.Body["streamId"] = request.StreamId;
        try
        {
            await conn.SendAsync(packet, request.Session.Closed).ConfigureAwait(false);
            return true;
        }
        catch (Exception ex)
        {
            _log.Debug(ex, "Video control send failed");
            return false;
        }
    }

    /// <summary>
    /// Drop the live session with a device and stop auto-reconnecting to it until the user
    /// explicitly connects again (or the app restarts).
    /// </summary>
    public async Task DisconnectAsync(string deviceId)
    {
        _suppressReconnect[deviceId] = 1;
        if (_peers.TryGetValue(deviceId, out var conn))
        {
            conn.RevokeVideo();
            InvalidatePairing(conn);
            _log.Information("Disconnecting from {Id} (manual)", deviceId);
            // Tell the peer so it also stops auto-reconnecting, then close.
            try { await conn.SendAsync(Packet.Create(PacketType.Disconnect)).ConfigureAwait(false); }
            catch (Exception ex) { _log.Debug(ex, "Could not send disconnect notice to {Id}", deviceId); }
            await conn.DisposeAsync().ConfigureAwait(false);
        }
    }

    /// <summary>
    /// Forget a device completely: drop any live session, delete the stored pairing, and remove
    /// it from the device list. Used to clear out stale entries (e.g. a peer that was reinstalled
    /// and now shows up under a new identity, leaving the old one orphaned).
    /// </summary>
    public async Task ForgetAsync(string deviceId)
    {
        // Tell the peer to forget us too, so it doesn't keep the pairing and immediately try to
        // reconnect/re-pair, leaving the two sides in a mismatched paired/unpaired limbo.
        if (_peers.TryGetValue(deviceId, out var conn) && conn.IsAuthenticated)
        {
            conn.RevokeVideo();
            try { await conn.SendAsync(Packet.Create(PacketType.Unpair)).ConfigureAwait(false); }
            catch (Exception ex) { _log.Debug(ex, "Could not send unpair notice to {Id}", deviceId); }
        }
        await DisconnectAsync(deviceId).ConfigureAwait(false);
        lock (_pairingLock) _store.RemovePaired(deviceId);
        _known.TryRemove(deviceId, out _);
        _suppressReconnect.TryRemove(deviceId, out _);
        _log.Information("Forgot device {Id}", deviceId);
        DevicesChanged?.Invoke(this, EventArgs.Empty);
    }

    public async Task<bool> SendToAsync(string deviceId, Packet packet)
    {
        if (_peers.TryGetValue(deviceId, out var conn))
        {
            if (packet.Type is not (PacketType.Ping or PacketType.Pong) && !conn.IsAuthenticated)
                return false;
            try
            {
                await conn.SendAsync(packet).ConfigureAwait(false);
                return true;
            }
            catch (Exception ex)
            {
                _log.Warning(ex, "Send to {Id} failed", deviceId);
            }
        }
        else
        {
            _log.Debug("No active connection to {Id}; dropping {Type}", deviceId, packet.Type);
        }
        return false;
    }

    public async Task BroadcastAsync(Packet packet)
    {
        foreach (var id in _peers.Keys)
            await SendToAsync(id, packet).ConfigureAwait(false);
    }

    // ---- Heartbeat ------------------------------------------------------------

    private async Task HeartbeatLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try { await Task.Delay(TimeSpan.FromSeconds(15), ct).ConfigureAwait(false); }
            catch (OperationCanceledException) { break; }

            foreach (var id in _peers.Keys)
                await SendToAsync(id, Packet.Create(PacketType.Ping)).ConfigureAwait(false);
        }
    }

    public async ValueTask DisposeAsync()
    {
        _cts?.Cancel();
        foreach (var conn in _peers.Values)
        {
            InvalidatePairing(conn);
            await conn.DisposeAsync().ConfigureAwait(false);
        }
        _discovery.Dispose();
        _listener?.Stop();
        _cts?.Dispose();
        _log.Information("Conduit node stopped");
    }
}
