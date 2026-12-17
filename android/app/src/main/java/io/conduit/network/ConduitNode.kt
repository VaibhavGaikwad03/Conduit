package io.conduit.network

import android.os.SystemClock
import io.conduit.logging.ConduitLog
import io.conduit.model.ConnectionState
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

class PairingPrompt(val deviceName: String, val code: String, val closed: Deferred<Unit>,
    val respond: (Boolean) -> Unit)

/**
 * The engine tying discovery, connections, pairing and the encrypted session together.
 * The service creates one, wires its callbacks, and calls sendTo / broadcast.
 * Mirrors the .NET ConduitNode.
 */
class ConduitNode internal constructor(
    private val store: AppStore,
    private val port: Int,
    private val useDiscovery: Boolean,
) {
    constructor(store: AppStore) : this(store, Ports.TCP, true)
    private val log = ConduitLog.tag("Node")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val crypto = store.loadIdentity()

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

    // The pairing lock also serializes peer ownership, dials, and reconnect policy.
    private val held = mutableSetOf<String>()
    private val connecting = mutableMapOf<String, Dial>()
    private val retries = mutableMapOf<String, Job>()
    private val endpointSeen = mutableMapOf<String, Long>()
    private val sockets = mutableMapOf<Socket, PeerConnection?>()
    private val pending = mutableSetOf<Socket>()
    private val discovery = DeviceDiscovery(self, ::observeEndpoint, scope)
    private var serverSocket: ServerSocket? = null
    private var running = false

    private class Dial(val socket: Socket, val manual: Boolean) {
        val ready = CompletableDeferred<Boolean>()
    }

    // Callbacks the UI/service subscribe to.
    var onDevicesChanged: (() -> Unit)? = null
    var onPeerConnected: ((DeviceInfo) -> Unit)? = null
    var onPeerDisconnected: ((DeviceInfo) -> Unit)? = null
    internal var onPacket: ((DeviceInfo, Packet, PeerConnection) -> Unit)? = null
    /** Present the user's confirmation prompt and respond with their decision. */
    // The UI shows a confirm/reject dialog, then calls the provided respond() with the decision.
    var onPairingRequest: ((PairingPrompt) -> Unit)? = null

    val knownDevices: List<DeviceInfo> get() = synchronized(pairingLock) { known.values.map { it.copy() } }

    fun start() = synchronized(pairingLock) {
        check(scope.isActive) { "This node has stopped" }
        if (running) return
        for (p in store.pairedDevices()) {
            known.putIfAbsent(p.deviceId, DeviceInfo(
                deviceId = p.deviceId, name = p.name, type = p.type,
                isPaired = true, state = ConnectionState.DISCONNECTED,
            ))
        }

        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            self.tcpPort = server.localPort
            if (useDiscovery) discovery.start()
        } catch (e: Exception) {
            runCatching { server.close() }
            throw e
        }
        serverSocket = server
        running = true
        scope.launch { acceptLoop(server) }
        log.i("Conduit node started (deviceId=${self.deviceId}, port=${self.tcpPort})")
    }

    private suspend fun acceptLoop(server: ServerSocket) {
        while (scope.isActive && !server.isClosed) {
            try {
                val client = server.accept()
                synchronized(pairingLock) {
                    if (ownSocketLocked(client)) startSessionLocked(client, null, null)
                    else runCatching { client.close() }
                }
            } catch (e: Exception) {
                if (server.isClosed || !scope.isActive) return
                log.w("TCP accept failed (errorType=${e.javaClass.simpleName})")
                delay(500)
            }
        }
    }

    private fun ownSocketLocked(socket: Socket): Boolean {
        if (!running || pending.size >= ConnectionPolicy.PENDING_LIMIT) return false
        sockets[socket] = null
        pending.add(socket)
        return true
    }

    private fun startSessionLocked(socket: Socket, id: String?, dial: Dial?): PeerConnection? {
        return try {
            val conn = PeerConnection(socket, crypto, self, store, id, dial?.manual == true)
            sockets[socket] = conn
            conn.reserveSession = ::reserveSession
            conn.onHandshaked = { activate(socket, conn, it) }
            conn.onPacket = { packet -> conn.peer?.let { onIncoming(conn, it, packet) } }
            conn.onDisconnected = { sessionEnded(conn) }
            val job = scope.launch { conn.run() }
            job.invokeOnCompletion { synchronized(pairingLock) { releaseSocketLocked(socket) } }
            if (id != null) refreshStateLocked(id)
            conn
        } catch (e: Exception) {
            log.d("Could not open TCP session (errorType=${e.javaClass.simpleName})")
            releaseSocketLocked(socket)
            null
        }
    }

    private fun releaseSocketLocked(socket: Socket) {
        pending.remove(socket)
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    internal fun observeEndpoint(device: DeviceInfo) {
        if (device.protocol != Ports.PROTOCOL_VERSION || device.ipAddress == null ||
            device.tcpPort !in 1..65535 || device.deviceId == self.deviceId) return

        synchronized(pairingLock) {
            if (!running) return
            val entry = known.getOrPut(device.deviceId) { DeviceInfo(device.deviceId, device.name, device.type) }
            val updated = entry.ipAddress != device.ipAddress || entry.tcpPort != device.tcpPort
            if (!peers.containsKey(device.deviceId)) entry.name = device.name
            entry.ipAddress = device.ipAddress
            entry.tcpPort = device.tcpPort
            entry.lastSeen = System.currentTimeMillis()
            entry.isPaired = store.isPaired(device.deviceId)
            endpointSeen[device.deviceId] = SystemClock.elapsedRealtime()
            scheduleRetryLocked(device.deviceId)
            if (updated) onDevicesChanged?.invoke()
        }
    }

    fun connect(device: DeviceInfo) { connectWhenReady(device) }

    private fun connectWhenReady(device: DeviceInfo): Deferred<Boolean> = synchronized(pairingLock) {
        if (!running) return CompletableDeferred(false)
        held.remove(device.deviceId)
        cancelRetryLocked(device.deviceId)
        if (peers[device.deviceId]?.isReady != true && connecting[device.deviceId]?.manual == false)
            cancelDialLocked(device.deviceId, null)
        val entry = known.getOrPut(device.deviceId) { device }
        startDialLocked(if (entry.ipAddress != null) entry else device, manual = true)
    }

    private fun startDialLocked(endpoint: DeviceInfo, manual: Boolean): Deferred<Boolean> {
        val id = endpoint.deviceId
        val ip = endpoint.ipAddress ?: return CompletableDeferred(false)
        if (!running) return CompletableDeferred(false)
        if (peers[id]?.isReady == true) return CompletableDeferred(true)
        connecting[id]?.let { return it.ready }
        val socket = Socket()
        if (!ownSocketLocked(socket)) {
            socket.close()
            return CompletableDeferred(false)
        }
        val dial = Dial(socket, manual)
        connecting[id] = dial
        val targetPort = endpoint.tcpPort
        refreshStateLocked(id)
        scope.launch { dial(id, ip, targetPort, dial) }
        return dial.ready
    }

    private suspend fun dial(id: String, address: String, port: Int, dial: Dial) {
        var conn: PeerConnection? = null
        try {
            dial.socket.connect(InetSocketAddress(address, port), 5000)
            conn = synchronized(pairingLock) {
                if (!running || connecting[id] !== dial) return
                startSessionLocked(dial.socket, id, dial)
            }
            if (conn == null) return
            conn.awaitHandshake()
            // In a crossed dial, the winning inbound handshake completes the same readiness signal.
            if (conn.duplicate) withTimeoutOrNull(10_000) { dial.ready.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (scope.isActive) log.d("Dial failed (deviceId=$id, errorType=${e.javaClass.simpleName})")
        } finally {
            synchronized(pairingLock) {
                if (conn == null) releaseSocketLocked(dial.socket)
                if (connecting[id] === dial) {
                    connecting.remove(id)
                    dial.ready.complete(peers[id]?.isReady == true)
                    refreshStateLocked(id)
                    scheduleRetryLocked(id)
                }
            }
        }
    }

    private fun reserveSession(conn: PeerConnection): Boolean = synchronized(pairingLock) {
        val peer = checkNotNull(conn.peer)
        if (!running || !conn.isEncrypted ||
            (peer.deviceId in held && !(conn.remoteManualConnect && conn.hasPinnedIdentity))) return false
        if (peers[peer.deviceId]?.isConnected == true) {
            conn.markDuplicate()
            log.d("Session rejected (deviceId=${peer.deviceId}, reason=duplicate)")
            return false
        }
        peers[peer.deviceId] = conn
        refreshStateLocked(peer.deviceId)
        true
    }

    private fun activate(socket: Socket, conn: PeerConnection, peer: DeviceInfo): Unit = synchronized(pairingLock) {
        if (!running || !conn.isEncrypted || peers[peer.deviceId] !== conn ||
            (peer.deviceId in held && !(conn.remoteManualConnect && conn.hasPinnedIdentity))) {
            conn.close("inactive-selection")
            return
        }
        conn.markReady()
        if (!conn.isReady) return

        held.remove(peer.deviceId)
        peer.isPaired = conn.isAuthenticated
        val entry = known.getOrPut(peer.deviceId) { peer }
        entry.name = peer.name
        if (entry.ipAddress == null) entry.ipAddress = peer.ipAddress
        entry.isPaired = peer.isPaired
        if (entry.ipAddress == peer.ipAddress) endpointSeen[peer.deviceId] = SystemClock.elapsedRealtime()
        connecting[peer.deviceId]?.ready?.complete(true)
        if (conn.isAuthenticated) {
            pending.remove(socket)
            cancelRetryLocked(peer.deviceId)
            pruneStaleDuplicates(peer)
        }
        refreshStateLocked(peer.deviceId)
        if (conn.isAuthenticated) onPeerConnected?.invoke(entry)
        onDevicesChanged?.invoke()
    }

    private fun sessionEnded(conn: PeerConnection): Unit = synchronized(pairingLock) {
        invalidatePairing(conn)
        val peer = conn.peer ?: return
        if (!peers.remove(peer.deviceId, conn)) return
        // A live authenticated socket confirms the last endpoint even if UDP is blocked.
        if (conn.wasAuthenticated && known[peer.deviceId]?.ipAddress == conn.remoteAddress)
            endpointSeen[peer.deviceId] = SystemClock.elapsedRealtime()
        refreshStateLocked(peer.deviceId)
        if (!running) return
        scheduleRetryLocked(peer.deviceId)
        if (conn.wasAuthenticated) onPeerDisconnected?.invoke(peer)
        onDevicesChanged?.invoke()
    }

    private fun refreshStateLocked(id: String) {
        val entry = known[id] ?: return
        val state = peers[id]?.let {
            when {
                it.state == ConnectionState.DISCONNECTED -> null
                it.state == ConnectionState.ENCRYPTED && !it.isReady -> ConnectionState.HANDSHAKING
                else -> it.state
            }
        }
            ?: connecting[id]?.takeUnless { it.ready.isCompleted }?.let {
                if (sockets[it.socket]?.state == ConnectionState.HANDSHAKING) ConnectionState.HANDSHAKING
                else ConnectionState.CONNECTING
            }
            ?: if (id in retries) ConnectionState.RECONNECTING
            else if (entry.state == ConnectionState.DISCOVERED) ConnectionState.DISCOVERED
            else ConnectionState.DISCONNECTED
        if (entry.state != state) {
            log.d("Device transition (deviceId=$id, from=${entry.state}, to=$state)")
            entry.state = state
            if (running) onDevicesChanged?.invoke()
        }
    }

    private fun canRetryLocked(id: String): Boolean {
        val seen = endpointSeen[id] ?: return false
        return ConnectionPolicy.isSelector(self.deviceId, id) &&
            ConnectionPolicy.canRetry(running, store.isPaired(id), id in held,
                peers[id]?.isConnected == true, SystemClock.elapsedRealtime() - seen)
    }

    private fun scheduleRetryLocked(id: String) {
        if (id in connecting || id in retries || !canRetryLocked(id)) return
        val job = scope.launch {
            var failures = 0
            while (true) {
                val backoff = ConnectionPolicy.retryDelayMs(failures, Random.nextDouble())
                log.d("Reconnect scheduled (deviceId=$id, delayMs=$backoff, attempt=${failures + 1})")
                delay(backoff)
                val ready = synchronized(pairingLock) {
                    val endpoint = known[id] ?: return@launch
                    if (!canRetryLocked(id)) return@launch
                    startDialLocked(endpoint, manual = false)
                }
                if (ready.await()) return@launch
                failures++
            }
        }
        retries[id] = job
        job.invokeOnCompletion {
            synchronized(pairingLock) {
                if (retries[id] === job) {
                    retries.remove(id)
                    refreshStateLocked(id)
                }
            }
        }
        refreshStateLocked(id)
    }

    private fun cancelRetryLocked(id: String) { retries.remove(id)?.cancel() }

    private fun onIncoming(conn: PeerConnection, peer: DeviceInfo, packet: Packet) {
        if (!isCurrentSession(conn, peer)) return
        when (packet.type) {
            PacketType.PAIR_REQUEST, PacketType.PAIR_COMMIT, PacketType.PAIR_NONCE,
            PacketType.PAIR_RESPONSE, PacketType.PAIR_FINALIZE, PacketType.PAIR_CANCEL -> handlePairingPacket(conn, peer, packet)
            PacketType.DISCONNECT, PacketType.UNPAIR -> synchronized(pairingLock) {
                if (!isCurrentSession(conn, peer)) return
                val unpair = packet.type == PacketType.UNPAIR
                if (unpair && !conn.isAuthenticated) return
                // An unpaired peer can end its own session without setting an offline hold.
                if (conn.isAuthenticated) holdLocked(peer.deviceId, conn)
                if (unpair) {
                    store.removePaired(peer.deviceId)
                    peer.isPaired = false
                    known[peer.deviceId]?.isPaired = false
                }
                invalidatePairing(conn)
                conn.close(if (unpair) "remote-unpair" else "remote-disconnect")
            }
            else -> if (conn.isAuthenticated && isCurrentSession(conn, peer)) onPacket?.invoke(peer, packet, conn)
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
                    sendPairing(conn, reply)
                }
                false
            } else if (current?.connection === conn) {
                applyPairingUpdate(current, peer, current.transaction.receive(packet, SystemClock.elapsedRealtime()))
            } else {
                log.d("Ignored pairing message without a current transaction")
                false
            }
        }
        if (paired) notifyPaired(conn, peer)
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
                if (attempt.transaction.hasExpired(SystemClock.elapsedRealtime()) || !savePeerPin(conn, peer)) {
                    endPairing(attempt)
                    conn.closeWith(checkNotNull(attempt.transaction.cancel().reply))
                    return false
                }
                endPairing(attempt)
                val reply = update.reply ?: return markPaired(conn, peer)
                val sent = sendPairing(conn, reply)
                conn.pairingAcknowledgment = scope.launch {
                    if (sent.await() == SendStatus.TRANSMITTED) synchronized(pairingLock) {
                        if (markPaired(conn, peer)) notifyPaired(conn, peer)
                    }
                }
            }
            PairingOutcome.PENDING -> {
                val sent = update.reply?.let { reply -> sendPairing(conn, reply) }
                update.code?.let { code ->
                    scope.launch {
                        if ((sent == null || sent.await() == SendStatus.TRANSMITTED) && !attempt.closed.isCompleted) {
                            showPairingPrompt(attempt, peer, code)
                        }
                    }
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
                if (paired) notifyPaired(attempt.connection, peer)
            }
        }
        val handler = onPairingRequest
        if (handler != null) handler(PairingPrompt(peer.name, code, attempt.closed, respond)) else respond(false)
    }

    private fun endPairing(attempt: PairingAttempt) {
        pairing = null
        attempt.closed.complete(Unit)
    }

    private fun sendPairing(conn: PeerConnection, packet: Packet): PacketSend {
        val sent = conn.enqueue(packet)
        if (sent.admission == SendStatus.ACCEPTED) scope.launch {
            if (sent.await() != SendStatus.TRANSMITTED) conn.close("pairing-write-failed")
        } else conn.close("pairing-write-rejected")
        return sent
    }

    private fun invalidatePairing(conn: PeerConnection) {
        synchronized(pairingLock) {
            pairing?.takeIf { it.connection === conn }?.let(::endPairing)
        }
    }

    private fun isCurrentSession(conn: PeerConnection, peer: DeviceInfo) =
        conn.isReady && peers[peer.deviceId] === conn

    private fun savePeerPin(conn: PeerConnection, peer: DeviceInfo): Boolean {
        if (!isCurrentSession(conn, peer)) return false
        val key = conn.peerPublicKey ?: return false
        if (!store.tryAddPaired(PairedDevice(peer.deviceId, peer.name, peer.type, key))) {
            log.w("Rejected pairing because the stored identity key differs")
            return false
        }
        return true
    }

    private fun markPaired(conn: PeerConnection, peer: DeviceInfo): Boolean {
        if (!isCurrentSession(conn, peer)) return false
        conn.markAuthenticated()
        if (!conn.isAuthenticated) return false
        peer.isPaired = true
        known[peer.deviceId]?.isPaired = true
        sockets.entries.firstOrNull { it.value === conn }?.let { pending.remove(it.key) }
        cancelRetryLocked(peer.deviceId)
        refreshStateLocked(peer.deviceId)
        return true
    }

    private fun notifyPaired(conn: PeerConnection, peer: DeviceInfo): Unit = synchronized(pairingLock) {
        if (!running || !isCurrentSession(conn, peer) || !conn.isAuthenticated) return
        pruneStaleDuplicates(peer)
        onPeerConnected?.invoke(peer)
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
            endpointSeen.remove(d.deviceId)
            log.i("Pruned stale duplicate ${d.name} (${d.deviceId}), superseded by ${live.name}")
        }
        onDevicesChanged?.invoke()
    }

    /** Begin numeric comparison with a discovered device. */
    suspend fun startPairing(device: DeviceInfo) {
        if (!peers.containsKey(device.deviceId)) connectWhenReady(device).await()
        val conn = peers[device.deviceId] ?: throw IllegalStateException("Not connected to device")
        val sent = synchronized(pairingLock) {
            val request = Packet.create(PacketType.PAIR_REQUEST)
            request.body.put("requestId", request.id)
            check(isCurrentSession(conn, device) && beginPairing(conn, request.id, initiator = true) != null) {
                "Pairing is unavailable right now. If an attempt is active, finish it before retrying."
            }
            sendPairing(conn, request)
        }
        check(sent.await() == SendStatus.TRANSMITTED) { "Pairing request could not be transmitted" }
    }


    // ---- Sending --------------------------------------------------------------

    fun isConnected(deviceId: String) = peers[deviceId]?.isAuthenticated == true

    internal fun authenticatedSessionFor(deviceId: String): PeerConnection? =
        peers[deviceId]?.takeIf { it.isAuthenticated }

    /** The address of the live authenticated peer for opening feature side channels. */
    fun ipFor(deviceId: String): String? = peers[deviceId]?.takeIf { it.isAuthenticated }?.remoteAddress

    /** The file-stream key for a live, authenticated session. */
    fun sessionKeyFor(deviceId: String): ByteArray? = peers[deviceId]?.fileStreamKey

    internal fun createVideoRequest(deviceId: String, kind: VideoKind): VideoRequest? =
        peers[deviceId]?.video?.create(kind)

    internal fun sendVideo(request: VideoRequest, packet: Packet): PacketSend {
        val conn = peers[request.session.deviceId] ?: return PacketSend.ended(SendStatus.REJECTED)
        if (conn.video !== request.session) return PacketSend.ended(SendStatus.CANCELLED)
        packet.body.put("streamId", request.streamId)
        return conn.enqueue(packet)
    }

    private fun holdLocked(id: String, keep: PeerConnection?) {
        held.add(id)
        cancelRetryLocked(id)
        cancelDialLocked(id, keep)
    }

    private fun cancelDialLocked(id: String, keep: PeerConnection?) {
        connecting.remove(id)?.let { dial ->
            dial.ready.complete(false)
            if (keep == null || sockets[dial.socket] !== keep) {
                sockets[dial.socket]?.close("dial-cancelled")
                runCatching { dial.socket.close() }
            }
        }
    }

    fun disconnect(deviceId: String) = leave(deviceId, forget = false)
    fun forget(deviceId: String) = leave(deviceId, forget = true)

    private fun leave(id: String, forget: Boolean) {
        synchronized(pairingLock) {
            val conn = peers[id]
            holdLocked(id, conn)
            if (conn != null) {
                invalidatePairing(conn)
                if (conn.isAuthenticated) {
                    conn.closeWith(Packet.create(if (forget) PacketType.UNPAIR else PacketType.DISCONNECT),
                        if (forget) "forgotten" else "manual-disconnect")
                } else if (conn.isConnected) {
                    conn.close("left-unauthenticated-session")
                }
            }
            if (forget) {
                store.removePaired(id)
                known.remove(id)
                endpointSeen.remove(id)
            }
            refreshStateLocked(id)
            onDevicesChanged?.invoke()
        }
    }

    fun sendTo(deviceId: String, packet: Packet): PacketSend {
        val conn = peers[deviceId] ?: return PacketSend.ended(SendStatus.REJECTED)
        if (packet.type != PacketType.PING && packet.type != PacketType.PONG && !conn.isAuthenticated) {
            return PacketSend.ended(SendStatus.REJECTED)
        }
        val snapshot = when (packet.type) {
            PacketType.BATTERY, PacketType.DEVICE_STATUS, PacketType.MEDIA_STATE -> true
            else -> false
        }
        val sent = conn.enqueue(packet, waitForSpace = !snapshot)
        // If even the bounded reliable intake can't accept a release, end this input session.
        if (sent.admission == SendStatus.REJECTED && packet.type == PacketType.PC_INPUT && packet.getString("action") == "up") {
            conn.close("input-release-overload")
        }
        return sent
    }

    fun broadcast(packet: Packet): List<PacketSend> = peers.keys.map { sendTo(it, packet) }

    fun stop(): Job = synchronized(pairingLock) {
        val job = scope.coroutineContext.job
        if (!job.isActive) return job
        running = false
        runCatching { serverSocket?.close() }
        discovery.stop()
        pairing?.let(::endPairing)
        for ((socket, conn) in sockets) {
            conn?.close("shutdown")
            runCatching { socket.close() }
        }
        sockets.clear()
        pending.clear()
        peers.clear()
        connecting.values.forEach { it.ready.complete(false) }
        connecting.clear()
        scope.cancel()
        log.i("Conduit node stopped")
        job
    }
}
