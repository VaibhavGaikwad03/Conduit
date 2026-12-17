package io.conduit.network

import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class PairingTransactionTest {
    @Test
    fun numericComparisonVectorBindsTheHandshakeIdentity() {
        val key = pairingKey("""{"deviceId":"android-fixture","publicKey":"fixture-key-b"}""")
        val changed = pairingKey("""{"deviceId":"other-fixture","publicKey":"fixture-key-b"}""")
        assertEquals("aea45491c7b39aa4104d68641f707036b352a1b4ccf33ea17f62f249fc626cf3",
            PairingTransaction.computeCommitment(key, REQUEST_ID, bytes(64)).joinToString("") { "%02x".format(it) })
        assertEquals("156341", PairingTransaction.computeCode(key, REQUEST_ID, bytes(32), bytes(64)))
        assertEquals("813146", PairingTransaction.computeCode(changed, REQUEST_ID, bytes(32), bytes(64)))
    }

    @Test
    fun bothApprovalsAndFinalAcknowledgmentAreRequired() {
        for (responderApprovesFirst in listOf(false, true)) {
            val (initiator, responder) = atComparison()
            if (responderApprovesFirst) assertNull(responder.respond(true, 1).reply)

            val initiatorApproval = initiator.respond(true, 1)
            assertEquals(PairingOutcome.PENDING, initiatorApproval.outcome)
            var responderApproval = responder.receive(checkNotNull(initiatorApproval.reply), 2)
            if (!responderApprovesFirst) {
                assertNull(responderApproval.reply)
                assertEquals(PairingOutcome.IGNORED, responder.receive(message(PacketType.PAIR_FINALIZE), 2).outcome)
                responderApproval = responder.respond(true, 3)
            }

            assertEquals(PairingOutcome.PENDING, responderApproval.outcome)
            val approval = checkNotNull(responderApproval.reply)
            val finalize = checkNotNull(initiator.receive(approval, 4).reply)
            assertEquals(PacketType.PAIR_FINALIZE, finalize.type)
            assertEquals(PairingOutcome.IGNORED, initiator.receive(approval, 4).outcome)
            val acknowledgment = responder.receive(finalize, 5)
            assertEquals(PairingOutcome.CONFIRMED, acknowledgment.outcome)
            val ack = checkNotNull(acknowledgment.reply)
            assertEquals(PairingOutcome.CONFIRMED, initiator.receive(ack, 6).outcome)
            assertEquals(PairingOutcome.IGNORED, initiator.receive(ack, 7).outcome)
            assertEquals(PairingOutcome.IGNORED, responder.receive(finalize, 7).outcome)
        }
    }

    @Test
    fun expiredCanceledAndMismatchedMessagesCannotCompletePairing() {
        val (initiator, responder) = atComparison()
        val unsolicited = message(PacketType.PAIR_RESPONSE)
        assertEquals(PairingOutcome.IGNORED, initiator.receive(unsolicited, 1).outcome)
        assertEquals(PairingOutcome.IGNORED, responder.receive(message(PacketType.PAIR_CANCEL, "a".repeat(32)), 1).outcome)

        val approval = checkNotNull(initiator.respond(true, 2).reply)
        val cancellation = checkNotNull(responder.respond(false, 3).reply)
        assertEquals(PairingOutcome.CANCELLED, initiator.receive(cancellation, 4).outcome)
        assertEquals(PairingOutcome.IGNORED, responder.receive(approval, 5).outcome)
        assertEquals(PairingOutcome.IGNORED, responder.respond(true, 5).outcome)

        val (lateInitiator, lateResponder) = atComparison()
        val lateApproval = checkNotNull(lateInitiator.respond(true, PairingTransaction.LIFETIME_MS - 1).reply)
        assertEquals(PairingOutcome.CANCELLED,
            lateResponder.receive(lateApproval, PairingTransaction.LIFETIME_MS).outcome)
        assertEquals(PairingOutcome.CANCELLED,
            lateInitiator.receive(unsolicited, PairingTransaction.LIFETIME_MS).outcome)
    }

    @Test
    fun invalidCommitmentOpeningNeverDisplaysCode() {
        val initiator = PairingTransaction(REQUEST_ID, true, bytes(0), 0)
        val responder = PairingTransaction(REQUEST_ID, false, bytes(0), 0)
        val reveal = checkNotNull(initiator.receive(responder.commit(), 0).reply)
        val reply = checkNotNull(responder.receive(reveal, 0).reply)
        reply.body.put("nonce", Base64.getEncoder().encodeToString(bytes(0)))
        val rejected = initiator.receive(reply, 0)
        assertNull(rejected.code)
        assertEquals(PairingOutcome.CANCELLED, rejected.outcome)
    }

    @Test
    fun finalizationAfterTheDeadlineIsRejectedEvenWithBothApprovals() {
        val (initiator, responder) = atComparison()
        val approval = responder.receive(checkNotNull(initiator.respond(true, 1).reply), 2)
        assertNull(approval.reply)
        val finalize = initiator.receive(checkNotNull(responder.respond(true, 3).reply), 4)
        val expired = responder.receive(checkNotNull(finalize.reply), PairingTransaction.LIFETIME_MS)
        assertEquals(PairingOutcome.CANCELLED, expired.outcome)
        val cancellation = checkNotNull(expired.reply)
        assertEquals(PacketType.PAIR_CANCEL, cancellation.type)
        assertEquals(PairingOutcome.CANCELLED, initiator.receive(cancellation, PairingTransaction.LIFETIME_MS).outcome)
    }

    private fun atComparison(): Pair<PairingTransaction, PairingTransaction> {
        val initiator = PairingTransaction(REQUEST_ID, true, bytes(0), 0)
        val responder = PairingTransaction(REQUEST_ID, false, bytes(0), 0)
        val initiatorNonce = initiator.receive(responder.commit(), 0)
        assertNull(initiatorNonce.code)
        val responderNonce = responder.receive(checkNotNull(initiatorNonce.reply), 0)
        val comparison = initiator.receive(checkNotNull(responderNonce.reply), 0)
        assertTrue(checkNotNull(comparison.code).matches(Regex("[0-9]{6}")))
        assertEquals(comparison.code, responderNonce.code)
        assertNull(responderNonce.reply.body.opt("code"))
        return initiator to responder
    }

    private fun message(type: String, id: String = REQUEST_ID) = Packet.create(type) {
        put("requestId", id)
        if (type == PacketType.PAIR_RESPONSE) put("accepted", true)
    }

    private fun pairingKey(serverIdentity: String): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val local = hash.digest("""{"deviceId":"windows-fixture","publicKey":"fixture-key-a"}""".toByteArray())
        val remote = hash.digest(serverIdentity.toByteArray())
        return CryptoService.deriveSessionKey(bytes(0), "Conduit/3 pairing", hash.digest(local + remote))
    }

    private fun bytes(first: Int) = ByteArray(32) { (first + it).toByte() }

    private companion object {
        const val REQUEST_ID = "0123456789abcdef0123456789abcdef"
    }
}
