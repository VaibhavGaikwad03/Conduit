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

public sealed class PacketEventArgs(DeviceInfo peer, Packet packet, PeerConnection session) : EventArgs
{
    public DeviceInfo Peer { get; } = peer;
    public Packet Packet { get; } = packet;
    public PeerConnection Session { get; } = session;
    public VideoSession? Video { get; } = session.Video;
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

    // The pairing lock also serializes peer ownership, dials, and reconnect policy.
    private readonly HashSet<string> _held = [];
    private readonly Dictionary<string, Dial> _connecting = [];
    private readonly Dictionary<string, Retry> _retries = [];
    private readonly Dictionary<string, long> _endpointSeen = [];
    private readonly Dictionary<TcpClient, PeerConnection?> _sockets = [];
    private readonly HashSet<TcpClient> _pending = [];
    private readonly HashSet<Task> _workers = [];
    private readonly CancellationTokenSource _cts = new();
    private readonly TimeProvider _clock;
    private readonly int _port;
    private readonly bool _useDiscovery;
    private TcpListener? _listener;
    private Task? _shutdown;
    private bool _running;

    private sealed record Dial(TcpClient Client, bool Manual)
    {
        public TaskCompletionSource<bool> Ready { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    }

    private sealed class Retry
    {
        public CancellationTokenSource Cancel { get; } = new();
    }

    public IReadOnlyCollection<DeviceInfo> KnownDevices
    {
        get
        {
            lock (_pairingLock) return _known.Values.Select(device => device.Snapshot()).ToArray();
        }
    }
    public DeviceInfo Self => _self;

    public event EventHandler? DevicesChanged;
    public event EventHandler<DeviceInfo>? PeerConnected;
    public event EventHandler<DeviceInfo>? PeerDisconnected;
    public event EventHandler<PacketEventArgs>? PacketReceived;
    public event EventHandler<PairingRequestEventArgs>? PairingRequested;

    public ConduitNode(AppStore store) : this(store, ConduitPorts.Tcp, TimeProvider.System, true) {}

    internal ConduitNode(AppStore store, int port, TimeProvider clock, bool useDiscovery)
    {
        _port = port;
        _clock = clock;
        _useDiscovery = useDiscovery;
        _store = store;
        _crypto = store.Identity;

        _self = new DeviceInfo
        {
            DeviceId = store.Config.DeviceId,
            Name = store.Config.DeviceName,
            Type = DeviceType.Windows,
            TcpPort = port
        };
        _discovery = new DeviceDiscovery(_self);
        _discovery.BeaconReceived += OnBeaconReceived;
    }

    public Task StartAsync()
    {
        lock (_pairingLock)
        {
            ObjectDisposedException.ThrowIf(_shutdown is not null, this);
            if (_running) return Task.CompletedTask;

            foreach (var p in _store.Config.PairedDevices)
                _known.TryAdd(p.DeviceId, new DeviceInfo
                {
                    DeviceId = p.DeviceId, Name = p.Name, Type = p.Type, IsPaired = true,
                    State = ConnectionState.Disconnected
                });

            var listener = new TcpListener(IPAddress.Any, _port);
            try
            {
                listener.Start();
                _self.TcpPort = ((IPEndPoint)listener.LocalEndpoint).Port;
                if (_useDiscovery) _discovery.Start();
            }
            catch
            {
                listener.Stop();
                throw;
            }
            _listener = listener;
            _running = true;
            TrackLocked(() => AcceptLoopAsync(listener));
        }
        _log.Information("Conduit node {DeviceId} started on TCP {Port}", _self.DeviceId, _self.TcpPort);
        return Task.CompletedTask;
    }

    private void TrackLocked(Func<Task> work)
    {
        TrackLocked(Task.Run(work));
    }

    private void TrackLocked(Task task)
    {
        _workers.Add(task);
        _ = task.ContinueWith(finished =>
        {
            lock (_pairingLock) _workers.Remove(finished);
            if (finished.Exception is { } ex)
                _log.Warning("Node worker failed ({ErrorType})", ex.GetBaseException().GetType().Name);
        }, CancellationToken.None, TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
    }

    private async Task AcceptLoopAsync(TcpListener listener)
    {
        while (!_cts.IsCancellationRequested)
        {
            try
            {
                var client = await listener.AcceptTcpClientAsync(_cts.Token).ConfigureAwait(false);
                lock (_pairingLock)
                {
                    if (OwnSocketLocked(client))
                        StartSessionLocked(client, null, null);
                    else
                        client.Dispose();
                }
            }
            catch (Exception) when (_cts.IsCancellationRequested) { return; }
            catch (SocketException ex)
            {
                _log.Warning("TCP accept failed ({SocketError})", ex.SocketErrorCode);
                try { await Task.Delay(500, _cts.Token).ConfigureAwait(false); }
                catch (OperationCanceledException) { return; }
            }
        }
    }

    private bool OwnSocketLocked(TcpClient client)
    {
        if (!_running || _pending.Count >= ConnectionPolicy.PendingLimit) return false;
        _sockets.Add(client, null);
        _pending.Add(client);
        return true;
    }

    private PeerConnection? StartSessionLocked(TcpClient client, string? id, Dial? dial)
    {
        try
        {
            var conn = new PeerConnection(client, _crypto, _self, _store, id, dial?.Manual == true, _clock);
            _sockets[client] = conn;
            conn.ReserveSession = ReserveSession;
            conn.Handshaked += (_, peer) => Activate(client, conn, peer);
            conn.PacketReceived += (_, packet) => OnPacket(conn, packet);
            conn.Disconnected += (_, _) => SessionEnded(conn);
            TrackLocked(async () =>
            {
                try { await conn.RunAsync(_cts.Token).ConfigureAwait(false); }
                finally
                {
                    lock (_pairingLock) ReleaseSocketLocked(client);
                }
            });
            if (id is not null) RefreshStateLocked(id);
            return conn;
        }
        catch (Exception ex)
        {
            _log.Debug("Could not open TCP session ({ErrorType})", ex.GetType().Name);
            ReleaseSocketLocked(client);
            return null;
        }
    }

    private void ReleaseSocketLocked(TcpClient client)
    {
        _pending.Remove(client);
        if (_sockets.Remove(client)) client.Dispose();
    }

    private long NowMs() => (long)_clock.GetElapsedTime(0, _clock.GetTimestamp()).TotalMilliseconds;

    private void OnBeaconReceived(object? sender, BeaconEventArgs e) => ObserveEndpoint(e.Device);

    internal void ObserveEndpoint(DeviceInfo device)
    {
        if (device.Protocol != ConduitPorts.ProtocolVersion || device.IpAddress is null ||
            device.TcpPort is < 1 or > 65535 || device.DeviceId == _self.DeviceId) return;

        bool changed;
        lock (_pairingLock)
        {
            if (!_running) return;
            var entry = _known.GetOrAdd(device.DeviceId, _ => new DeviceInfo
            {
                DeviceId = device.DeviceId, Name = device.Name, Type = device.Type
            });
            changed = entry.IpAddress != device.IpAddress || entry.TcpPort != device.TcpPort;
            if (!_peers.ContainsKey(device.DeviceId)) entry.Name = device.Name;
            entry.IpAddress = device.IpAddress;
            entry.TcpPort = device.TcpPort;
            entry.LastSeen = DateTimeOffset.UtcNow;
            entry.IsPaired = _store.IsPaired(device.DeviceId);
            _endpointSeen[device.DeviceId] = NowMs();
            ScheduleRetryLocked(device.DeviceId);
        }
        if (changed) DevicesChanged?.Invoke(this, EventArgs.Empty);
    }

    public Task ConnectAsync(DeviceInfo device)
    {
        lock (_pairingLock)
        {
            if (!_running) return Task.CompletedTask;
            _held.Remove(device.DeviceId);
            CancelRetryLocked(device.DeviceId);
            if (!(_peers.TryGetValue(device.DeviceId, out var active) && active.IsReady) &&
                _connecting.TryGetValue(device.DeviceId, out var pending) && !pending.Manual)
                CancelDialLocked(device.DeviceId, null);
            if (!_known.ContainsKey(device.DeviceId)) _known.TryAdd(device.DeviceId, device);
            var endpoint = _known[device.DeviceId].IpAddress is not null ? _known[device.DeviceId] : device;
            return StartDialLocked(endpoint, manual: true);
        }
    }

    private Task<bool> StartDialLocked(DeviceInfo endpoint, bool manual)
    {
        string id = endpoint.DeviceId;
        if (!_running || endpoint.IpAddress is not { } ip) return Task.FromResult(false);
        if (_peers.TryGetValue(id, out var existing) && existing.IsReady) return Task.FromResult(true);
        if (_connecting.TryGetValue(id, out var pending)) return pending.Ready.Task;
        var client = new TcpClient();
        if (!OwnSocketLocked(client))
        {
            client.Dispose();
            return Task.FromResult(false);
        }
        var dial = new Dial(client, manual);
        _connecting.Add(id, dial);
        int port = endpoint.TcpPort;
        RefreshStateLocked(id);
        TrackLocked(() => DialAsync(id, ip, port, dial));
        return dial.Ready.Task;
    }

    private async Task DialAsync(string id, string address, int port, Dial dial)
    {
        PeerConnection? conn = null;
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(_cts.Token);
            timeout.CancelAfter(TimeSpan.FromSeconds(5));
            await dial.Client.ConnectAsync(address, port, timeout.Token).ConfigureAwait(false);
            lock (_pairingLock)
            {
                if (!_running || !_connecting.TryGetValue(id, out var current) || current != dial) return;
                conn = StartSessionLocked(dial.Client, id, dial);
            }
            if (conn is null) return;
            await conn.HandshakeFinished.ConfigureAwait(false);
            // In a crossed dial, the winning inbound handshake completes the same readiness signal.
            if (conn.Duplicate && !_cts.IsCancellationRequested)
                await dial.Ready.Task.WaitAsync(TimeSpan.FromSeconds(10), _cts.Token).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            if (!_cts.IsCancellationRequested)
                _log.Debug("Dial {DeviceId} failed ({ErrorType})", id, ex.GetType().Name);
        }
        finally
        {
            lock (_pairingLock)
            {
                if (conn is null) ReleaseSocketLocked(dial.Client);
                if (_connecting.TryGetValue(id, out var current) && current == dial)
                {
                    _connecting.Remove(id);
                    dial.Ready.TrySetResult(_peers.TryGetValue(id, out var active) && active.IsReady);
                    RefreshStateLocked(id);
                    ScheduleRetryLocked(id);
                }
            }
        }
    }

    private bool ReserveSession(PeerConnection conn)
    {
        var peer = conn.Peer!;
        lock (_pairingLock)
        {
            if (!_running || !conn.IsEncrypted ||
                (_held.Contains(peer.DeviceId) && !(conn.RemoteManualConnect && conn.HasPinnedIdentity)))
                return false;
            if (_peers.TryGetValue(peer.DeviceId, out var existing) && existing.IsConnected)
            {
                conn.MarkDuplicate();
                _log.Debug("Session rejected for {DeviceId} ({Reason})", peer.DeviceId, "duplicate");
                return false;
            }
            _peers[peer.DeviceId] = conn;
            RefreshStateLocked(peer.DeviceId);
            return true;
        }
    }

    private void Activate(TcpClient client, PeerConnection conn, DeviceInfo peer)
    {
        lock (_pairingLock)
        {
            if (!_running || !conn.IsEncrypted || !_peers.TryGetValue(peer.DeviceId, out var current) ||
                current != conn || (_held.Contains(peer.DeviceId) && !(conn.RemoteManualConnect && conn.HasPinnedIdentity)))
            {
                conn.Close("inactive-selection");
                return;
            }
            conn.MarkReady();
            if (!conn.IsReady) return;

            _held.Remove(peer.DeviceId);
            peer.IsPaired = conn.IsAuthenticated;
            var entry = _known.GetOrAdd(peer.DeviceId, _ => peer);
            entry.Name = peer.Name;
            if (entry.IpAddress is null) entry.IpAddress = peer.IpAddress;
            entry.IsPaired = peer.IsPaired;
            if (entry.IpAddress == peer.IpAddress) _endpointSeen[peer.DeviceId] = NowMs();
            if (_connecting.TryGetValue(peer.DeviceId, out var dial)) dial.Ready.TrySetResult(true);
            if (conn.IsAuthenticated)
            {
                _pending.Remove(client);
                CancelRetryLocked(peer.DeviceId);
                PruneStaleDuplicates(peer);
            }
            RefreshStateLocked(peer.DeviceId);
            if (conn.IsAuthenticated) PeerConnected?.Invoke(this, entry);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    private void SessionEnded(PeerConnection conn)
    {
        lock (_pairingLock)
        {
            InvalidatePairing(conn);
            if (conn.Peer is not { } peer ||
                !_peers.TryGetValue(peer.DeviceId, out var current) || current != conn) return;
            _peers.TryRemove(peer.DeviceId, out _);
            // A live authenticated socket confirms the last endpoint even if UDP is blocked.
            if (conn.WasAuthenticated && _known.TryGetValue(peer.DeviceId, out var entry) &&
                entry.IpAddress == conn.RemoteAddress)
                _endpointSeen[peer.DeviceId] = NowMs();
            RefreshStateLocked(peer.DeviceId);
            if (!_running) return;
            ScheduleRetryLocked(peer.DeviceId);
            if (conn.WasAuthenticated) PeerDisconnected?.Invoke(this, peer);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    private void RefreshStateLocked(string id)
    {
        if (!_known.TryGetValue(id, out var entry)) return;
        ConnectionState next;
        if (_peers.TryGetValue(id, out var conn) && conn.State != ConnectionState.Disconnected)
            next = conn.State == ConnectionState.Encrypted && !conn.IsReady ? ConnectionState.Handshaking : conn.State;
        else if (_connecting.TryGetValue(id, out var dial) && !dial.Ready.Task.IsCompleted)
            next = _sockets.GetValueOrDefault(dial.Client)?.State is ConnectionState.Handshaking
                ? ConnectionState.Handshaking : ConnectionState.Connecting;
        else if (_retries.ContainsKey(id))
            next = ConnectionState.Reconnecting;
        else
            next = entry.State == ConnectionState.Discovered ? entry.State : ConnectionState.Disconnected;
        if (entry.State != next)
        {
            _log.Debug("Device {DeviceId}: {PreviousState} -> {State}", id, entry.State, next);
            entry.State = next;
            if (_running) DevicesChanged?.Invoke(this, EventArgs.Empty);
        }
    }

    private bool CanRetryLocked(string id) =>
        ConnectionPolicy.IsSelector(_self.DeviceId, id) &&
        _endpointSeen.TryGetValue(id, out long seen) &&
        ConnectionPolicy.CanRetry(_running, _store.IsPaired(id), _held.Contains(id),
            _peers.TryGetValue(id, out var active) && active.IsConnected, NowMs() - seen);

    private void ScheduleRetryLocked(string id)
    {
        if (_connecting.ContainsKey(id) || _retries.ContainsKey(id) || !CanRetryLocked(id)) return;
        var retry = new Retry();
        _retries.Add(id, retry);
        RefreshStateLocked(id);
        TrackLocked(() => RetryAsync(id, retry));
    }

    private void CancelRetryLocked(string id)
    {
        if (_retries.Remove(id, out var retry)) retry.Cancel.Cancel();
    }

    private async Task RetryAsync(string id, Retry retry)
    {
        var ct = retry.Cancel.Token;
        try
        {
            for (int failures = 0; ; failures++)
            {
                int backoff = ConnectionPolicy.RetryDelayMs(failures, Random.Shared.NextDouble());
                _log.Debug("Reconnect scheduled for {DeviceId} in {DelayMs} ms (attempt {Attempt})",
                    id, backoff, failures + 1);
                await Task.Delay(TimeSpan.FromMilliseconds(backoff), _clock, ct).ConfigureAwait(false);
                Task<bool> dial;
                lock (_pairingLock)
                {
                    if (ct.IsCancellationRequested || !CanRetryLocked(id) ||
                        !_known.TryGetValue(id, out var endpoint)) return;
                    dial = StartDialLocked(endpoint, manual: false);
                }
                if (await dial.WaitAsync(ct).ConfigureAwait(false)) return;
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        finally
        {
            lock (_pairingLock)
            {
                if (_retries.TryGetValue(id, out var current) && current == retry)
                {
                    _retries.Remove(id);
                    RefreshStateLocked(id);
                }
                retry.Cancel.Dispose();
            }
        }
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
            case PacketType.Unpair:
                lock (_pairingLock)
                {
                    if (!IsCurrentSession(conn, peer)) return;
                    bool unpair = packet.Type == PacketType.Unpair;
                    if (unpair && !conn.IsAuthenticated) return;
                    // An unpaired peer can close its own session, but cannot set an offline hold.
                    if (conn.IsAuthenticated) HoldLocked(peer.DeviceId, conn);
                    if (unpair)
                    {
                        _store.RemovePaired(peer.DeviceId);
                        peer.IsPaired = false;
                        if (_known.TryGetValue(peer.DeviceId, out var entry)) entry.IsPaired = false;
                    }
                    InvalidatePairing(conn);
                    conn.Close(unpair ? "remote-unpair" : "remote-disconnect");
                }
                return;
            default:
                if (conn.IsAuthenticated && IsCurrentSession(conn, peer))
                    PacketReceived?.Invoke(this, new PacketEventArgs(peer, packet, conn));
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
        if (paired) NotifyPaired(conn, peer);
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
        TrackLocked(() => ExpirePairingAsync(attempt));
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
                if (attempt.Transaction.HasExpired(Environment.TickCount64) || !SavePeerPin(conn, peer))
                {
                    EndPairing(attempt);
                    _ = SendPairingAsync(conn, attempt.Transaction.Cancel().Reply!, closeAfter: true);
                    return false;
                }
                EndPairing(attempt);
                if (update.Reply is not { } approval) return MarkPaired(conn, peer);

                var acknowledged = CompletePairingAsync(conn, peer, SendPairingAsync(conn, approval));
                conn.PairingAcknowledgment = acknowledged;
                TrackLocked(acknowledged);
                return false;
            default:
                Task<bool> sent = update.Reply is { } reply ? SendPairingAsync(conn, reply) : Task.FromResult(true);
                if (update.Code is { } code)
                    TrackLocked(async () =>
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
            if (paired) NotifyPaired(attempt.Connection, peer);
        }

        if (PairingRequested is { } handler)
            handler(this, new PairingRequestEventArgs(peer, code, Respond, attempt.Closed.Token));
        else
            Respond(false);
    }

    private Task<bool> SendPairingAsync(PeerConnection conn, Packet packet, bool closeAfter = false)
    {
        var send = SendPairingFrameAsync(conn, packet, closeAfter);
        TrackLocked(send);
        return send;
    }

    private async Task<bool> SendPairingFrameAsync(PeerConnection conn, Packet packet, bool closeAfter)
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
        conn.IsReady && _peers.TryGetValue(peer.DeviceId, out var current) && current == conn;

    private bool SavePeerPin(PeerConnection conn, DeviceInfo peer)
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
        return true;
    }

    private async Task CompletePairingAsync(PeerConnection conn, DeviceInfo peer, Task<bool> sent)
    {
        if (!await sent.ConfigureAwait(false)) return;
        lock (_pairingLock)
        {
            if (MarkPaired(conn, peer)) NotifyPaired(conn, peer);
        }
    }

    private bool MarkPaired(PeerConnection conn, DeviceInfo peer)
    {
        if (!IsCurrentSession(conn, peer)) return false;
        conn.MarkAuthenticated();
        if (!conn.IsAuthenticated) return false;
        peer.IsPaired = true;
        if (_known.TryGetValue(peer.DeviceId, out var entry)) entry.IsPaired = true;
        var socket = _sockets.FirstOrDefault(pair => pair.Value == conn).Key;
        if (socket is not null) _pending.Remove(socket);
        CancelRetryLocked(peer.DeviceId);
        RefreshStateLocked(peer.DeviceId);
        return true;
    }

    private void NotifyPaired(PeerConnection conn, DeviceInfo peer)
    {
        lock (_pairingLock)
        {
            if (!_running || !IsCurrentSession(conn, peer) || !conn.IsAuthenticated) return;
            PruneStaleDuplicates(peer);
            PeerConnected?.Invoke(this, peer);
            DevicesChanged?.Invoke(this, EventArgs.Empty);
        }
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
            _endpointSeen.Remove(d.DeviceId);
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

    public bool IsConnected(string deviceId) =>
        _peers.TryGetValue(deviceId, out var conn) && conn.IsAuthenticated;

    public PeerConnection? AuthenticatedSessionFor(string deviceId) =>
        _peers.TryGetValue(deviceId, out var conn) && conn.IsAuthenticated ? conn : null;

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

    private void HoldLocked(string id, PeerConnection? keep)
    {
        _held.Add(id);
        CancelRetryLocked(id);
        CancelDialLocked(id, keep);
    }

    private void CancelDialLocked(string id, PeerConnection? keep)
    {
        if (_connecting.Remove(id, out var dial))
        {
            dial.Ready.TrySetResult(false);
            if (keep is null || _sockets.GetValueOrDefault(dial.Client) != keep)
            {
                _sockets.GetValueOrDefault(dial.Client)?.Close("dial-cancelled");
                dial.Client.Dispose();
            }
        }
    }

    public Task DisconnectAsync(string deviceId) => LeaveAsync(deviceId, forget: false);
    public Task ForgetAsync(string deviceId) => LeaveAsync(deviceId, forget: true);

    private Task LeaveAsync(string id, bool forget)
    {
        Task farewell = Task.CompletedTask;
        lock (_pairingLock)
        {
            _peers.TryGetValue(id, out var conn);
            HoldLocked(id, conn);
            bool authenticated = conn?.IsAuthenticated == true;
            if (conn?.BeginDisconnect(forget ? "forgotten" : "manual-disconnect") == true)
            {
                InvalidatePairing(conn);
                if (authenticated)
                {
                    farewell = Task.Run(async () =>
                    {
                        await conn.CloseWithAsync(Packet.Create(forget ? PacketType.Unpair : PacketType.Disconnect))
                            .ConfigureAwait(false);
                        lock (_pairingLock) RefreshStateLocked(id);
                    });
                    TrackLocked(farewell);
                }
                else conn.Close("left-unauthenticated-session");
            }
            if (forget)
            {
                _store.RemovePaired(id);
                _known.TryRemove(id, out _);
                _endpointSeen.Remove(id);
            }
            RefreshStateLocked(id);
        }
        DevicesChanged?.Invoke(this, EventArgs.Empty);
        return farewell;
    }

    public Task<SendStatus> SendToResultAsync(string deviceId, Packet packet, CancellationToken ct = default)
    {
        return _peers.TryGetValue(deviceId, out var conn) &&
            (conn.IsAuthenticated || packet.Type is PacketType.Ping or PacketType.Pong)
            ? conn.SendResultAsync(packet, ct)
            : Task.FromResult(SendStatus.Rejected);
    }

    public async Task<bool> SendToAsync(string deviceId, Packet packet) =>
        await SendToResultAsync(deviceId, packet).ConfigureAwait(false) == SendStatus.Transmitted;

    public Task<SendStatus[]> BroadcastAsync(Packet packet) =>
        Task.WhenAll(_peers.Keys.Select(id => SendToResultAsync(id, packet)));

    public ValueTask DisposeAsync()
    {
        lock (_pairingLock)
        {
            if (_shutdown is not null) return new ValueTask(_shutdown);
            _running = false;
            _cts.Cancel();
            _listener?.Stop();
            foreach (var retry in _retries.Values) retry.Cancel.Cancel();
            if (_pairing is { } attempt) EndPairing(attempt);
            foreach (var (client, conn) in _sockets)
            {
                conn?.Close("shutdown");
                client.Dispose();
            }
            Task[] workers = [.. _workers];
            _shutdown = Task.Run(async () =>
            {
                await _discovery.DisposeAsync().ConfigureAwait(false);
                try { await Task.WhenAll(workers).ConfigureAwait(false); }
                finally { _cts.Dispose(); }
                _log.Information("Conduit node stopped");
            });
            return new ValueTask(_shutdown);
        }
    }
}
