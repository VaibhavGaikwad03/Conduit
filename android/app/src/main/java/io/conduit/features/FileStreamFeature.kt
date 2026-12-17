package io.conduit.features

import io.conduit.logging.ConduitLog
import io.conduit.model.Ports
import io.conduit.network.ConduitNode
import io.conduit.network.FrameCodec
import io.conduit.network.PeerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The authenticated binary data plane for an accepted transfer. */
internal class FileStreamFeature(private val node: ConduitNode, private val files: FileFeature) {
    private val log = ConduitLog.tag("FileStream")
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val handshakes = Semaphore(8)
    @Volatile private var listener: ServerSocket? = null
    private val stopped = AtomicBoolean()
    private val random = SecureRandom()
    val listening get() = listener?.isClosed == false

    fun start() {
        if (stopped.get() || listening) return
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(Ports.FILE_STREAM), 16)
            listener = server
            scope.launch { accept(server) }
        } catch (e: Exception) {
            server.close()
            log.w("File listener unavailable (${e.javaClass.simpleName})")
        }
    }

    fun stop() {
        stopped.set(true)
        runCatching { listener?.close() }
        sockets.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    fun send(t: FileFeature.Transfer, source: InputStream) {
        Socket().use { socket ->
            val registration = t.ended.invokeOnCompletion { runCatching { socket.close() } }
            val deadline = scope.launch {
                delay(HANDSHAKE_MS)
                runCatching { socket.close() }
            }
            try {
                socket.connect(InetSocketAddress(t.session.remoteAddress!!, Ports.FILE_STREAM), HANDSHAKE_MS.toInt())
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                FrameCodec.writeFrame(output, MAGIC)
                FrameCodec.writeFrame(output, node.self.deviceId.toByteArray(Charsets.UTF_8))
                FrameCodec.writeFrame(output, t.id.toByteArray(Charsets.US_ASCII))
                val challenge = ByteArray(32).also(input::readFully)
                val context = context(t.id, t.grant!!, challenge)
                output.write(key(t.session, context, "Conduit/4 file sender proof"))
                verify(input, key(t.session, context, "Conduit/4 file receiver proof"))
                deadline.cancel()

                val records = Records(input, output, key(t.session, context, "Conduit/4 file records"), t.block, sending = true)
                val buffer = ByteArray(t.block)
                var remaining = t.size
                while (remaining > 0) {
                    val count = minOf(remaining, buffer.size.toLong()).toInt()
                    readSource(source, buffer, count)
                    files.recordSent(t, buffer, count)
                    records.write(buffer, count)
                    remaining -= count
                }
                if (source.read() != -1) throw FileIntegrityError("Source size changed")
                records.write(files.markSent(t), HASH)
                socket.shutdownOutput()
            } finally {
                deadline.cancel()
                registration.dispose()
            }
        }
    }

    private suspend fun accept(server: ServerSocket) {
        try {
            while (!stopped.get()) {
                handshakes.acquire()
                val client = try { server.accept() } catch (e: Exception) { handshakes.release(); throw e }
                val waiting = AtomicBoolean(true)
                fun releaseHandshake() {
                    if (waiting.compareAndSet(true, false)) handshakes.release()
                }
                sockets.add(client)
                if (stopped.get()) client.close()
                scope.launch { receive(client, ::releaseHandshake) }.invokeOnCompletion {
                    releaseHandshake()
                    runCatching { client.close() }
                    sockets.remove(client)
                }
            }
        } catch (e: Exception) {
            if (!stopped.get()) log.w("File listener stopped (${e.javaClass.simpleName})")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun receive(socket: Socket, releaseHandshake: () -> Unit) {
        var claimed: FileFeature.Transfer? = null
        var registration: DisposableHandle? = null
        val deadline = scope.launch {
            delay(HANDSHAKE_MS)
            runCatching { socket.close() }
        }
        try {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val magic = FrameCodec.readFrame(input, MAGIC.size, MAGIC.size) ?: return
            if (!magic.contentEquals(MAGIC)) return
            val peerId = FrameCodec.readFrame(input, 1024, 1)?.toString(Charsets.UTF_8) ?: return
            val id = FrameCodec.readFrame(input, 32, 32)?.toString(Charsets.US_ASCII) ?: return
            if (!FileTransferPolicy.isHex(id, 32)) return
            val session = node.authenticatedSessionFor(peerId)?.takeIf { it.supportsVerifiedFiles } ?: return
            val t = files.find(session, id, false) ?: return
            val grant = files.streamGrant(t) ?: return

            val challenge = ByteArray(32).also(random::nextBytes)
            val context = context(id, grant, challenge)
            output.write(challenge)
            verify(input, key(session, context, "Conduit/4 file sender proof"))
            if (!files.claimStream(t)) return
            claimed = t
            deadline.cancel()
            registration = t.ended.invokeOnCompletion { runCatching { socket.close() } }
            releaseHandshake()
            output.write(key(session, context, "Conduit/4 file receiver proof"))

            val records = Records(input, output, key(session, context, "Conduit/4 file records"), t.block, sending = false)
            var remaining = t.size
            var seq = 0L
            while (remaining > 0) {
                val count = records.read(minOf(remaining, t.block.toLong()).toInt(), 1)
                files.receiveBytes(t, seq++, records.plain, count)
                remaining -= count
            }
            records.read(HASH, HASH)
            if (input.read() != -1) throw FileIntegrityError("Unexpected data after file checksum")
            files.verifyAndSave(t, t.size, records.plain.copyOf(HASH))
        } catch (e: Exception) {
            if (claimed != null) files.fail(claimed, e)
            else if (!stopped.get()) log.d("File stream handshake rejected (${e.javaClass.simpleName})")
        } finally {
            deadline.cancel()
            runCatching { socket.close() }
            registration?.dispose()
            claimed?.let(files::finishWorker)
        }
    }

    internal class Records(
        private val input: DataInputStream,
        private val output: OutputStream,
        secret: ByteArray,
        block: Int,
        sending: Boolean,
    ) {
        private val key = SecretKeySpec(secret, "AES").also { secret.fill(0) }
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val nonce = ByteBuffer.allocate(12)
        private val wire = ByteArray(4 + block + TAG)
        private val header = ByteBuffer.wrap(wire)
        val plain = ByteArray(if (sending) 0 else block)
        private var seq = 0L

        fun write(bytes: ByteArray, count: Int) {
            header.putInt(0, count)
            init(Cipher.ENCRYPT_MODE)
            cipher.doFinal(bytes, 0, count, wire, 4)
            output.write(wire, 0, 4 + count + TAG)
        }

        fun read(max: Int, min: Int): Int {
            input.readFully(wire, 0, 4)
            val count = header.getInt(0)
            if (count < min || count > max || count > plain.size) throw FileIntegrityError("Invalid file record length")
            input.readFully(wire, 4, count + TAG)
            init(Cipher.DECRYPT_MODE)
            cipher.doFinal(wire, 4, count + TAG, plain, 0)
            return count
        }

        private fun init(mode: Int) {
            if (seq > 0xffffffffL) throw FileIntegrityError("File record limit reached")
            nonce.putLong(4, seq++)
            cipher.init(mode, key, GCMParameterSpec(128, nonce.array()))
            cipher.updateAAD(wire, 0, 4)
        }
    }

    companion object {
        private val MAGIC = "CFS2".toByteArray(Charsets.US_ASCII)
        private const val TAG = 16
        private const val HASH = 32
        private const val HANDSHAKE_MS = 5_000L

        internal fun context(id: String, grant: ByteArray, challenge: ByteArray) =
            FileTransferPolicy.unhex(id) + grant + challenge

        private fun key(session: PeerConnection, context: ByteArray, label: String) =
            session.deriveVerifiedFileKey(label, context)

        private fun verify(input: DataInputStream, expected: ByteArray) {
            val remote = ByteArray(expected.size).also(input::readFully)
            if (!MessageDigest.isEqual(expected, remote)) throw IOException("Invalid file stream proof")
        }
    }
}
