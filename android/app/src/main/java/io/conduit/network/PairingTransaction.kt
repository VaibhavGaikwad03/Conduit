package io.conduit.network

import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal enum class PairingOutcome { PENDING, IGNORED, CANCELLED, CONFIRMED }

internal data class PairingUpdate(
    val reply: Packet? = null,
    val code: String? = null,
    val outcome: PairingOutcome = PairingOutcome.PENDING,
)

/** Numeric comparison for one confirmed handshake and one pairing request. */
internal class PairingTransaction(val id: String, private val initiator: Boolean, private val key: ByteArray, now: Long) {
    private enum class Stage { COMMITMENT, NONCE, CONFIRMATION, FINALIZATION, ENDED }
    private var stage = if (initiator) Stage.COMMITMENT else Stage.NONCE
    private val nonce = ByteArray(32).also(random::nextBytes)
    private var commitment: ByteArray? = null
    private var localAccepted = false
    private var remoteAccepted = false

    val deadline = now + LIFETIME_MS
    fun hasExpired(now: Long) = now >= deadline

    fun commit() = message(PacketType.PAIR_COMMIT) {
        put("commitment", Base64.getEncoder().encodeToString(computeCommitment(key, id, nonce)))
    }

    fun receive(packet: Packet, now: Long): PairingUpdate {
        if (stage == Stage.ENDED || packet.body.opt("requestId") != id) return ignored()
        if (hasExpired(now)) return cancel()
        return when {
            packet.type == PacketType.PAIR_CANCEL -> endCancelled()
            packet.type == PacketType.PAIR_COMMIT && stage == Stage.COMMITMENT -> {
                commitment = readFixedBytes(packet, "commitment") ?: return cancel()
                stage = Stage.NONCE
                PairingUpdate(reply = reveal())
            }
            packet.type == PacketType.PAIR_NONCE && stage == Stage.NONCE -> {
                val remoteNonce = readFixedBytes(packet, "nonce") ?: return cancel()
                if (initiator && !MessageDigest.isEqual(commitment, computeCommitment(key, id, remoteNonce))) {
                    return cancel()
                }
                stage = Stage.CONFIRMATION
                val code = if (initiator) computeCode(key, id, nonce, remoteNonce)
                    else computeCode(key, id, remoteNonce, nonce)
                PairingUpdate(reply = if (initiator) null else reveal(), code = code)
            }
            packet.type == PacketType.PAIR_RESPONSE && stage == Stage.CONFIRMATION && !remoteAccepted &&
                (!initiator || localAccepted) -> {
                val accepted = packet.body.opt("accepted") as? Boolean ?: return ignored()
                if (!accepted) return endCancelled()
                remoteAccepted = true
                readyToFinalize()
            }
            packet.type == PacketType.PAIR_FINALIZE && stage == Stage.FINALIZATION -> {
                stage = Stage.ENDED
                PairingUpdate(
                    reply = if (initiator) null else message(PacketType.PAIR_FINALIZE),
                    outcome = PairingOutcome.CONFIRMED,
                )
            }
            else -> ignored()
        }
    }

    fun respond(accepted: Boolean, now: Long): PairingUpdate {
        if (stage != Stage.CONFIRMATION || localAccepted) return ignored()
        if (hasExpired(now) || !accepted) return cancel()
        localAccepted = true
        return if (initiator) PairingUpdate(reply = approval()) else readyToFinalize()
    }

    fun cancel(): PairingUpdate {
        stage = Stage.ENDED
        return PairingUpdate(reply = message(PacketType.PAIR_CANCEL), outcome = PairingOutcome.CANCELLED)
    }

    private fun readyToFinalize(): PairingUpdate {
        if (!localAccepted || !remoteAccepted) return PairingUpdate()
        stage = Stage.FINALIZATION
        return PairingUpdate(reply = if (initiator) message(PacketType.PAIR_FINALIZE) else approval())
    }

    private fun approval() = message(PacketType.PAIR_RESPONSE) { put("accepted", true) }

    private fun endCancelled(): PairingUpdate {
        stage = Stage.ENDED
        return PairingUpdate(outcome = PairingOutcome.CANCELLED)
    }

    private fun reveal() = message(PacketType.PAIR_NONCE) {
        put("nonce", Base64.getEncoder().encodeToString(nonce))
    }

    private fun message(type: String, build: (JSONObject.() -> Unit)? = null) = Packet.create(type) {
        put("requestId", id)
        build?.invoke(this)
    }

    private fun readFixedBytes(packet: Packet, field: String): ByteArray? {
        val text = packet.body.opt(field) as? String
        if (text?.length != 44) return null
        val bytes = try { Base64.getDecoder().decode(text) } catch (_: IllegalArgumentException) { return null }
        return bytes.takeIf { it.size == 32 && Base64.getEncoder().encodeToString(it) == text }
    }

    companion object {
        const val LIFETIME_MS = 60_000L
        private val random = SecureRandom()
        private val requestId = Regex("[0-9a-f]{32}")
        fun isRequestId(id: String) = requestId.matches(id)
        private fun ignored() = PairingUpdate(outcome = PairingOutcome.IGNORED)

        fun computeCommitment(key: ByteArray, id: String, nonce: ByteArray): ByteArray =
            hmac(key, "Conduit responder commitment".toByteArray(Charsets.US_ASCII) +
                id.toByteArray(Charsets.US_ASCII) + nonce)

        fun computeCode(key: ByteArray, id: String, initiatorNonce: ByteArray, responderNonce: ByteArray): String {
            val digest = hmac(key, "Conduit numeric comparison".toByteArray(Charsets.US_ASCII) +
                id.toByteArray(Charsets.US_ASCII) + initiatorNonce + responderNonce)
            return (ByteBuffer.wrap(digest).long.toULong() % 1_000_000uL).toString().padStart(6, '0')
        }

        private fun hmac(key: ByteArray, message: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(message)
        }
    }
}
