using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Serilog;

namespace Conduit.Core.Networking;

public sealed class PacketEventArgs(DeviceInfo peer, Packet packet) : EventArgs
{
    public DeviceInfo Peer { get; } = peer;
    public Packet Packet { get; } = packet;
}

public sealed class PairingRequestEventArgs(DeviceInfo peer, string code, Action<bool> respond) : EventArgs
{
    public DeviceInfo Peer { get; } = peer;
    public string Code { get; } = code;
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
                HandlePairRequest(conn, peer, packet);
                return;
            case PacketType.PairResponse:
                HandlePairResponse(conn, peer, packet);
                return;
            case PacketType.Disconnect:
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
                PacketReceived?.Invoke(this, new PacketEventArgs(peer, packet));
                return;
        }
    }

    // ---- Pairing --------------------------------------------------------------

    private void HandlePairRequest(PeerConnection conn, DeviceInfo peer, Packet packet)
    {
        string? code = packet.GetString("code");
        if (code is null || code.Length != 6 || !code.All(char.IsAsciiDigit))
        {
            _log.Warning("Rejected pairing request with an invalid code");
            return;
        }
        _log.Information("Pair request from {Peer}", peer);

        // The decision comes back through respond(), so the UI can confirm the code with a
        // non-blocking prompt instead of a modal that stalls this connection's read loop.
        int answered = 0;
        void Respond(bool accepted)
        {
            if (Interlocked.Exchange(ref answered, 1) != 0) return; // honour only the first answer
            if (!IsCurrentSession(conn, peer)) return;

            accepted = accepted && TrustPeer(conn, peer);

            var response = Packet.Create(PacketType.PairResponse, b =>
            {
                b["accepted"] = accepted;
                b["requestId"] = packet.Id;
            });
            if (accepted)
            {
                _ = conn.SendAsync(response);
                DevicesChanged?.Invoke(this, EventArgs.Empty);
            }
            else
            {
                // Reject: send the refusal, then drop the session so it doesn't linger as "connected".
                _ = Task.Run(async () =>
                {
                    try { await conn.SendAsync(response).ConfigureAwait(false); } catch { /* best effort */ }
                    await conn.DisposeAsync().ConfigureAwait(false);
                });
            }
            _log.Information("Pair request from {Peer} {Result}", peer, accepted ? "accepted" : "rejected");
        }

        // Auto-accept a peer we already trust (if enabled); otherwise ask the UI. With no UI
        // wired we reject — the 6-digit code must be confirmed by a human, never silently.
        if (_store.Config.AutoAcceptFromPaired && conn.IsAuthenticated)
            Respond(true);
        else if (PairingRequested is { } handler)
            handler(this, new PairingRequestEventArgs(peer, code, Respond));
        else
            Respond(false);
    }

    private void HandlePairResponse(PeerConnection conn, DeviceInfo peer, Packet packet)
    {
        if (!conn.ConsumePairResponse(packet.GetString("requestId")))
        {
            _log.Warning("Ignored unsolicited pairing response");
            return;
        }
        bool accepted = packet.GetBool("accepted");
        _log.Information("Pair response from {Peer}: accepted={Accepted}", peer, accepted);
        if (accepted && TrustPeer(conn, peer))
            DevicesChanged?.Invoke(this, EventArgs.Empty);
    }

    private bool IsCurrentSession(PeerConnection conn, DeviceInfo peer) =>
        conn.IsEncrypted && _peers.TryGetValue(peer.DeviceId, out var current) && current == conn;

    private bool TrustPeer(PeerConnection conn, DeviceInfo peer)
    {
        lock (_pairingLock)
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
        }
        PruneStaleDuplicates(peer);
        return true;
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

    /// <summary>Begin pairing with a discovered device. Returns the 6-digit code to show the user.</summary>
    public async Task<string> StartPairingAsync(DeviceInfo device)
    {
        if (!_peers.TryGetValue(device.DeviceId, out var conn))
        {
            await ConnectAsync(device).ConfigureAwait(false);
            _peers.TryGetValue(device.DeviceId, out conn);
        }
        if (conn is null) throw new InvalidOperationException("Not connected to device");

        string code = RandomNumberGenerator.GetInt32(1_000_000).ToString("D6");
        var request = Packet.Create(PacketType.PairRequest, b => b["code"] = code);
        conn.ExpectPairResponse(request.Id);
        await conn.SendAsync(request).ConfigureAwait(false);
        _log.Information("Started pairing with {Device}", device);
        return code;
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

    /// <summary>
    /// Drop the live session with a device and stop auto-reconnecting to it until the user
    /// explicitly connects again (or the app restarts).
    /// </summary>
    public async Task DisconnectAsync(string deviceId)
    {
        _suppressReconnect[deviceId] = 1;
        if (_peers.TryGetValue(deviceId, out var conn))
        {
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
            await conn.DisposeAsync().ConfigureAwait(false);
        _discovery.Dispose();
        _listener?.Stop();
        _cts?.Dispose();
        _log.Information("Conduit node stopped");
    }
}
