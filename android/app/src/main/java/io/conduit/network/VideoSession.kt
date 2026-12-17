package io.conduit.network

import io.conduit.protocol.Packet
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class VideoKind(val wire: Byte) { WEBCAM(1), SCREEN(2), DESKTOP(3) }

internal class VideoSession(private val root: ByteArray, val deviceId: String) {
    private val resources = mutableSetOf<Closeable>()
    private val lastReceived = LongArray(4)
    private var next = 0L
    @Volatile var closed = false
        private set

    @Synchronized
    fun create(kind: VideoKind): VideoRequest? {
        if (closed) return null
        val id = ByteArray(16).also(random::nextBytes)
        ByteBuffer.wrap(id).putLong(++next)
        return VideoRequest(this, kind, id, sending = false)
    }

    @Synchronized
    fun accept(kind: VideoKind, packet: Packet): VideoRequest? {
        val text = packet.body.opt("streamId") as? String
        if (closed || text?.length != 32) return null
        val id = ByteArray(16)
        for (i in id.indices) {
            val high = hex.indexOf(text[2 * i])
            val low = hex.indexOf(text[2 * i + 1])
            if (high < 0 || low < 0) return null
            id[i] = (high * 16 + low).toByte()
        }
        val serial = ByteBuffer.wrap(id).long
        val kindIndex = kind.wire.toInt()
        if (serial <= lastReceived[kindIndex]) return null
        lastReceived[kindIndex] = serial
        return VideoRequest(this, kind, id, sending = true)
    }

    fun derive(label: String, kind: VideoKind, id: ByteArray): ByteArray =
        CryptoService.deriveSessionKey(root, label, byteArrayOf(kind.wire) + id)

    @Synchronized
    fun track(resource: Closeable): Closeable {
        if (closed) {
            resource.close()
            throw IOException("Video session closed")
        }
        resources.add(resource)
        return Closeable { synchronized(this) { resources.remove(resource) } }
    }

    fun close() {
        val active = synchronized(this) {
            if (closed) return
            closed = true
            resources.toList().also { resources.clear() }
        }
        for (resource in active) runCatching { resource.close() }
    }

    private companion object { val random = SecureRandom() }
}

private const val hex = "0123456789abcdef"

internal class VideoRequest(
    val session: VideoSession,
    val kind: VideoKind,
    val id: ByteArray,
    val sending: Boolean,
    private val now: () -> Long = System::nanoTime,
) {
    private val expires = now() + TimeUnit.SECONDS.toNanos(60)
    private val claimed = AtomicBoolean()
    val streamId = buildString(32) {
        for (b in id) {
            append(hex[(b.toInt() and 255) shr 4])
            append(hex[b.toInt() and 15])
        }
    }
    val active get() = !session.closed && remainingNanos() > 0
    fun remainingNanos(): Long = expires - now()
    fun claim(): Boolean = active && claimed.compareAndSet(false, true)
    fun matches(session: VideoSession?, packet: Packet) =
        this.session === session && packet.body.opt("streamId") == streamId
}
