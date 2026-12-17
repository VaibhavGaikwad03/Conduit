package io.conduit.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.network.CryptoService
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

class IdentityStorageTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "conduit.identity.test.${UUID.randomUUID()}"
    private val dir = File(target.noBackupFilesDir, alias)
    private val record = File(dir, "identity.v1")
    private val context = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = dir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            target.getSharedPreferences(alias, mode)
    }
    private val prefs get() = context.getSharedPreferences("conduit", Context.MODE_PRIVATE)
    private fun appStore() = AppStore(context, alias)
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Before
    fun setup() {
        assertTrue(dir.mkdir())
    }

    @After
    fun cleanup() {
        target.deleteSharedPreferences(alias)
        dir.deleteRecursively()
        keyStore().deleteEntry(alias)
    }

    @Test
    fun migratesLegacyIdentityAndPeerPinsThenReopensSameKey() {
        val legacy = CryptoService.createIdentity()
        val remote = CryptoService.createIdentity()
        val pin = PairedDevice("windows-test", "PC", DeviceType.WINDOWS, remote.publicKeyBase64, 1)
        assertTrue(appStore().tryAddPaired(pin))
        seedLegacy(legacy, legacy.publicKeyBase64)

        val migrated = appStore().loadIdentity()
        val reopened = appStore()
        val reopenedIdentity = reopened.loadIdentity()
        assertEquals("android-test", reopened.deviceId)
        assertEquals(pin, reopened.getPaired(pin.deviceId))
        assertEquals(legacy.publicKeyBase64, migrated.publicKeyBase64)
        assertEquals(legacy.publicKeyBase64, reopenedIdentity.publicKeyBase64)
        assertArrayEquals(remote.deriveSharedKey(legacy.publicKeyBase64), reopenedIdentity.deriveSharedKey(pin.publicKey))
        assertFalse(prefs.contains("privateKey"))
        assertTrue(record.isFile)
        assertNotNull(keyStore().getKey(alias, null))
        assertTrue(keyStore().getKey(alias, null).encoded == null)
    }

    @Test
    fun newInstallReopensSameKeyAndFailsClosedWhenWrappingKeyDisappears() {
        val initial = appStore().loadIdentity().publicKeyBase64
        assertEquals(initial, appStore().loadIdentity().publicKeyBase64)
        val originalRecord = record.readBytes()
        keyStore().deleteEntry(alias)

        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertEquals(initial, prefs.getString("publicKey", null))
        assertArrayEquals(originalRecord, record.readBytes())
        assertFalse(keyStore().containsAlias(alias))
    }

    @Test
    fun failsClosedForCorruptOrMissingProtectedRecord() {
        val initial = appStore().loadIdentity().publicKeyBase64
        val corrupt = record.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        record.writeBytes(corrupt)
        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertArrayEquals(corrupt, record.readBytes())
        assertTrue(record.delete())
        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertFalse(record.exists())
        assertEquals(initial, prefs.getString("publicKey", null))
        assertTrue(prefs.edit().clear().commit())
        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertFalse(record.exists())
    }

    @Test
    fun keepsLegacyKeyIfMigrationCannotVerifyOrWrite() {
        val legacy = CryptoService.createIdentity()
        seedLegacy(legacy, CryptoService.createIdentity().publicKeyBase64)
        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertTrue(prefs.contains("privateKey"))
        assertFalse(record.exists())

        seedLegacy(legacy, legacy.publicKeyBase64)
        val stagedFile = File(dir, "identity.v1.new").apply { mkdir() }
        File(stagedFile, "block-atomic-write").writeText("fixture")
        assertThrows(IdentityStorageException::class.java) { appStore().loadIdentity() }
        assertTrue(prefs.contains("privateKey"))
        assertTrue(stagedFile.deleteRecursively())
        assertEquals(legacy.publicKeyBase64, appStore().loadIdentity().publicKeyBase64)
        assertFalse(prefs.contains("privateKey"))
    }

    private fun seedLegacy(crypto: CryptoService, publicKey: String) {
        val pkcs8 = crypto.exportIdentity()
        try {
            assertTrue(prefs.edit().putString("deviceId", "android-test")
                .putString("privateKey", Base64.encodeToString(pkcs8, Base64.NO_WRAP))
                .putString("publicKey", publicKey).commit())
        } finally {
            pkcs8.fill(0)
        }
    }
}
