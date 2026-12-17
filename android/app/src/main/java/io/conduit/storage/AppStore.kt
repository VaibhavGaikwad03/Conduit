package io.conduit.storage

import android.content.Context
import android.os.Build
import android.util.Base64
import io.conduit.logging.ConduitLog
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.network.CryptoService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Persists settings and peer pins in preferences, and wraps the identity key in Android Keystore.
 */
class AppStore internal constructor(context: Context, private val identityKeyAlias: String) {
    constructor(context: Context) : this(context, "io.conduit.identity.wrap.v1")

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("conduit", Context.MODE_PRIVATE)

    /**
     * A stable ID derived from ANDROID_ID with a persisted UUID fallback. Pairings also
     * require the same private key, which Android retains across in-place app updates.
     */
    val deviceId: String
        get() = prefs.getString("deviceId", null) ?: run {
            val androidId = runCatching {
                android.provider.Settings.Secure.getString(
                    appContext.contentResolver,
                    android.provider.Settings.Secure.ANDROID_ID,
                )
            }.getOrNull()
            val id = if (!androidId.isNullOrBlank() && androidId != "9774d56d682e549c") {
                "android-$androidId"
            } else {
                UUID.randomUUID().toString()
            }
            check(prefs.edit().putString("deviceId", id).commit()) { "Device ID could not be saved" }
            id
        }

    var deviceName: String
        get() = prefs.getString("deviceName", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}".also {
            prefs.edit().putString("deviceName", it).apply()
        }
        set(v) = prefs.edit().putString("deviceName", v).apply()

    internal fun loadIdentity(): CryptoService = synchronized(identityLock) {
        try {
            val storedPublic = prefs.getString("publicKey", null)
            val legacyPrivate = prefs.getString("privateKey", null)
            val store = IdentityKeyStore(File(appContext.noBackupFilesDir, "identity.v1"), identityKeyAlias)
            val id = deviceId
            val protected = store.load(id)
            val identity = when {
                protected != null -> {
                    check(storedPublic == null || protected.publicKeyBase64 == storedPublic)
                    protected
                }
                legacyPrivate != null -> {
                    val privateBytes = Base64.decode(legacyPrivate, Base64.NO_WRAP)
                    try {
                        store.save(id, CryptoService.importIdentity(privateBytes, checkNotNull(storedPublic)))
                    } finally {
                        privateBytes.fill(0)
                    }
                }
                else -> {
                    // Any surviving identity state can signal a missing protected record.
                    check(storedPublic == null && !store.hasWrappingKey() && pairedDevices().isEmpty())
                    store.save(id, CryptoService.createIdentity())
                }
            }
            check(prefs.edit().putString("publicKey", identity.publicKeyBase64)
                .remove("privateKey").commit()) { "Identity metadata could not be saved" }
            identity
        } catch (e: Exception) {
            // Provider and parsing exceptions can contain input. Log only the error class.
            ConduitLog.tag("Storage").e("Device identity storage failed (${e.javaClass.simpleName})")
            throw IdentityStorageException()
        }
    }

    var autoAcceptFromPaired: Boolean
        get() = prefs.getBoolean("autoAccept", true)
        set(v) = prefs.edit().putBoolean("autoAccept", v).apply()

    // ---- Paired devices -------------------------------------------------------

    fun pairedDevices(): List<PairedDevice> {
        val raw = prefs.getString("paired", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            PairedDevice(
                deviceId = o.getString("deviceId"),
                name = o.getString("name"),
                type = runCatching { DeviceType.valueOf(o.getString("type")) }.getOrDefault(DeviceType.UNKNOWN),
                publicKey = o.opt("publicKey") as? String ?: "",
                pairedAt = o.optLong("pairedAt", System.currentTimeMillis()),
            )
        }
    }

    fun isPaired(deviceId: String): Boolean = pairedDevices().any { it.deviceId == deviceId }

    fun getPaired(deviceId: String): PairedDevice? = pairedDevices().firstOrNull { it.deviceId == deviceId }

    fun tryAddPaired(device: PairedDevice): Boolean = synchronized(pairedLock) {
        val list = pairedDevices()
        val existing = list.firstOrNull { it.deviceId == device.deviceId }
        if (existing != null) return@synchronized existing.publicKey == device.publicKey
        savePaired(list + device)
        true
    }

    fun removePaired(deviceId: String) = synchronized(pairedLock) {
        savePaired(pairedDevices().filter { it.deviceId != deviceId })
    }

    private fun savePaired(list: List<PairedDevice>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("deviceId", d.deviceId)
                put("name", d.name)
                put("type", d.type.name)
                put("publicKey", d.publicKey)
                put("pairedAt", d.pairedAt)
            })
        }
        prefs.edit().putString("paired", arr.toString()).apply()
    }

    private companion object {
        val identityLock = Any()
        val pairedLock = Any()
    }
}

internal class IdentityStorageException : IOException(
    "Conduit could not open its device identity. Unlock this device and reopen Conduit. Keep the app data for recovery.",
)
