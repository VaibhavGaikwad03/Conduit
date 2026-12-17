using System.Net;
using System.Net.Sockets;
using Conduit.Core.Models;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;
using Conduit.Core.Storage;
using Xunit;

namespace Conduit.Core.Tests;

public sealed class ConnectionLifecycleTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "ConduitLifecycle-" + Guid.NewGuid());

    [Fact]
    public void CorrelationRejectsMismatchedMissingAndLateReplies()
    {
        var probe = new HeartbeatProbe("ping-2", 20_000, legacy: false);
        Assert.Null(probe.RoundTripMs("ping-1", 20_001));
        Assert.Null(probe.RoundTripMs(null, 20_001));
        Assert.Equal(30, probe.RoundTripMs("ping-2", 20_030));
        Assert.Null(probe.RoundTripMs("ping-2", 30_000));
        Assert.Equal(30, new HeartbeatProbe("ping-2", 20_000, legacy: true).RoundTripMs(null, 20_030));
    }

    [Fact]
    public void RetryPolicyRequiresAnEligiblePeerAndCapsJitteredBackoff()
    {
        Assert.True(ConnectionPolicy.CanRetry(true, true, false, false, 0));
        Assert.False(ConnectionPolicy.CanRetry(false, true, false, false, 0));
        Assert.False(ConnectionPolicy.CanRetry(true, false, false, false, 0));
        Assert.False(ConnectionPolicy.CanRetry(true, true, true, false, 0));
        Assert.False(ConnectionPolicy.CanRetry(true, true, false, true, 0));
        Assert.False(ConnectionPolicy.CanRetry(true, true, false, false, ConnectionPolicy.EndpointLifetimeMs));
        Assert.Equal(800, ConnectionPolicy.RetryDelayMs(0, 0));
        Assert.Equal(2_000, ConnectionPolicy.RetryDelayMs(1, 0.5));
        Assert.Equal(30_000, ConnectionPolicy.RetryDelayMs(40, 1));
        Assert.True(ConnectionPolicy.IsSelector("a", "b"));
        Assert.False(ConnectionPolicy.IsSelector("b", "a"));
    }

    [Fact]
    public async Task EncryptedSessionStaysOfflineUntilNumericPairingAuthenticatesIt()
    {
        if (!OperatingSystem.IsWindows()) return;
        var (first, second) = Stores();
        await using var a = Node(first);
        await using var b = Node(second);
        await a.StartAsync();
        await b.StartAsync();
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(8));
        var encrypted = Signal();
        b.DevicesChanged += (_, _) =>
        {
            if (b.KnownDevices.Any(d => d.DeviceId == a.Self.DeviceId && d.State == ConnectionState.Encrypted))
                encrypted.TrySetResult();
        };
        await a.ConnectAsync(Address(b)).WaitAsync(deadline.Token);
        await encrypted.Task.WaitAsync(deadline.Token);
        Assert.Equal(ConnectionState.Encrypted, Peer(a, b).State);
        Assert.False(a.IsConnected(b.Self.DeviceId));
        Assert.False(await a.SendToAsync(b.Self.DeviceId, Packet.Create(PacketType.Clipboard)));

        var aPrompt = new TaskCompletionSource<PairingRequestEventArgs>(TaskCreationOptions.RunContinuationsAsynchronously);
        var bPrompt = new TaskCompletionSource<PairingRequestEventArgs>(TaskCreationOptions.RunContinuationsAsynchronously);
        var aOnline = Signal();
        var bOnline = Signal();
        a.PairingRequested += (_, prompt) => aPrompt.TrySetResult(prompt);
        b.PairingRequested += (_, prompt) => bPrompt.TrySetResult(prompt);
        a.PeerConnected += (_, _) => aOnline.TrySetResult();
        b.PeerConnected += (_, _) => bOnline.TrySetResult();
        await a.StartPairingAsync(Address(b));
        var left = await aPrompt.Task.WaitAsync(deadline.Token);
        var right = await bPrompt.Task.WaitAsync(deadline.Token);
        Assert.Equal(left.Code, right.Code);
        left.Respond(true);
        right.Respond(true);
        await Task.WhenAll(aOnline.Task, bOnline.Task).WaitAsync(deadline.Token);
        Assert.Equal(ConnectionState.Authenticated, Peer(a, b).State);
        Assert.Equal(ConnectionState.Authenticated, Peer(b, a).State);
        Assert.True(left.Closed.IsCancellationRequested && right.Closed.IsCancellationRequested);
    }

    [Fact]
    public async Task CrossedDialsKeepOnePinnedSessionAndManualDisconnectAndForgetStopRetries()
    {
        if (!OperatingSystem.IsWindows()) return;
        var (first, second) = PinnedStores();
        await using var a = Node(first);
        await using var b = Node(second);
        await a.StartAsync();
        await b.StartAsync();
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(12));
        var release = Signal();
        await using var toA = new Relay(a.Self.TcpPort, release.Task);
        await using var toB = new Relay(b.Self.TcpPort, release.Task);
        var aEvent = Signal();
        var bEvent = Signal();
        int aSessions = 0, bSessions = 0;
        a.PeerConnected += (_, _) => { Interlocked.Increment(ref aSessions); aEvent.TrySetResult(); };
        b.PeerConnected += (_, _) => { Interlocked.Increment(ref bSessions); bEvent.TrySetResult(); };

        Task aDial = a.ConnectAsync(Address(b, toB.Port));
        Task bDial = b.ConnectAsync(Address(a, toA.Port));
        await Task.WhenAll(toA.Accepted, toB.Accepted).WaitAsync(deadline.Token);
        release.TrySetResult();
        await Task.WhenAll(aDial, bDial, aEvent.Task, bEvent.Task).WaitAsync(deadline.Token);

        Assert.Equal(1, aSessions);
        Assert.Equal(1, bSessions);
        Assert.True(a.IsConnected(b.Self.DeviceId));
        Assert.True(b.IsConnected(a.Self.DeviceId));
        Assert.Equal(ConnectionState.Authenticated, Peer(a, b).State);
        byte[]? key = a.SessionKeyFor(b.Self.DeviceId);
        Assert.NotNull(key);
        Assert.Equal(key, b.SessionKeyFor(a.Self.DeviceId));
        // The rejected socket actually closed. Its callback cannot evict the selected socket.
        await Task.WhenAny(toA.Ended, toB.Ended).WaitAsync(deadline.Token);
        Assert.Equal(key, a.SessionKeyFor(b.Self.DeviceId));
        Assert.Equal(key, b.SessionKeyFor(a.Self.DeviceId));

        var bOffline = Signal();
        b.PeerDisconnected += (_, _) => bOffline.TrySetResult();
        await a.DisconnectAsync(b.Self.DeviceId);
        await bOffline.Task.WaitAsync(deadline.Token);
        a.ObserveEndpoint(Address(b));
        b.ObserveEndpoint(Address(a));
        Assert.Equal(ConnectionState.Disconnected, Peer(a, b).State);
        Assert.False(a.IsConnected(b.Self.DeviceId));
        Assert.False(b.IsConnected(a.Self.DeviceId));

        var bReconnected = Signal();
        b.PeerConnected += (_, _) => bReconnected.TrySetResult();
        await a.ConnectAsync(Address(b)).WaitAsync(deadline.Token);
        await bReconnected.Task.WaitAsync(deadline.Token);
        Assert.True(a.IsConnected(b.Self.DeviceId));
        Assert.True(b.IsConnected(a.Self.DeviceId));
        Assert.NotEqual(key, a.SessionKeyFor(b.Self.DeviceId));

        var bForgot = Signal();
        b.PeerDisconnected += (_, _) => bForgot.TrySetResult();
        await a.ForgetAsync(b.Self.DeviceId);
        await bForgot.Task.WaitAsync(deadline.Token);
        Assert.False(first.IsPaired(b.Self.DeviceId));
        Assert.False(second.IsPaired(a.Self.DeviceId));
        a.ObserveEndpoint(Address(b));
        Assert.Equal(ConnectionState.Discovered, Peer(a, b).State);
        Assert.False(a.IsConnected(b.Self.DeviceId));
    }

    [Fact]
    public async Task BlackholedControlSocketExpiresRevokesVideoAndReconnectsToFreshEndpoint()
    {
        if (!OperatingSystem.IsWindows()) return;
        var (first, second) = PinnedStores();
        var clock = new OffsetClock();
        await using var a = new ConduitNode(first, 0, clock, false);
        await using var b = Node(second);
        await a.StartAsync();
        await b.StartAsync();
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(40));
        await using var relay = new Relay(b.Self.TcpPort, Task.CompletedTask);
        var bOnline = Signal();
        b.PeerConnected += (_, _) => bOnline.TrySetResult();
        await a.ConnectAsync(Address(b, relay.Port)).WaitAsync(deadline.Token);
        await bOnline.Task.WaitAsync(deadline.Token);
        var video = Assert.IsType<VideoRequest>(a.CreateVideoRequest(b.Self.DeviceId, VideoKind.Webcam));
        var offline = Signal();
        var recovered = Signal();
        a.PeerDisconnected += (_, _) => offline.TrySetResult();
        a.PeerConnected += (_, _) => recovered.TrySetResult();
        clock.AdvancePastEndpointLifetime();
        relay.Blackhole();

        await offline.Task.WaitAsync(deadline.Token);
        Assert.True(video.Session.Closed.IsCancellationRequested);
        Assert.False(a.IsConnected(b.Self.DeviceId));
        Assert.Equal(ConnectionState.Reconnecting, Peer(a, b).State);
        a.ObserveEndpoint(Address(b, address: "127.0.0.2"));
        await recovered.Task.WaitAsync(deadline.Token);
        Assert.Equal("127.0.0.2", a.IpFor(b.Self.DeviceId));
        Assert.Equal(ConnectionState.Authenticated, Peer(a, b).State);
        Assert.False(await a.SendVideoAsync(video, Packet.Create(PacketType.WebcamStop)));
    }

    [Fact]
    public async Task HalfOpenSocketsAreLimitedAndShutdownDrainsThemBeforeRebinding()
    {
        if (!OperatingSystem.IsWindows()) return;
        var (first, _) = PinnedStores();
        int port = 0;
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        for (int cycle = 0; cycle < 3; cycle++)
        {
            await using var node = Node(first, port);
            await node.StartAsync();
            port = node.Self.TcpPort;
            var held = new List<TcpClient>();
            try
            {
                for (int i = 0; i < ConnectionPolicy.PendingLimit; i++)
                {
                    var socket = new TcpClient();
                    held.Add(socket);
                    await socket.ConnectAsync(IPAddress.Loopback, port, deadline.Token);
                    Assert.NotNull(await FrameCodec.ReadFrameAsync(socket.GetStream(), deadline.Token));
                }
                using var excess = new TcpClient();
                await excess.ConnectAsync(IPAddress.Loopback, port, deadline.Token);
                await AssertClosed(excess, deadline.Token);
                await Task.WhenAll(node.DisposeAsync().AsTask(), node.DisposeAsync().AsTask()).WaitAsync(deadline.Token);
                foreach (var socket in held) await AssertClosed(socket, deadline.Token);
            }
            finally { foreach (var socket in held) socket.Dispose(); }
        }
    }

    private static async Task AssertClosed(TcpClient socket, CancellationToken ct)
    {
        try { Assert.Equal(0, await socket.GetStream().ReadAsync(new byte[1], ct)); }
        catch (IOException ex) when (ex.InnerException is SocketException) { }
    }

    private (AppStore, AppStore) PinnedStores()
    {
        var (x, y) = Stores();
        Pin(x, y);
        Pin(y, x);
        return (x, y);
    }

    private (AppStore, AppStore) Stores()
    {
        var x = new AppStore(Path.Combine(_root, "first", "config.json")).Load();
        var y = new AppStore(Path.Combine(_root, "second", "config.json")).Load();
        return ConnectionPolicy.IsSelector(x.Config.DeviceId, y.Config.DeviceId) ? (x, y) : (y, x);
    }

    private static void Pin(AppStore local, AppStore remote) =>
        Assert.True(local.TryAddPaired(new PairedDevice
        {
            DeviceId = remote.Config.DeviceId, Name = remote.Config.DeviceName,
            Type = DeviceType.Windows, PublicKey = remote.Identity.PublicKeyBase64
        }));

    private static ConduitNode Node(AppStore store, int port = 0) => new(store, port, TimeProvider.System, false);
    private static DeviceInfo Address(ConduitNode node, int? port = null, string address = "127.0.0.1") =>
        new() { DeviceId = node.Self.DeviceId, Name = node.Self.Name, Type = DeviceType.Windows,
            IpAddress = address, TcpPort = port ?? node.Self.TcpPort };
    private static DeviceInfo Peer(ConduitNode node, ConduitNode remote) =>
        Assert.Single(node.KnownDevices, d => d.DeviceId == remote.Self.DeviceId);
    private static TaskCompletionSource Signal() => new(TaskCreationOptions.RunContinuationsAsynchronously);

    // Keep the network deadline on production timers while aging the last endpoint without a wait.
    private sealed class OffsetClock : TimeProvider
    {
        private long _offset;
        public override long GetTimestamp() => base.GetTimestamp() + Interlocked.Read(ref _offset);
        internal void AdvancePastEndpointLifetime() =>
            Interlocked.Exchange(ref _offset, TimestampFrequency * (ConnectionPolicy.EndpointLifetimeMs / 1000 + 1));
    }

    public void Dispose()
    {
        if (Directory.Exists(_root)) Directory.Delete(_root, recursive: true);
    }

    private sealed class Relay : IAsyncDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _stop = new();
        private readonly TaskCompletionSource _accepted = Signal();
        private volatile bool _blackhole;
        internal int Port => ((IPEndPoint)_listener.LocalEndpoint).Port;
        internal Task Accepted => _accepted.Task;
        internal Task Ended { get; }

        internal Relay(int destination, Task release)
        {
            _listener.Start();
            Ended = Run(destination, release);
        }

        internal void Blackhole() => _blackhole = true;

        private async Task Run(int destination, Task release)
        {
            var ct = _stop.Token;
            try
            {
                using var incoming = await _listener.AcceptTcpClientAsync(ct);
                using var outgoing = new TcpClient();
                await outgoing.ConnectAsync(IPAddress.Loopback, destination, ct);
                _accepted.TrySetResult();
                await release.WaitAsync(ct);
                var pumpIn = Pump(incoming.GetStream(), outgoing.GetStream(), ct);
                var pumpOut = Pump(outgoing.GetStream(), incoming.GetStream(), ct);
                await Task.WhenAny(pumpIn, pumpOut);
                incoming.Close();
                outgoing.Close();
                await Task.WhenAll(pumpIn, pumpOut);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
            catch (IOException) { }
            catch (ObjectDisposedException) { }
        }

        private async Task Pump(Stream from, Stream to, CancellationToken ct)
        {
            var buffer = new byte[4096];
            int size;
            while ((size = await from.ReadAsync(buffer, ct)) != 0)
                if (!_blackhole) await to.WriteAsync(buffer.AsMemory(0, size), ct);
        }

        public async ValueTask DisposeAsync()
        {
            _stop.Cancel();
            await Ended;
            _listener.Stop();
            _stop.Dispose();
        }
    }
}
