package io.conduit.network

import io.conduit.logging.ConduitLog
import io.conduit.model.DeviceInfo
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.model.Ports
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.storage.AppStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The engine tying discovery, connections, pairing and the encrypted session together.
 * The service creates one, wires its callbacks, and calls sendTo / broadcast.
 * Mirrors the .NET ConduitNode.
 */
class ConduitNode(private val store: AppStore) {
    private val log = ConduitLog.tag("Node")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val crypto: CryptoService = CryptoService.loadOrCreate(store.privateKey, store.publicKey).also {
        store.privateKey = it.privateKeyBase64
        store.publicKey = it.publicKeyBase64
    }

    val self = DeviceInfo(
        deviceId = store.deviceId,
        name = store.deviceName,
        type = DeviceType.ANDROID,
        tcpPort = Ports.TCP,
    )

    private val peers = ConcurrentHashMap<String, PeerConnection>()
    private val known = ConcurrentHashMap<String, DeviceInfo>()
    private val pairingLock = Any()
    private val random = SecureRandom()

    // Devices the user manually disconnected: don't auto-reconnect until they reconnect.
    private val suppressReconnect = ConcurrentHashMap.newKeySet<String>()

    // Devices with an outbound dial already in flight — stops a second beacon from
    // opening a duplicate connection before the first has finished its handshake.
    private val connecting = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val discovery = DeviceDiscovery(self, ::onBeacon)
    private var serverSocket: ServerSocket? = null

    // Callbacks the UI/service subscribe to.
    var onDevicesChanged: (() -> Unit)? = null
    var onPeerConnected: ((DeviceInfo) -> Unit)? = null
    var onPeerDisconnected: ((DeviceInfo) -> Unit)? = null
    var onPacket: ((DeviceInfo, Packet) -> Unit)? = null
    /** Present the user's confirmation prompt and respond with their decision. */
    // The UI shows a confirm/reject dialog, then calls the provided respond() with the decision.
    var onPairingRequest: ((peer: DeviceInfo, code: String, respond: (Boolean) -> Unit) -> Unit)? = null

    val knownDevices: List<DeviceInfo> get() = known.values.toList()

    fun start() {
        // Surface remembered peers up front (as offline) so the user can see and manage them
        // before any beacon arrives — including stale ones left by a peer reinstall.
        for (p in store.pairedDevices()) {
            known.putIfAbsent(
                p.deviceId,
                DeviceInfo(deviceId = p.deviceId, name = p.name, type = p.type, isPaired = true),
            )
        }

        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(Ports.TCP))
        }
        serverSocket = server
        scope.launch { acceptLoop(server) }
        discovery.start()
        scope.launch { heartbeatLoop() }
        log.i("Conduit node '${self.name}' started on TCP ${Ports.TCP}")
    }

    // ---- Incoming connections -------------------------------------------------

    private fun acceptLoop(server: ServerSocket) {
        while (scope.isActive) {
            try {
                val client = server.accept()
                log.d("Incoming TCP from ${client.inetAddress?.hostAddress}")
                handleConnection(client)
            } catch (e: Exception) {
                if (scope.isActive) log.w(e, "Accept loop error")
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        val conn = PeerConnection(socket, crypto, self, store)
        wire(conn)
        conn.start()
    }

    // ---- Outgoing connections -------------------------------------------------

    private fun onBeacon(device: DeviceInfo) {
        val isNew = !known.containsKey(device.deviceId)
        known.compute(device.deviceId) { _, existing ->
            (existing ?: device).apply {
                name = device.name
                ipAddress = device.ipAddress
                tcpPort = device.tcpPort
                lastSeen = System.currentTimeMillis()
                isPaired = store.isPaired(device.deviceId)
            }
        }
        if (isNew) {
            log.i("Discovered ${device.name}")
            onDevicesChanged?.invoke()
        }
        // Only one side dials (the smaller deviceId); the other only accepts. Both sides
        // auto-dialing races to open two sockets at once and can "glare" — each keeps a
        // different one and closes the other — which churns the session and breaks
        // transfers. Explicit/pairing connects bypass this.
        if (store.isPaired(device.deviceId) && !peers.containsKey(device.deviceId) && device.ipAddress != null &&
            !suppressReconnect.contains(device.deviceId) &&
            self.deviceId < device.deviceId
        ) {
            connect(device)
        }
    }

    fun connect(device: DeviceInfo) {
        connectWhenReady(device)
    }

    private fun connectWhenReady(device: DeviceInfo): CompletableDeferred<Unit> {
        // An explicit connect clears any manual-disconnect suppression.
        suppressReconnect.remove(device.deviceId)
        if (peers.containsKey(device.deviceId) || device.ipAddress == null) return CompletableDeferred(Unit)
        val ready = CompletableDeferred<Unit>()
        connecting.putIfAbsent(device.deviceId, ready)?.let { return it }
        val dial = scope.launch {
            val socket = Socket()
            try {
                log.i("Connecting to ${device.name} @ ${device.ipAddress}:${device.tcpPort}")
                socket.connect(InetSocketAddress(device.ipAddress, device.tcpPort), 5000)
                val conn = PeerConnection(socket, crypto, self, store, device.deviceId)
                wire(conn)
                conn.start()
                conn.awaitHandshake()
            } catch (e: Exception) {
                socket.close()
                log.w(e, "Failed to connect to ${device.name}")
            }
        }
        dial.invokeOnCompletion {
            connecting.remove(device.deviceId, ready)
            ready.complete(Unit)
        }
        return ready
    }

    private fun wire(conn: PeerConnection) {
        conn.onHandshaked = { peer ->
            // A completed session means someone reconnected on purpose — allow auto-reconnect again.
            suppressReconnect.remove(peer.deviceId)
            peer.isPaired = conn.isAuthenticated

            // Keep exactly one live session per peer. A burst of duplicate connections
            // (both sides dialing, or several beacons before the first handshake lands)
            // would otherwise let a single file's packets race across sockets and truncate
            // session-based transfers. Adopt the first connection to arrive and drop any
            // later duplicate — never the established one, which may be mid-transfer.
            val existing = peers.putIfAbsent(peer.deviceId, conn)
            if (existing != null && existing !== conn) {
                log.i("Duplicate session with ${peer.name}; dropping the redundant connection")
                conn.close()
            } else {
                known[peer.deviceId] = peer
                pruneStaleDuplicates(peer)
                log.i("Peer connected: ${peer.name} (paired=${peer.isPaired})")
                onPeerConnected?.invoke(peer)
                onDevicesChanged?.invoke()
            }
        }
        conn.onPacket = { packet -> conn.peer?.let { onIncoming(conn, it, packet) } }
        conn.onDisconnected = {
            conn.peer?.let { p ->
                // Only the currently-registered connection owns the peer entry. A superseded
                // duplicate closing must not evict the live session or fire "disconnected".
                if (peers.remove(p.deviceId, conn)) {
                    onPeerDisconnected?.invoke(p)
                    onDevicesChanged?.invoke()
                }
            }
        }
    }

    private fun onIncoming(conn: PeerConnection, peer: DeviceInfo, packet: Packet) {
        if (!isCurrentSession(conn, peer)) return
        when (packet.type) {
            PacketType.PAIR_REQUEST -> handlePairRequest(conn, peer, packet)
            PacketType.PAIR_RESPONSE -> handlePairResponse(conn, peer, packet)
            PacketType.DISCONNECT -> {
                log.i("${peer.name} disconnected")
                suppressReconnect.add(peer.deviceId)
                if (!peers.remove(peer.deviceId, conn)) return
                onPeerDisconnected?.invoke(peer)
                onDevicesChanged?.invoke()
                conn.close()
            }
            PacketType.UNPAIR -> {
                synchronized(pairingLock) {
                    if (!conn.isAuthenticated || !isCurrentSession(conn, peer)) {
                        log.w("Rejected unpair from an unauthenticated session")
                        return
                    }
                    if (!peers.remove(peer.deviceId, conn)) return
                    suppressReconnect.add(peer.deviceId)
                    store.removePaired(peer.deviceId)
                    peer.isPaired = false
                }
                log.i("${peer.name} asked to unpair")
                onPeerDisconnected?.invoke(peer)
                onDevicesChanged?.invoke()
                conn.close()
            }
            else -> {
                if (!conn.isAuthenticated) {
                    log.w("Dropped ${packet.type} from an unauthenticated session")
                    return
                }
                onPacket?.invoke(peer, packet)
            }
        }
    }

    // ---- Pairing --------------------------------------------------------------

    private fun handlePairRequest(conn: PeerConnection, peer: DeviceInfo, packet: Packet) {
        val code = packet.body.opt("code") as? String
        if (code?.length != 6 || code.any { it !in '0'..'9' }) {
            log.w("Rejected pairing request with an invalid code")
            return
        }
        log.i("Pair request from ${peer.name}")

        // Ask the user (via the UI) to confirm the code before accepting. respond() runs when
        // they answer; only then do we trust the peer and reply. No UI wired → reject (the code
        // must be confirmed by a human — never silently auto-accept).
        val answered = AtomicBoolean()
        val respond: (Boolean) -> Unit = { approved ->
            scope.launch {
                if (!answered.compareAndSet(false, true) || !isCurrentSession(conn, peer)) return@launch
                val accepted = approved && trustPeer(conn, peer)
                val response = Packet.create(PacketType.PAIR_RESPONSE) {
                    put("accepted", accepted)
                    put("requestId", packet.id)
                }
                if (accepted) {
                    conn.send(response)
                    onDevicesChanged?.invoke()
                } else {
                    // Reject: send the refusal, then drop the session so it doesn't linger as "connected".
                    conn.closeWith(response)
                }
                log.i("Pair request from ${peer.name} ${if (accepted) "accepted" else "rejected"}")
            }
        }
        val handler = onPairingRequest
        if (handler != null) handler(peer, code, respond) else respond(false)
    }

    private fun handlePairResponse(conn: PeerConnection, peer: DeviceInfo, packet: Packet) {
        if (!conn.consumePairResponse(packet.body.opt("requestId") as? String)) {
            log.w("Ignored unsolicited pairing response")
            return
        }
        val accepted = packet.getBool("accepted")
        log.i("Pair response from ${peer.name}: accepted=$accepted")
        if (accepted && trustPeer(conn, peer)) onDevicesChanged?.invoke()
    }

    private fun isCurrentSession(conn: PeerConnection, peer: DeviceInfo) =
        conn.isEncrypted && peers[peer.deviceId] === conn

    private fun trustPeer(conn: PeerConnection, peer: DeviceInfo): Boolean {
        synchronized(pairingLock) {
            if (!isCurrentSession(conn, peer)) return false
            val key = conn.peerPublicKey ?: return false
            if (!store.tryAddPaired(PairedDevice(peer.deviceId, peer.name, peer.type, key))) {
                log.w("Rejected pairing because the stored identity key differs")
                return false
            }
            peer.isPaired = true
        }
        pruneStaleDuplicates(peer)
        return true
    }

    /**
     * Trim stale discovery entries while retaining every stored pairing.
     */
    private fun pruneStaleDuplicates(live: DeviceInfo) {
        if (!live.isPaired) return
        val stale = known.values.filter {
            it.deviceId != live.deviceId &&
                !peers.containsKey(it.deviceId) &&
                !store.isPaired(it.deviceId) &&
                it.type == live.type &&
                it.name.equals(live.name, ignoreCase = true)
        }
        if (stale.isEmpty()) return
        for (d in stale) {
            known.remove(d.deviceId)
            suppressReconnect.remove(d.deviceId)
            log.i("Pruned stale duplicate ${d.name} (${d.deviceId}), superseded by ${live.name}")
        }
        onDevicesChanged?.invoke()
    }

    /** Begin pairing with a discovered device; returns the 6-digit code to show the user. */
    suspend fun startPairing(device: DeviceInfo): String {
        if (!peers.containsKey(device.deviceId)) connectWhenReady(device).await()
        val conn = peers[device.deviceId] ?: throw IllegalStateException("Not connected to device")
        val code = random.nextInt(1_000_000).toString().padStart(6, '0')
        val request = Packet.create(PacketType.PAIR_REQUEST) { put("code", code) }
        conn.expectPairResponse(request.id)
        conn.send(request)
        log.i("Started pairing with ${device.name}")
        return code
    }

    // ---- Sending --------------------------------------------------------------

    fun isConnected(deviceId: String) = peers.containsKey(deviceId)

    /** The address of the live authenticated peer for opening feature side channels. */
    fun ipFor(deviceId: String): String? = peers[deviceId]?.takeIf { it.isAuthenticated }?.remoteAddress

    /** The file-stream key for a live, authenticated session. */
    fun sessionKeyFor(deviceId: String): ByteArray? = peers[deviceId]?.fileStreamKey

    /**
     * Drop the live session with a device and stop auto-reconnecting to it until the user
     * explicitly connects again (or the app restarts).
     */
    fun disconnect(deviceId: String) {
        suppressReconnect.add(deviceId)
        // Drop the peer from the connected set immediately so the UI flips to "offline"
        // right away, then send the farewell + close the socket in the background.
        val conn = peers.remove(deviceId)
        if (conn != null) {
            log.i("Disconnecting from $deviceId (manual)")
            known[deviceId]?.let { onPeerDisconnected?.invoke(it) }
            onDevicesChanged?.invoke()
            // Tell the peer so it also stops auto-reconnecting, then close.
            conn.closeWith(Packet.create(PacketType.DISCONNECT))
        }
    }

    /**
     * Forget a device completely: drop any live session, delete the stored pairing, and remove
     * it from the device list. Clears out stale entries (e.g. a peer reinstalled under a new
     * identity, leaving the old one orphaned).
     */
    fun forget(deviceId: String) {
        val (conn, authenticated) = synchronized(pairingLock) {
            val session = peers.remove(deviceId)
            val wasAuthenticated = session?.isAuthenticated == true
            store.removePaired(deviceId)
            session to wasAuthenticated
        }
        val dev = known[deviceId]
        known.remove(deviceId)
        suppressReconnect.remove(deviceId)
        // Send the unpair as the final flushed packet so the peer reliably forgets us too and
        // doesn't keep the pairing and immediately try to reconnect/re-pair (mismatched limbo).
        if (conn != null) {
            dev?.let { onPeerDisconnected?.invoke(it) }
            if (authenticated) conn.closeWith(Packet.create(PacketType.UNPAIR)) else conn.close()
        }
        log.i("Forgot device $deviceId")
        onDevicesChanged?.invoke()
    }

    fun sendTo(deviceId: String, packet: Packet): Boolean {
        val conn = peers[deviceId]
        if (conn != null) {
            if (packet.type != PacketType.PING && packet.type != PacketType.PONG && !conn.isAuthenticated) return false
            conn.send(packet)
            return true
        }
        log.d("No active connection to $deviceId; dropping ${packet.type}")
        return false
    }

    fun broadcast(packet: Packet) = peers.keys.forEach { sendTo(it, packet) }

    private suspend fun heartbeatLoop() {
        while (scope.isActive) {
            delay(15_000)
            peers.keys.forEach { sendTo(it, Packet.create(PacketType.PING)) }
        }
    }

    fun stop() {
        scope.cancel()
        peers.values.forEach { it.close() }
        discovery.stop()
        runCatching { serverSocket?.close() }
        log.i("Conduit node stopped")
    }
}
