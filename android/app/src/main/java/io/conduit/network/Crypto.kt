package io.conduit.network

import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-device key pair (ECDH P-256) and session key derivation. Interops with the Windows
 * side: public keys are base64 X.509 SubjectPublicKeyInfo, private keys base64 PKCS#8,
 * AES session keys are bound to the handshake transcript. See PROTOCOL.md §5.
 */
class CryptoService private constructor(private val keyPair: KeyPair) {

    val publicKeyBase64: String
        get() = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)

    val privateKeyBase64: String
        get() = Base64.encodeToString(keyPair.private.encoded, Base64.NO_WRAP)

    internal fun deriveSharedKey(peerPublicKeyB64: String): ByteArray {
        require(peerPublicKeyB64.length == 124) { "Invalid P-256 public key encoding" }
        val peerBytes = Base64.decode(peerPublicKeyB64, Base64.NO_WRAP)
        require(Base64.encodeToString(peerBytes, Base64.NO_WRAP) == peerPublicKeyB64) {
            "Invalid P-256 public key encoding"
        }
        val peerKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerBytes)) as ECPublicKey
        val curve = (keyPair.public as ECPublicKey).params
        require(peerKey.params.curve == curve.curve && peerKey.params.generator == curve.generator &&
            peerKey.params.order == curve.order && peerKey.params.cofactor == curve.cofactor &&
            peerKey.encoded.contentEquals(peerBytes)) { "Invalid P-256 public key" }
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

        /** Load a stable identity from persisted key pair, or generate a fresh one. */
        fun loadOrCreate(privateKeyB64: String?, publicKeyB64: String?): CryptoService {
            if (!privateKeyB64.isNullOrEmpty() && !publicKeyB64.isNullOrEmpty()) {
                try {
                    val kf = KeyFactory.getInstance("EC")
                    val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privateKeyB64, Base64.NO_WRAP)))
                    val pub = kf.generatePublic(X509EncodedKeySpec(Base64.decode(publicKeyB64, Base64.NO_WRAP)))
                    return CryptoService(KeyPair(pub, priv))
                } catch (_: Exception) {
                    // fall through to fresh key
                }
            }
            val gen = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            return CryptoService(gen.generateKeyPair())
        }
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
