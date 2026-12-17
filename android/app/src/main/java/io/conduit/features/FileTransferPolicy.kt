package io.conduit.features

import io.conduit.protocol.Packet
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

enum class TransferState { OFFERED, ACCEPTED, TRANSFERRING, VERIFYING, COMPLETED, FAILED, CANCELLED }

data class FileTransferLimits(
    val concurrent: Int = 4,
    val pendingOffers: Int = 4,
    val chunkBytes: Int = 64 * 1024,
    val blockBytes: Int = 1024 * 1024,
    val fileBytes: Long = 64L * 1024 * 1024 * 1024,
    val bufferBytes: Long = 20 * 1024 * 1024,
    val offersPerSession: Int = 4096,
    val freeSpaceReserve: Long = 16 * 1024 * 1024,
    val idleTimeoutMs: Long = 30_000,
) {
    internal val bufferCost = 4 * (maxOf(chunkBytes, blockBytes) + 4096)
    init {
        require(concurrent in 1..16 && pendingOffers in 1..concurrent &&
            chunkBytes in 1024..FileTransferPolicy.MAX_CHUNK && blockBytes in 1024..FileTransferPolicy.MAX_BLOCK &&
            fileBytes in 0..(1024L * 1024 * 1024 * 1024) && bufferBytes >= bufferCost &&
            offersPerSession in 1..16384 && freeSpaceReserve >= 0 && idleTimeoutMs in 1..3_600_000)
    }
}

internal class FileIntegrityError(message: String) : IOException(message)

internal object FileTransferPolicy {
    const val STREAM_THRESHOLD = 1024 * 1024L
    const val MAX_CHUNK = 64 * 1024
    const val MAX_BLOCK = 1024 * 1024
    private const val HEX = "0123456789abcdef"

    fun isHex(s: String?, length: Int) = s?.length == length && s.all { it in HEX }
    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { b ->
            append(HEX[(b.toInt() and 0xff) ushr 4])
            append(HEX[b.toInt() and 15])
        }
    }
    fun unhex(s: String) = ByteArray(s.length / 2) { i ->
        ((HEX.indexOf(s[i * 2]) shl 4) or HEX.indexOf(s[i * 2 + 1])).toByte()
    }

    fun text(packet: Packet, name: String): String? = packet.body.opt(name) as? String
    fun number(packet: Packet, name: String): Long = when (val value = packet.body.opt(name)) {
        is Int -> value.toLong()
        is Long -> value
        else -> -1
    }
    fun flag(packet: Packet, name: String): Boolean? = packet.body.opt(name) as? Boolean

    fun safeName(name: String?): Boolean {
        if (name.isNullOrBlank() || name.length > 200 || name.toByteArray(Charsets.UTF_8).size > 200 ||
            !Charsets.UTF_8.newEncoder().canEncode(name) || name.endsWith('.') ||
            name.first().isWhitespace() || name.last().isWhitespace() ||
            name.any { it in "/\\:*?\"<>|" || it.isISOControl() || it == '\uFFFD' ||
                it in "\u061C\u200E\u200F" || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return false
        val stem = name.substringBefore('.').trimEnd().uppercase(Locale.ROOT)
        return stem !in setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$") &&
            !(stem.length == 4 && (stem.startsWith("COM") || stem.startsWith("LPT")) && stem[3] in "0123456789¹²³")
    }

    fun hasSpace(available: Long, alreadyReserved: Long, size: Long, reserve: Long) =
        available >= reserve && available - reserve >= alreadyReserved && available - reserve - alreadyReserved >= size

    fun candidate(name: String, index: Int): String {
        if (index == 0) return name
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name ($index)" else "${name.substring(0, dot)} ($index)${name.substring(dot)}"
    }

    fun decodeChunk(encoded: String?, limit: Int): ByteArray {
        if (encoded.isNullOrEmpty() || encoded.length > ((limit + 2) / 3) * 4)
            throw FileIntegrityError("Invalid file chunk length")
        val data = try { Base64.getDecoder().decode(encoded) }
        catch (_: IllegalArgumentException) { throw FileIntegrityError("Invalid file chunk encoding") }
        if (data.isEmpty() || data.size > limit || Base64.getEncoder().encodeToString(data) != encoded)
            throw FileIntegrityError("Invalid file chunk encoding")
        return data
    }
}

internal class FileIntegrity(private val declaredSize: Long) {
    private val sha = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
        private set
    var sequence = 0L
        private set

    fun add(seq: Long, data: ByteArray, count: Int) {
        if (seq != sequence || count !in 1..data.size || count > declaredSize - bytes)
            throw FileIntegrityError("Unexpected file sequence or size")
        sha.update(data, 0, count)
        bytes += count
        sequence++
    }

    fun finish(count: Long, chunks: Long? = null): ByteArray {
        if (count != declaredSize || bytes != declaredSize || (chunks != null && chunks != sequence))
            throw FileIntegrityError("File size or chunk count mismatch")
        return sha.digest()
    }

    fun verify(count: Long, digest: ByteArray, chunks: Long? = null) {
        if (!MessageDigest.isEqual(finish(count, chunks), digest))
            throw FileIntegrityError("File checksum mismatch")
    }
}
