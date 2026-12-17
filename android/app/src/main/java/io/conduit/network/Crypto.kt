package io.conduit.network

import android.util.Base64
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-device key pair (ECDH P-256) and session key derivation. Interops with the Windows
 * side: public keys are base64 X.509 SubjectPublicKeyInfo and AES session keys are bound
 * to the handshake transcript. See PROTOCOL.md §5.
 */
class CryptoService private constructor(private val keyPair: KeyPair) {

    val publicKeyBase64: String
        get() = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)

    internal fun exportIdentity(): ByteArray = keyPair.private.encoded

    internal fun deriveSharedKey(peerPublicKeyB64: String): ByteArray {
        require(peerPublicKeyB64.length == 124) { "Invalid P-256 public key encoding" }
        val peerBytes = Base64.decode(peerPublicKeyB64, Base64.NO_WRAP)
        require(Base64.encodeToString(peerBytes, Base64.NO_WRAP) == peerPublicKeyB64) {
            "Invalid P-256 public key encoding"
        }
        val peerKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerBytes)) as ECPublicKey
        val curve = (keyPair.public as ECPublicKey).params
        require(sameCurve(peerKey.params, curve) && peerKey.encoded.contentEquals(peerBytes)) {
            "Invalid P-256 public key"
        }
        val agreement = KeyAgreement.getInstance("ECDH").apply {
            init(keyPair.private)
            doPhase(peerKey, true)
        }
        val shared = agreement.generateSecret()
        return try {
            MessageDigest.getInstance("SHA-256").digest(shared)
        } finally {
            shared.fill(0)
        }
    }

    companion object {
        internal fun deriveSessionKey(sharedKey: ByteArray, label: String, transcriptHash: ByteArray): ByteArray {
            // SP 800-108 counter-mode KDF with HMAC-SHA256 (one 256-bit output block).
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(sharedKey, "HmacSHA256"))
            mac.update(byteArrayOf(0, 0, 0, 1)) // counter, big-endian
            mac.update(label.toByteArray(Charsets.US_ASCII))
            mac.update(0.toByte())
            mac.update(transcriptHash)
            return mac.doFinal(byteArrayOf(0, 0, 1, 0)) // output length in bits, big-endian
        }

        internal fun importIdentity(privateKey: ByteArray, publicKey: String): CryptoService {
            require(publicKey.length == 124)
            val factory = KeyFactory.getInstance("EC")
            val privatePart = factory.generatePrivate(PKCS8EncodedKeySpec(privateKey))
            val publicPart = factory.generatePublic(
                X509EncodedKeySpec(Base64.decode(publicKey, Base64.NO_WRAP)),
            ) as ECPublicKey
            val curve = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }.getParameterSpec(ECParameterSpec::class.java)
            require(sameCurve(publicPart.params, curve))
            require(Base64.encodeToString(publicPart.encoded, Base64.NO_WRAP) == publicKey)

            // A valid encoding alone cannot establish that these halves belong together.
            val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(privatePart)
                update(challenge)
                val proof = sign()
                initVerify(publicPart)
                update(challenge)
                verify(proof)
            }
            require(signature) { "Stored identity key pair does not match" }
            return CryptoService(KeyPair(publicPart, privatePart))
        }

        internal fun createIdentity(): CryptoService {
            val generator = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            return CryptoService(generator.generateKeyPair())
        }

        private fun sameCurve(first: ECParameterSpec, second: ECParameterSpec): Boolean =
            first.curve == second.curve && first.generator == second.generator &&
                first.order == second.order && first.cofactor == second.cofactor
    }
}

/** AES-256-GCM framing: nonce(12) || ciphertext || tag(16). Matches the .NET SessionCipher. */
class SessionCipher(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "AES")
    private val random = SecureRandom()

    fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        }
        val ctWithTag = cipher.doFinal(plaintext) // ciphertext || tag
        return nonce + ctWithTag
    }

    fun decrypt(frame: ByteArray): ByteArray {
        require(frame.size >= NONCE + TAG) { "Frame too short" }
        val nonce = frame.copyOfRange(0, NONCE)
        val ctWithTag = frame.copyOfRange(NONCE, frame.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        }
        return cipher.doFinal(ctWithTag)
    }

    internal companion object {
        private const val NONCE = 12
        private const val TAG = 16
        private const val TAG_BITS = 128
        const val OVERHEAD = NONCE + TAG
    }
}
