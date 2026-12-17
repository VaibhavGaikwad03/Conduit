package io.conduit.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.conduit.network.CryptoService
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Wraps the protocol's stable P-256 identity with a non-exportable Android Keystore key. */
internal class IdentityKeyStore(private val path: File, private val alias: String) {
    private val file = AtomicFile(path)
    private val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun hasWrappingKey(): Boolean = keystore.containsAlias(alias)

    fun load(deviceId: String): CryptoService? {
        val input = try {
            file.openRead()
        } catch (e: FileNotFoundException) {
            if (Files.notExists(path.toPath())) return null
            throw e
        }
        val record = input.use {
            val size = it.channel.size()
            require(size in (IV_SIZE + PUBLIC_KEY_SIZE + TAG_SIZE + 1L)..MAX_RECORD_SIZE)
            ByteArray(size.toInt()).also { bytes -> DataInputStream(it).readFully(bytes) }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(create = false),
            GCMParameterSpec(TAG_SIZE * 8, record, 0, IV_SIZE))
        cipher.updateAAD(aad(deviceId))
        val plain = cipher.doFinal(record, IV_SIZE, record.size - IV_SIZE)
        try {
            require(plain.size > PUBLIC_KEY_SIZE)
            val privateKey = plain.copyOfRange(PUBLIC_KEY_SIZE, plain.size)
            try {
                return CryptoService.importIdentity(privateKey, String(plain, 0, PUBLIC_KEY_SIZE, Charsets.US_ASCII))
            } finally {
                privateKey.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }

    fun save(deviceId: String, identity: CryptoService): CryptoService {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(create = true))
        require(cipher.iv.size == IV_SIZE)
        cipher.updateAAD(aad(deviceId))
        val publicKey = identity.publicKeyBase64.toByteArray(Charsets.US_ASCII)
        require(publicKey.size == PUBLIC_KEY_SIZE)
        val privateKey = identity.exportIdentity()
        val plain = try {
            publicKey + privateKey
        } finally {
            privateKey.fill(0)
        }
        val encrypted = try {
            cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(encrypted)
            output.fd.sync()
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        // Read from disk through the same path future launches use before legacy data is removed.
        return checkNotNull(load(deviceId)).also { check(it.publicKeyBase64 == identity.publicKeyBase64) }
    }

    private fun wrappingKey(create: Boolean): SecretKey {
        if (hasWrappingKey()) return keystore.getKey(alias, null) as SecretKey
        check(create) { "Identity wrapping key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            // Android Keystore places these primitives in secure hardware when supported.
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private fun aad(deviceId: String) = "Conduit identity storage v1:$deviceId".toByteArray(Charsets.UTF_8)

    private companion object {
        const val IV_SIZE = 12
        const val TAG_SIZE = 16
        const val PUBLIC_KEY_SIZE = 124
        const val MAX_RECORD_SIZE = 4096L
    }
}
