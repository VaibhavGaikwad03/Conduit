package io.conduit.network

import android.os.SystemClock
import android.util.Base64
import io.conduit.logging.ConduitLog
import io.conduit.model.ConnectionState
import io.conduit.model.DeviceInfo
import io.conduit.model.DeviceType
import io.conduit.model.Ports
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.storage.AppStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * A single encrypted TCP session with one peer: identity handshake → AES session → packet pump.
 * Mirrors the .NET PeerConnection.
 */
class PeerConnection(
    private val socket: Socket,
    private val crypto: CryptoService,
    private val self: DeviceInfo,
    private val store: AppStore,
    private val expectedPeerId: String? = null,
    private val manualConnect: Boolean = false,
) {
    private val log = ConduitLog.tag("Connection")
    private val stateLock = Any()
    @Volatile var state = ConnectionState.HANDSHAKING
        private set
    @Volatile private var workers: CoroutineScope? = null
    @Volatile private var ready = false
    @Volatile private var closeReason: String? = null
    @Volatile private var heartbeat: PendingHeartbeat? = null
    private val closedSignal = CompletableDeferred<Unit>()
    internal val closed: kotlinx.coroutines.Deferred<Unit> get() = closedSignal
    @Volatile var roundTripMs: Long? = null
        private set

    private class PendingHeartbeat {
        @Volatile var probe: HeartbeatProbe? = null
        val reply = CompletableDeferred<Long>()
    }
    private val outgoing = OutgoingPackets()
    val sendQueueMetrics: SendQueueMetrics get() = outgoing.metrics()
    private data class Incoming(val packet: Packet, val bytes: Int)
    private val incomingBytes = AtomicInteger()
    private val incoming = Channel<Incoming>(32, onUndeliveredElement = { incomingBytes.addAndGet(-it.bytes) })
    internal val featureWork = Semaphore(8)
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    @Volatile private var sendCipher: SessionCipher? = null
    private var receiveCipher: SessionCipher? = null
    private var streamKey: ByteArray? = null
    @Volatile private var videoSession: VideoSession? = null
    internal val video: VideoSession? get() = videoSession?.takeIf { isAuthenticated && !it.closed }
    internal fun revokeVideo() { videoSession?.close() }
    internal lateinit var pairingKey: ByteArray
        private set
    internal var pairingStarted = false // guarded by the node's pairing lock
    private val handshakeFinished = CompletableDeferred<Unit>()
    @Volatile var peer: DeviceInfo? = null
        private set
    @Volatile internal var peerPublicKey: String? = null
        private set
    internal val remoteAddress = socket.inetAddress?.hostAddress

    val isConnected get() = state != ConnectionState.DISCONNECTING && state != ConnectionState.DISCONNECTED
    val isEncrypted get() = isConnected && sendCipher != null
    internal val isReady get() = ready && isEncrypted
    internal val hasPinnedIdentity get() = peer?.let { store.getPaired(it.deviceId)?.publicKey == peerPublicKey } == true
    val isAuthenticated get() = state == ConnectionState.AUTHENTICATED && isReady && hasPinnedIdentity
    @Volatile internal var pairingAcknowledgment: Job? = null
    internal var remoteManualConnect = false
        private set
    internal var duplicate = false
        private set
    internal var wasAuthenticated = false
        private set
    private var supportsSelection = false
    internal var reserveSession: ((PeerConnection) -> Boolean)? = null

    internal val fileStreamKey get() = if (isAuthenticated) streamKey?.copyOf() else null
    internal var supportsVerifiedFiles = false
        private set

    internal fun deriveVerifiedFileKey(label: String, context: ByteArray): ByteArray {
        val root = streamKey?.takeIf { isAuthenticated && supportsVerifiedFiles }
            ?: throw IOException("Verified file session unavailable")
        return CryptoService.deriveSessionKey(root, label, context)
    }

    var onPacket: ((Packet) -> Unit)? = null
    var onHandshaked: ((DeviceInfo) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    internal suspend fun run() = coroutineScope {
        workers = this
        // Closing the socket bounds the whole handshake, even if a peer dribbles bytes or never reads.
        val handshakeDeadline = launch(Dispatchers.Default) {
            delay(10_000)
            close("handshake-timeout")
        }
        var writer: Job? = null
        var monitor: Job? = null
        var dispatcher: Job? = null
        try {
            try {
                handshake()
                if (!selectSession()) return@coroutineScope
            } catch (e: HandshakeException) {
                log.w("Rejected session: ${e.message}")
                close("invalid-handshake")
                return@coroutineScope
            } catch (e: Exception) {
                if (isConnected) log.w("Handshake failed (errorType=${e.javaClass.simpleName})")
                close("handshake-failed")
                return@coroutineScope
            } finally {
                handshakeDeadline.cancel()
            }
            if (onHandshaked != null) onHandshaked?.invoke(checkNotNull(peer)) else markReady()
            handshakeFinished.complete(Unit)
            if (!isReady) return@coroutineScope

            writer = launch { writeLoop() }
            dispatcher = launch { dispatchLoop() }
            monitor = launch(Dispatchers.Default) { heartbeatLoop() }
            readLoop()
            incoming.close()
            dispatcher.join()
            close("remote-eof")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isConnected) log.w("Session read failed (deviceId=${peer?.deviceId}, errorType=${e.javaClass.simpleName})")
            close("read-failed")
        } finally {
            close("session-ended")
            workers = null
            handshakeFinished.complete(Unit)
            monitor?.cancel()
            withContext(NonCancellable) {
                writer?.join()
                dispatcher?.join()
                monitor?.join()
            }
            onDisconnected?.invoke()
        }
    }

    internal suspend fun awaitHandshake() = handshakeFinished.await()

    private fun handshake() {
        val identity = Packet.create(PacketType.IDENTITY) {
            put("deviceId", self.deviceId)
            put("name", self.name)
            put("deviceType", "android")
            put("protocol", Ports.PROTOCOL_VERSION)
            if (reserveSession != null) put("sessionLifecycle", 1)
            put("verifiedFiles", 1)
            if (manualConnect) put("manualConnect", true)
            put("publicKey", crypto.publicKeyBase64)
            put("challenge", Base64.encodeToString(ByteArray(32).also(random::nextBytes), Base64.NO_WRAP))
        }
        val localIdentity = identity.toJson().toByteArray()
        FrameCodec.writeFrame(output, localIdentity)
        val frame = FrameCodec.readFrame(input, PacketScheduling.HANDSHAKE_FRAME_LIMIT, 1)
            ?: throw IllegalStateException("Peer closed during handshake")
        val packet = Packet.fromJson(frame.toString(Charsets.UTF_8))
        if (packet.type != PacketType.IDENTITY) throw HandshakeException("Expected an identity packet")
        if (packet.body.opt("protocol") != Ports.PROTOCOL_VERSION) {
            throw HandshakeException("Unsupported handshake protocol version")
        }
        val peerId = packet.body.opt("deviceId") as? String
        if (peerId.isNullOrBlank() || peerId == self.deviceId || (expectedPeerId != null && peerId != expectedPeerId)) {
            throw HandshakeException("Missing or unexpected peer device ID")
        }
        val peerKey = packet.body.opt("publicKey") as? String
            ?: throw HandshakeException("Identity missing publicKey")
        checkPairedKey(peerId, peerKey)
        val challenge = packet.body.opt("challenge") as? String
        if (challenge?.length != 44 || Base64.decode(challenge, Base64.NO_WRAP).size != 32) {
            throw HandshakeException("Missing or invalid handshake challenge")
        }

        val sharedKey = try {
            crypto.deriveSharedKey(peerKey)
        } catch (e: GeneralSecurityException) {
            throw HandshakeException("Invalid peer public key")
        } catch (e: IllegalArgumentException) {
            throw HandshakeException("Invalid peer public key")
        }

        // Both sides hash the original wire bytes in client, server order.
        val isClient = expectedPeerId != null
        val hash = MessageDigest.getInstance("SHA-256")
        val localHash = hash.digest(localIdentity)
        val remoteHash = hash.digest(frame)
        val transcriptHash = hash.digest(if (isClient) localHash + remoteHash else remoteHash + localHash)
        val (send, receive) = try {
            val client = SessionCipher(CryptoService.deriveSessionKey(sharedKey, "Conduit/3 client-to-server", transcriptHash))
            val server = SessionCipher(CryptoService.deriveSessionKey(sharedKey, "Conduit/3 server-to-client", transcriptHash))
            streamKey = CryptoService.deriveSessionKey(sharedKey, "Conduit/3 file-stream", transcriptHash)
            pairingKey = CryptoService.deriveSessionKey(sharedKey, "Conduit/3 pairing", transcriptHash)
            videoSession = VideoSession(CryptoService.deriveSessionKey(sharedKey,
                "Conduit/4 video", transcriptHash), peerId)
            if (isClient) client to server else server to client
        } finally {
            sharedKey.fill(0)
        }

        FrameCodec.writeFrame(output, send.encrypt(keyConfirmation))
        val proofSize = keyConfirmation.size + SessionCipher.OVERHEAD
        val proof = FrameCodec.readFrame(input, proofSize, proofSize)
        try {
            if (proof?.size != keyConfirmation.size + SessionCipher.OVERHEAD ||
                !receive.decrypt(proof).contentEquals(keyConfirmation)) {
                throw HandshakeException("Missing or invalid peer key confirmation")
            }
        } catch (e: GeneralSecurityException) {
            throw HandshakeException("Invalid peer key confirmation")
        }
        checkPairedKey(peerId, peerKey)

        peer = DeviceInfo(
            deviceId = peerId,
            name = packet.getString("name") ?: "Unknown",
            type = if (packet.getString("deviceType") == "windows") DeviceType.WINDOWS else DeviceType.ANDROID,
            ipAddress = remoteAddress,
            protocol = Ports.PROTOCOL_VERSION,
            state = ConnectionState.ENCRYPTED,
        )
        peerPublicKey = peerKey
        receiveCipher = receive
        sendCipher = send
        supportsSelection = packet.getLong("sessionLifecycle") == 1L
        val fileCapability = packet.body.opt("verifiedFiles")
        supportsVerifiedFiles = fileCapability == 1 || fileCapability == 1L
        remoteManualConnect = supportsSelection && packet.getBool("manualConnect")
        synchronized(stateLock) { if (isConnected) transition(ConnectionState.ENCRYPTED) }
    }

    private fun selectSession(): Boolean {
        if (!isEncrypted) return false
        val reserve = reserveSession ?: return true
        if (!supportsSelection) return reserve(this)
        if (ConnectionPolicy.isSelector(self.deviceId, checkNotNull(peer).deviceId)) {
            val selected = reserve(this)
            writeFrame(Packet.create(ConnectionPolicy.SELECTION_PACKET) {
                put("selected", selected)
                put("duplicate", duplicate)
            })
            if (!selected) {
                close(if (duplicate) "duplicate" else "selection-declined")
                return false
            }
            return readSelection()?.getBool("ack") == true
        }
        val decision = readSelection() ?: return false
        if (decision.getBool("selected")) {
            if (!reserve(this)) return false
            writeFrame(Packet.create(ConnectionPolicy.SELECTION_PACKET) { put("ack", true) })
            return true
        }
        duplicate = decision.getBool("duplicate")
        close(if (duplicate) "duplicate" else "selection-declined")
        return false
    }

    private fun readSelection(): Packet? {
        val frame = FrameCodec.readFrame(input, PacketScheduling.HANDSHAKE_FRAME_LIMIT, SessionCipher.OVERHEAD + 1)
            ?: return null
        val decision = Packet.fromJson(checkNotNull(receiveCipher).decrypt(frame).toString(Charsets.UTF_8))
        if (decision.type != ConnectionPolicy.SELECTION_PACKET) throw HandshakeException("Expected encrypted session selection")
        return decision
    }

    internal fun markDuplicate() { duplicate = true }

    internal fun markReady() = synchronized(stateLock) {
        if (!isEncrypted) return
        ready = true
        if (hasPinnedIdentity) markAuthenticated()
    }

    internal fun markAuthenticated() = synchronized(stateLock) {
        if (!isReady || !hasPinnedIdentity) return
        wasAuthenticated = true
        transition(ConnectionState.AUTHENTICATED)
    }

    private fun checkPairedKey(peerId: String, peerKey: String) {
        if (store.getPaired(peerId)?.let { it.publicKey != peerKey } == true) {
            throw HandshakeException("Public key does not match the stored pairing")
        }
    }

    private fun readLoop() {
        while (true) {
            val authenticated = state == ConnectionState.AUTHENTICATED
            val limit = if (authenticated) FrameCodec.MAX_FRAME_SIZE else PacketScheduling.MAX_OUTGOING_FRAME
            val frame = FrameCodec.readFrame(input, limit, SessionCipher.OVERHEAD + 1) ?: break
            val packet = try {
                Packet.fromJson(String(receiveCipher!!.decrypt(frame)))
            } catch (_: Exception) {
                close("invalid-packet")
                return
            }
            if (packet.type == PacketType.PING) {
                val reply = enqueue(Packet.create(PacketType.PONG) { put("replyTo", packet.id) }, waitForSpace = false)
                if (reply.admission != SendStatus.ACCEPTED) {
                    close("heartbeat-reply-overload")
                    return
                }
                continue
            }
            if (packet.type == PacketType.PONG) {
                val pending = heartbeat
                val replyTo = if (packet.body.has("replyTo")) packet.body.opt("replyTo") as? String ?: continue else null
                pending?.probe?.roundTripMs(replyTo, SystemClock.elapsedRealtime())
                    ?.let { pending.reply.complete(it) }
                continue
            }
            val dispatchLimit = if (authenticated) FrameCodec.MAX_FRAME_SIZE else 2 * PacketScheduling.MAX_OUTGOING_FRAME
            if (incomingBytes.addAndGet(frame.size) <= dispatchLimit &&
                incoming.trySend(Incoming(packet, frame.size)).isSuccess) continue
            incomingBytes.addAndGet(-frame.size)
            close("packet-dispatch-overload")
            return
        }
    }

    private suspend fun dispatchLoop() {
        try {
            for ((packet, bytes) in incoming) {
                try {
                    if (isReady) onPacket?.invoke(packet)
                    pairingAcknowledgment?.join()
                }
                finally { incomingBytes.addAndGet(-bytes) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w("Packet dispatch failed (deviceId=${peer?.deviceId}, errorType=${e.javaClass.simpleName})")
            close("packet-dispatch-failed")
        }
    }

    private suspend fun heartbeatLoop() {
        val connectedAt = SystemClock.elapsedRealtime()
        while (isReady) {
            delay(ConnectionPolicy.HEARTBEAT_INTERVAL_MS)
            if (!isAuthenticated && SystemClock.elapsedRealtime() - connectedAt >= ConnectionPolicy.UNAUTHENTICATED_LIFETIME_MS) {
                close("unauthenticated-session-expired")
                return
            }
            val ping = Packet.create(PacketType.PING)
            val pending = PendingHeartbeat()
            heartbeat = pending
            try {
                val sent = enqueue(ping, waitForSpace = false) {
                    pending.probe = HeartbeatProbe(ping.id, SystemClock.elapsedRealtime(), !supportsSelection)
                }
                val ms = withTimeoutOrNull(ConnectionPolicy.HEARTBEAT_TIMEOUT_MS) {
                    if (sent.await() != SendStatus.TRANSMITTED) {
                        close("heartbeat-write-failed")
                        return@withTimeoutOrNull null
                    }
                    pending.reply.await()
                }
                if (ms == null) {
                    if (isConnected) {
                        log.w("Heartbeat timed out (deviceId=${peer?.deviceId})")
                        close("heartbeat-timeout")
                    }
                    return
                }
                roundTripMs = ms
                log.d("Heartbeat acknowledged (deviceId=${peer?.deviceId}, roundTripMs=$ms)")
            } finally {
                heartbeat = null
            }
        }
    }

    fun enqueue(packet: Packet, waitForSpace: Boolean = true): PacketSend = enqueue(packet, waitForSpace, null)

    private fun enqueue(packet: Packet, waitForSpace: Boolean, starting: (() -> Unit)?): PacketSend =
        if (isReady) outgoing.submit(packet, waitForSpace, starting = starting)
        else PacketSend.ended(if (isConnected) SendStatus.REJECTED else SendStatus.CANCELLED)

    suspend fun send(packet: Packet): SendStatus = if (isReady) outgoing.send(packet)
        else if (isConnected) SendStatus.REJECTED else SendStatus.CANCELLED

    internal suspend fun sendAuthenticated(packet: Packet) {
        if (!isAuthenticated) throw IOException("Authenticated session ended")
        val result = send(packet)
        if (result != SendStatus.TRANSMITTED) throw IOException("Packet send $result")
    }

    private fun writeFrame(packet: Packet) {
        val cipher = checkNotNull(sendCipher)
        FrameCodec.writeFrame(output, cipher.encrypt(packet.toJson().toByteArray()))
    }

    private suspend fun writeLoop() {
        while (true) {
            val entry = outgoing.take() ?: return
            try {
                entry.starting?.invoke()
                FrameCodec.writeFrame(output, checkNotNull(sendCipher).encrypt(entry.data))
                outgoing.complete(entry, SendStatus.TRANSMITTED)
            } catch (e: Exception) {
                outgoing.complete(entry, if (state == ConnectionState.DISCONNECTED) SendStatus.CANCELLED else SendStatus.FAILED)
                if (isConnected) log.w("Session write failed (deviceId=${peer?.deviceId}, errorType=${e.javaClass.simpleName})")
                close("write-failed")
                return
            }
        }
    }

    /** One bounded best-effort farewell. Socket close interrupts a blocked writer. */
    fun closeWith(packet: Packet, reason: String = "pairing-ended") {
        if (!beginDisconnect(reason)) return
        val scope = workers ?: return close(reason)
        val sent = outgoing.submit(packet, waitForSpace = false, farewell = true)
        scope.launch(Dispatchers.Default) {
            try {
                val result = withTimeoutOrNull(1_000) { sent.await() }
                if (result != SendStatus.TRANSMITTED) log.d("Farewell send ended (result=$result)")
            } finally {
                close(reason)
            }
        }
    }

    private fun beginDisconnect(reason: String): Boolean {
        synchronized(stateLock) {
            if (!isConnected) return false
            closeReason = reason
            transition(ConnectionState.DISCONNECTING)
        }
        revokeVideo()
        return true
    }

    fun close(reason: String = "disposed") {
        synchronized(stateLock) {
            if (state == ConnectionState.DISCONNECTED) return
            if (state != ConnectionState.DISCONNECTING) {
                closeReason = reason
                transition(ConnectionState.DISCONNECTING)
            }
            runCatching { socket.close() }
            transition(ConnectionState.DISCONNECTED)
        }
        outgoing.close()
        incoming.cancel()
        closedSignal.complete(Unit)
        revokeVideo()
    }

    private fun transition(next: ConnectionState) {
        if (state == next) return
        log.i("Session transition (deviceId=${peer?.deviceId ?: expectedPeerId}, from=$state, to=$next, reason=$closeReason)")
        state = next
    }

    private class HandshakeException(message: String) : Exception(message)

    private companion object {
        val random = SecureRandom()
        val keyConfirmation = "Conduit/3 key confirmation".toByteArray(Charsets.US_ASCII)
    }
}
