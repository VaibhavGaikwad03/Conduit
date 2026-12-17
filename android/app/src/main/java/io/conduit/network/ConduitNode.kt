package io.conduit.network

import android.os.SystemClock
import io.conduit.logging.ConduitLog
import io.conduit.model.DeviceInfo
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.model.Ports
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.storage.AppStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

class PairingPrompt(val deviceName: String, val code: String, val closed: Deferred<Unit>,
    val respond: (Boolean) -> Unit)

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
    private val pairingStarts = ArrayDeque<Long>()
    private var pairing: PairingAttempt? = null

    private class PairingAttempt(val connection: PeerConnection, val transaction: PairingTransaction) {
        val closed = CompletableDeferred<Unit>()
    }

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
    internal var onPacket: ((DeviceInfo, Packet, VideoSession?) -> Unit)? = null
    /** Present the user's confirmation prompt and respond with their decision. */
    // The UI shows a confirm/reject dialog, then calls the provided respond() with the decision.
    var onPairingRequest: ((PairingPrompt) -> Unit)? = null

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
            invalidatePairing(conn)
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
            PacketType.PAIR_REQUEST, PacketType.PAIR_COMMIT, PacketType.PAIR_NONCE,
            PacketType.PAIR_RESPONSE, PacketType.PAIR_FINALIZE, PacketType.PAIR_CANCEL -> handlePairingPacket(conn, peer, packet)
            PacketType.DISCONNECT -> {
                invalidatePairing(conn)
                log.i("${peer.name} disconnected")
                suppressReconnect.add(peer.deviceId)
                if (!peers.remove(peer.deviceId, conn)) return
                conn.revokeVideo()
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
                    conn.revokeVideo()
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
                onPacket?.invoke(peer, packet, conn.video)
            }
        }
    }

    // ---- Pairing --------------------------------------------------------------

    private fun handlePairingPacket(conn: PeerConnection, peer: DeviceInfo, packet: Packet) {
        val paired = synchronized(pairingLock) {
            if (!isCurrentSession(conn, peer)) return
            val current = pairing
            if (packet.type == PacketType.PAIR_REQUEST) {
                if (!PairingTransaction.isRequestId(packet.id) || packet.body.opt("requestId") != packet.id) return
                if (current?.connection === conn && current.transaction.id == packet.id) return

                val attempt = beginPairing(conn, packet.id, initiator = false)
                val reply = attempt?.transaction?.commit() ?: Packet.create(PacketType.PAIR_CANCEL) {
                    put("requestId", packet.id)
                }
                if (attempt == null && current?.connection !== conn && !conn.isAuthenticated) {
                    conn.closeWith(reply)
                } else {
                    conn.send(reply)
                }
                false
            } else if (current?.connection === conn) {
                applyPairingUpdate(current, peer, current.transaction.receive(packet, SystemClock.elapsedRealtime()))
            } else {
                log.d("Ignored pairing message without a current transaction")
                false
            }
        }
        if (paired) notifyPaired(peer)
    }

    // All pairing transitions and trust writes are serialized under pairingLock.
    private fun beginPairing(conn: PeerConnection, id: String, initiator: Boolean): PairingAttempt? {
        val now = SystemClock.elapsedRealtime()
        while (pairingStarts.firstOrNull()?.let { now - it >= PairingTransaction.LIFETIME_MS } == true) {
            pairingStarts.removeFirst()
        }

        if (pairing != null || conn.pairingStarted || conn.isAuthenticated || pairingStarts.size >= 3 ||
            pairingStarts.lastOrNull()?.let { now - it < 3_000 } == true) {
            log.d("Pairing attempt rejected by session or rate limit")
            return null
        }

        conn.pairingStarted = true
        pairingStarts.addLast(now)
        val attempt = PairingAttempt(conn, PairingTransaction(id, initiator, conn.pairingKey, now))
        pairing = attempt
        scope.launch {
            withTimeoutOrNull(PairingTransaction.LIFETIME_MS) { attempt.closed.await() }
            synchronized(pairingLock) {
                if (pairing === attempt) {
                    applyPairingUpdate(attempt, checkNotNull(conn.peer), attempt.transaction.cancel())
                }
            }
        }
        return attempt
    }

    private fun applyPairingUpdate(attempt: PairingAttempt, peer: DeviceInfo, update: PairingUpdate): Boolean {
        val conn = attempt.connection
        when (update.outcome) {
            PairingOutcome.IGNORED -> log.d("Ignored out-of-sequence or mismatched pairing message")
            PairingOutcome.CANCELLED -> {
                endPairing(attempt)
                if (update.reply != null) conn.closeWith(update.reply) else conn.close()
            }
            PairingOutcome.CONFIRMED -> {
                if (attempt.transaction.hasExpired(SystemClock.elapsedRealtime()) || !trustPeer(conn, peer)) {
                    endPairing(attempt)
                    conn.closeWith(checkNotNull(attempt.transaction.cancel().reply))
                    return false
                }
                update.reply?.let(conn::send)
                endPairing(attempt)
                return true
            }
            PairingOutcome.PENDING -> {
                update.reply?.let(conn::send)
                update.code?.let { code ->
                    scope.launch { if (!attempt.closed.isCompleted) showPairingPrompt(attempt, peer, code) }
                }
            }
        }
        return false
    }

    private fun showPairingPrompt(attempt: PairingAttempt, peer: DeviceInfo, code: String) {
        val respond: (Boolean) -> Unit = { accepted ->
            scope.launch {
                val paired = synchronized(pairingLock) {
                    if (pairing !== attempt || !isCurrentSession(attempt.connection, peer)) return@launch
                    applyPairingUpdate(attempt, peer, attempt.transaction.respond(accepted, SystemClock.elapsedRealtime()))
                }
                if (paired) notifyPaired(peer)
            }
        }
        val handler = onPairingRequest
        if (handler != null) handler(PairingPrompt(peer.name, code, attempt.closed, respond)) else respond(false)
    }

    private fun endPairing(attempt: PairingAttempt) {
        pairing = null
        attempt.closed.complete(Unit)
    }

    private fun invalidatePairing(conn: PeerConnection) {
        synchronized(pairingLock) {
            pairing?.takeIf { it.connection === conn }?.let(::endPairing)
        }
    }

    private fun isCurrentSession(conn: PeerConnection, peer: DeviceInfo) =
        conn.isEncrypted && peers[peer.deviceId] === conn

    private fun trustPeer(conn: PeerConnection, peer: DeviceInfo): Boolean {
        if (!isCurrentSession(conn, peer)) return false
        val key = conn.peerPublicKey ?: return false
        if (!store.tryAddPaired(PairedDevice(peer.deviceId, peer.name, peer.type, key))) {
            log.w("Rejected pairing because the stored identity key differs")
            return false
        }
        peer.isPaired = true
        return true
    }

    private fun notifyPaired(peer: DeviceInfo) {
        pruneStaleDuplicates(peer)
        onDevicesChanged?.invoke()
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

    /** Begin numeric comparison with a discovered device. */
    suspend fun startPairing(device: DeviceInfo) {
        if (!peers.containsKey(device.deviceId)) connectWhenReady(device).await()
        val conn = peers[device.deviceId] ?: throw IllegalStateException("Not connected to device")
        synchronized(pairingLock) {
            val request = Packet.create(PacketType.PAIR_REQUEST)
            request.body.put("requestId", request.id)
            check(isCurrentSession(conn, device) && beginPairing(conn, request.id, initiator = true) != null) {
                "Pairing is unavailable right now. If an attempt is active, finish it before retrying."
            }
            conn.send(request)
        }
    }


    // ---- Sending --------------------------------------------------------------

    fun isConnected(deviceId: String) = peers.containsKey(deviceId)

    /** The address of the live authenticated peer for opening feature side channels. */
    fun ipFor(deviceId: String): String? = peers[deviceId]?.takeIf { it.isAuthenticated }?.remoteAddress

    /** The file-stream key for a live, authenticated session. */
    fun sessionKeyFor(deviceId: String): ByteArray? = peers[deviceId]?.fileStreamKey

    internal fun createVideoRequest(deviceId: String, kind: VideoKind): VideoRequest? =
        peers[deviceId]?.video?.create(kind)

    internal fun sendVideo(request: VideoRequest, packet: Packet): Boolean {
        val conn = peers[request.session.deviceId] ?: return false
        if (conn.video !== request.session) return false
        packet.body.put("streamId", request.streamId)
        conn.send(packet)
        return true
    }

    /**
     * Drop the live session with a device and stop auto-reconnecting to it until the user
     * explicitly connects again (or the app restarts).
     */
    fun disconnect(deviceId: String) {
        suppressReconnect.add(deviceId)
        // Drop the peer from the connected set immediately so the UI flips to "offline"
        // right away, then send the farewell + close the socket in the background.
        val conn = synchronized(pairingLock) {
            peers.remove(deviceId)?.also(::invalidatePairing)
        }
        if (conn != null) {
            conn.revokeVideo()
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
            val session = peers.remove(deviceId)?.also(::invalidatePairing)
            val wasAuthenticated = session?.isAuthenticated == true
            session?.revokeVideo()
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
        synchronized(pairingLock) {
            pairing?.let(::endPairing)
            peers.values.forEach { it.close() }
        }
        discovery.stop()
        runCatching { serverSocket?.close() }
        log.i("Conduit node stopped")
    }
}
