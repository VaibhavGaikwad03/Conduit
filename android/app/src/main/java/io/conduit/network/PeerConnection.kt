package io.conduit.network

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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Socket
import java.net.SocketTimeoutException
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
) {
    private val log = ConduitLog.tag("Connection")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Mutex()
    // All outgoing packets funnel through one FIFO queue drained by a single writer, so the
    // bytes hit the socket in the exact order send() was called. Without this, launching a
    // coroutine per packet let them race — a file's FILE_COMPLETE could overtake its chunks,
    // and the receiver would finalise an empty/truncated file.
    private val sendQueue = Channel<Packet>(Channel.UNLIMITED)
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    @Volatile private var sendCipher: SessionCipher? = null
    private var receiveCipher: SessionCipher? = null
    private var streamKey: ByteArray? = null
    private var videoSession: VideoSession? = null
    internal val video: VideoSession? get() = videoSession?.takeIf { isAuthenticated && !it.closed }
    internal fun revokeVideo() { videoSession?.close() }
    internal lateinit var pairingKey: ByteArray
        private set
    internal var pairingStarted = false // guarded by the node's pairing lock
    private val handshakeFinished = CompletableDeferred<Unit>()
    var peer: DeviceInfo? = null
        private set
    internal var peerPublicKey: String? = null
        private set
    internal val remoteAddress = socket.inetAddress?.hostAddress

    val isConnected get() = !socket.isClosed
    val isEncrypted get() = isConnected && sendCipher != null
    val isAuthenticated: Boolean
        get() = isEncrypted && peer?.let { device ->
            store.getPaired(device.deviceId)?.let { it.publicKey == peerPublicKey }
        } == true

    internal val fileStreamKey get() = if (isAuthenticated) streamKey?.copyOf() else null

    var onPacket: ((Packet) -> Unit)? = null
    var onHandshaked: ((DeviceInfo) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    fun start() {
        scope.launch {
            try {
                try {
                    socket.soTimeout = 10_000
                    handshake()
                    socket.soTimeout = 0
                } catch (e: HandshakeException) {
                    log.w("Rejected session: ${e.message}")
                    return@launch
                } catch (e: SocketTimeoutException) {
                    log.w("Rejected session: handshake timed out")
                    return@launch
                } catch (e: Exception) {
                    log.w("Rejected session: malformed or incomplete handshake (${e.javaClass.simpleName})")
                    return@launch
                }
                log.i("Encrypted session established (authenticated=$isAuthenticated)")
                onHandshaked?.invoke(checkNotNull(peer))
                handshakeFinished.complete(Unit)
                scope.launch { writeLoop() }
                readLoop()
            } catch (e: Exception) {
                log.w(e, "Session with ${peer?.name} ended")
            } finally {
                log.i("Disconnected from ${peer?.name}")
                close()
                handshakeFinished.complete(Unit)
                onDisconnected?.invoke()
            }
        }
    }

    internal suspend fun awaitHandshake() = handshakeFinished.await()

    private fun handshake() {
        val identity = Packet.create(PacketType.IDENTITY) {
            put("deviceId", self.deviceId)
            put("name", self.name)
            put("deviceType", "android")
            put("protocol", Ports.PROTOCOL_VERSION)
            put("publicKey", crypto.publicKeyBase64)
            put("challenge", Base64.encodeToString(ByteArray(32).also(random::nextBytes), Base64.NO_WRAP))
        }
        val localIdentity = identity.toJson().toByteArray()
        FrameCodec.writeFrame(output, localIdentity)
        val frame = FrameCodec.readFrame(input) ?: throw IllegalStateException("Peer closed during handshake")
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
        val proof = FrameCodec.readFrame(input)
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
            state = ConnectionState.CONNECTED,
        )
        peerPublicKey = peerKey
        receiveCipher = receive
        sendCipher = send
    }

    private fun checkPairedKey(peerId: String, peerKey: String) {
        if (store.getPaired(peerId)?.let { it.publicKey != peerKey } == true) {
            throw HandshakeException("Public key does not match the stored pairing")
        }
    }

    private fun readLoop() {
        while (true) {
            val frame = FrameCodec.readFrame(input) ?: break
            val packet = try {
                Packet.fromJson(String(receiveCipher!!.decrypt(frame)))
            } catch (e: Exception) {
                log.e(e, "Failed to decrypt/parse frame")
                continue
            }
            if (packet.type == PacketType.PING) {
                send(Packet.create(PacketType.PONG))
                continue
            }
            if (packet.type == PacketType.PONG) continue // heartbeat ack — nothing to route
            onPacket?.invoke(packet)
        }
    }

    fun send(packet: Packet) {
        if (!isEncrypted) { log.w("Cannot send ${packet.type} before handshake"); return }
        // Hand off to the single writer; ordering is preserved by the queue, not by luck.
        sendQueue.trySend(packet)
    }

    /** The one place packets are written. Drains the queue in FIFO order so socket order == send order. */
    private suspend fun writeLoop() {
        val c = sendCipher ?: return
        try {
            for (packet in sendQueue) {
                try {
                    val frame = c.encrypt(packet.toJson().toByteArray())
                    writeLock.withLock { FrameCodec.writeFrame(output, frame) }
                } catch (e: Exception) {
                    log.w(e, "Send ${packet.type} failed")
                }
            }
        } catch (_: Exception) {
            // Channel closed / scope cancelled — nothing more to write.
        }
    }

    /** Send one final packet (best-effort), flush it, then close — used for a graceful disconnect. */
    fun closeWith(packet: Packet) {
        revokeVideo()
        val c = sendCipher ?: return close()
        scope.launch {
            try {
                val frame = c.encrypt(packet.toJson().toByteArray())
                writeLock.withLock {
                    FrameCodec.writeFrame(output, frame)
                    output.flush()
                }
            } catch (e: Exception) {
                log.w(e, "Farewell send failed")
            } finally {
                close()
            }
        }
    }

    fun close() {
        revokeVideo()
        sendQueue.close()
        scope.cancel()
        runCatching { socket.close() }
    }

    private class HandshakeException(message: String) : Exception(message)

    private companion object {
        val random = SecureRandom()
        val keyConfirmation = "Conduit/3 key confirmation".toByteArray(Charsets.US_ASCII)
    }
}
