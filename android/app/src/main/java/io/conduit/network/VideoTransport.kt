package io.conduit.network

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

internal class VideoTransport private constructor(
    private val socket: Socket,
    private val registration: Closeable,
    private val request: VideoRequest,
) : Closeable {
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val key = request.session.derive("Conduit/4 video sender frames", request.kind, request.id)
        .let { bytes -> SecretKeySpec(bytes, "AES").also { bytes.fill(0) } }
    private val nonce = ByteBuffer.allocate(12)
    private val header = ByteBuffer.allocate(4)
    private var sequence = 0L
    private var wire = ByteArray(0)
    private var wireBuffer = ByteBuffer.wrap(wire)
    private var plain = ByteArray(0)

    fun writeFrame(frame: ByteBuffer) {
        check(request.sending)
        checkOpen()
        val size = frame.remaining()
        checkLength(size)
        if (wire.size < 4 + size + TAG) {
            wire = ByteArray(4 + capacity(size) + TAG)
            wireBuffer = ByteBuffer.wrap(wire)
        }
        wireBuffer.clear()
        wireBuffer.putInt(size)
        initCipher(Cipher.ENCRYPT_MODE, wire)
        cipher.doFinal(frame, wireBuffer)
        output.write(wire, 0, 4 + size + TAG)
    }

    /** Reuses the plaintext buffer. The consumer must read it before asking for another frame. */
    fun readFrame(consume: (ByteArray, Int) -> Unit) {
        check(!request.sending)
        checkOpen()
        val deadline = System.nanoTime() + FRAME_TIMEOUT
        readBefore(socket, input, header.array(), 0, 4, deadline)
        val size = header.getInt(0)
        checkLength(size)
        if (wire.size < size + TAG) wire = ByteArray(capacity(size) + TAG)
        if (plain.size < size) plain = ByteArray(capacity(size))
        readBefore(socket, input, wire, 0, size + TAG, deadline)
        initCipher(Cipher.DECRYPT_MODE, header.array())
        cipher.doFinal(wire, 0, size + TAG, plain)
        checkOpen()
        consume(plain, size)
    }

    private fun initCipher(mode: Int, aad: ByteArray) {
        if (sequence > 0xffffffffL) throw IOException("Video frame limit reached")
        nonce.putLong(4, sequence++)
        cipher.init(mode, key, GCMParameterSpec(128, nonce.array()))
        cipher.updateAAD(aad, 0, 4)
    }

    private fun checkOpen() {
        if (request.session.closed || socket.isClosed) throw IOException("Video session closed")
    }

    override fun close() {
        try { socket.close() } finally { registration.close() }
    }

    companion object {
        const val MAX_FRAME_SIZE = 8 * 1024 * 1024
        private const val TAG = 16
        private val random = SecureRandom()
        private val HANDSHAKE_TIMEOUT = TimeUnit.SECONDS.toNanos(2)
        private val FRAME_TIMEOUT = TimeUnit.SECONDS.toNanos(15)

        fun connect(host: String, port: Int, request: VideoRequest): VideoTransport {
            if (!request.sending || !request.claim()) throw IOException("Inactive video request")
            val sock = Socket()
            val registration = request.session.track(sock)
            try {
                val deadline = handshakeDeadline(request)
                sock.connect(InetSocketAddress(host, port), millisLeft(deadline))
                sock.tcpNoDelay = true
                val input = DataInputStream(sock.getInputStream())
                val output = sock.getOutputStream()
                val transcript = ByteArray(80).also(random::nextBytes)
                request.id.copyInto(transcript)
                output.write(transcript, 0, 48)
                readBefore(sock, input, transcript, 48, 32, deadline)
                output.write(proof(request, transcript, sender = true))
                val response = ByteArray(32)
                readBefore(sock, input, response, 0, 32, deadline)
                verify(request, transcript, response, sender = false)
                if (!request.active) throw IOException("Inactive video request")
                return VideoTransport(sock, registration, request)
            } catch (e: Exception) {
                try { sock.close() } finally { registration.close() }
                throw e
            }
        }

        fun accept(server: ServerSocket, request: VideoRequest): VideoTransport {
            if (request.sending || !request.active) throw IOException("Inactive video listener")
            val registration = request.session.track(server)
            val result = CompletableFuture<VideoTransport>()
            var winner: VideoTransport? = null
            try {
                // Multiple bounded handshakes keep a silent connection from owning the listen socket.
                repeat(4) {
                    thread(name = "video-auth") {
                        while (!result.isDone && request.active) {
                            val sock = try { server.accept() } catch (e: IOException) {
                                if (!server.isClosed) result.completeExceptionally(e)
                                return@thread
                            }
                            val tracked = try { request.session.track(sock) } catch (_: IOException) {
                                return@thread
                            }
                            var claimed = false
                            var transferred = false
                            try {
                                val deadline = handshakeDeadline(request)
                                sock.tcpNoDelay = true
                                val input = DataInputStream(sock.getInputStream())
                                val output = sock.getOutputStream()
                                val transcript = ByteArray(80).also(random::nextBytes)
                                readBefore(sock, input, transcript, 0, 48, deadline)
                                if (!request.id.indices.all { transcript[it] == request.id[it] })
                                    throw IOException("Unexpected video request")
                                output.write(transcript, 48, 32)
                                val response = ByteArray(32)
                                readBefore(sock, input, response, 0, 32, deadline)
                                verify(request, transcript, response, sender = true)
                                millisLeft(deadline)
                                if (server.isClosed || !request.claim()) throw IOException("Inactive video request")
                                claimed = true
                                output.write(proof(request, transcript, sender = false))
                                if (!request.active) throw IOException("Inactive video request")
                                val video = VideoTransport(sock, tracked, request)
                                transferred = result.complete(video)
                                if (transferred) return@thread
                            } catch (e: Exception) {
                                if (claimed) result.completeExceptionally(e)
                            } finally {
                                if (!transferred) {
                                    runCatching { sock.close() }
                                    tracked.close()
                                }
                            }
                        }
                    }
                }
                // Closing the listener at expiry, on disconnect, or when leaving the viewer
                // also releases accept() calls. Poll closure without waiting for consent timeout.
                while (!server.isClosed) {
                    try {
                        winner = result.get(minOf(millisLeft(System.nanoTime() + request.remainingNanos()), 200).toLong(),
                            TimeUnit.MILLISECONDS)
                        return winner
                    } catch (_: java.util.concurrent.TimeoutException) {
                        if (!request.active) throw SocketTimeoutException("Video request expired")
                    }
                }
                throw IOException("Video listener closed")
            } catch (e: ExecutionException) {
                throw IOException("Video authentication failed", e.cause)
            } finally {
                if (!result.completeExceptionally(IOException("Video listener closed")) &&
                    winner == null && !result.isCompletedExceptionally) result.getNow(null)?.close()
                server.close()
                registration.close()
            }
        }

        internal fun checkLength(size: Int) {
            if (size !in 1..MAX_FRAME_SIZE) throw IOException("Invalid video frame length")
        }

        private fun capacity(size: Int): Int = (Integer.highestOneBit(size - 1) * 2).coerceAtLeast(1)

        internal fun proof(request: VideoRequest, transcript: ByteArray, sender: Boolean): ByteArray {
            val role = if (sender) "sender" else "receiver"
            val key = request.session.derive("Conduit/4 video $role proof", request.kind, request.id)
            try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(key, "HmacSHA256"))
                return mac.doFinal(transcript)
            } finally { key.fill(0) }
        }

        private fun verify(request: VideoRequest, transcript: ByteArray, received: ByteArray, sender: Boolean) {
            if (!MessageDigest.isEqual(received, proof(request, transcript, sender)))
                throw GeneralSecurityException("Video connection authentication failed")
        }

        private fun handshakeDeadline(request: VideoRequest) =
            System.nanoTime() + minOf(request.remainingNanos(), HANDSHAKE_TIMEOUT)

        private fun millisLeft(deadline: Long): Int {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException("Video read deadline reached")
            return (TimeUnit.NANOSECONDS.toMillis(remaining) + 1).toInt()
        }

        private fun readBefore(socket: Socket, input: DataInputStream, buffer: ByteArray,
            offset: Int, length: Int, deadline: Long) {
            var read = 0
            while (read < length) {
                val timeout = millisLeft(deadline)
                if (socket.soTimeout != timeout) socket.soTimeout = timeout
                val count = input.read(buffer, offset + read, length - read)
                if (count < 0) throw IOException("Video connection closed")
                read += count
            }
        }
    }
}
