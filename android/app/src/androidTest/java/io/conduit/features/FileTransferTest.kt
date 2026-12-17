package io.conduit.features

import android.content.ContentUris
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import io.conduit.model.DeviceInfo
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.network.ConduitNode
import io.conduit.network.PeerConnection
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.runtime.ConduitRuntime
import io.conduit.storage.AppStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID

class FileTransferTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val marker = UUID.randomUUID().toString().replace("-", "")
    private val root = File(context.cacheDir, marker).apply { mkdir() }
    private val aliases = mutableListOf<String>()
    private val resolver = context.contentResolver

    @After fun clean() {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        aliases.forEach { alias -> context.deleteSharedPreferences(alias); keystore.deleteEntry(alias) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) rows(marker).forEach { resolver.delete(it, null, null) }
        ConduitRuntime.transfers.value.filter { marker in it.name }.forEach { ConduitRuntime.removeTransfer(it.id) }
        root.deleteRecursively()
    }

    @Test fun concurrentBinaryAndControlTransfersWaitForVerifiedSaveResult() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val f = Fixture()
        try {
            withTimeout(15_000) {
                val session = f.start()
                val names = listOf("$marker-raw-資料.bin", "$marker-small.bin", "$marker-empty.bin")
                val bytes = listOf(2 * 1024 * 1024 + 27, 100 * 1024 + 7, 0).map { n ->
                    ByteArray(n).also(SecureRandom()::nextBytes)
                }
                val jobs = names.zip(bytes).map { (name, data) ->
                    val source = File(root, name).apply { writeBytes(data) }
                    f.sender.sendFile(session, Uri.fromFile(source))
                }
                val results = List(3) { f.next(PacketType.FILE_RESULT) }
                assertTrue(results.all { it.getBool("ok") })
                assertTrue(jobs.none { it.isCompleted })
                assertFalse(ConduitRuntime.transfers.value.any { it.sending && marker in it.name && it.done })
                assertEquals(3, rows(marker).size)
                for ((name, data) in names.zip(bytes)) {
                    val uri = rows(name).single()
                    assertArrayEquals(data, resolver.openInputStream(uri)!!.use { it.readBytes() })
                }
                val search = FileSearchFeature(context)
                val receiverSession = checkNotNull(f.b.authenticatedSessionFor(f.a.self.deviceId))
                val grant = search.search(names.first(), receiverSession).first.single().id
                assertNull(search.takeDownload(grant, session))
                assertNotNull(search.takeDownload(grant, receiverSession))
                assertNull(search.takeDownload(grant, receiverSession))
                results.forEach { f.sender.handle(it, session) }
                jobs.forEach { it.join() }
                assertEquals(3, ConduitRuntime.transfers.value.count { it.sending && marker in it.name && it.done })
            }
        } finally { f.stop() }
    }

    @Test fun checksumFailureAndCancellationDeletePartialsAndDisconnectionInvalidatesOffers() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val f = Fixture()
        try {
            withTimeout(15_000) {
                val session = f.start()
                val corrupt = f.offer(session, "$marker-corrupt")
                session.sendAuthenticated(chunk(corrupt, 0, "AQIDBA=="))
                session.sendAuthenticated(packet(PacketType.FILE_COMPLETE, corrupt) {
                    put("size", 4L); put("chunks", 1L); put("sha256", "0".repeat(64))
                })
                assertEquals("integrity", f.next(PacketType.FILE_RESULT).getString("reason"))
                assertTrue(rows("$marker-corrupt").isEmpty())

                val fromSender = f.offer(session, "$marker-sender-cancel")
                session.sendAuthenticated(chunk(fromSender, 0, "AQI="))
                session.sendAuthenticated(packet(PacketType.FILE_CANCEL, fromSender) {
                    put("sending", true); put("failed", false)
                })
                awaitState("$marker-sender-cancel", TransferState.CANCELLED)
                assertTrue(rows("$marker-sender-cancel").isEmpty())

                val fromReceiver = f.offer(session, "$marker-receiver-cancel")
                val incoming = awaitState("$marker-receiver-cancel", TransferState.ACCEPTED)
                f.receiver.cancel(incoming.id)
                val cancel = f.next(PacketType.FILE_CANCEL)
                assertEquals(fromReceiver, cancel.getString("transferId"))
                assertFalse(cancel.getBool("sending", true))
                assertTrue(rows("$marker-receiver-cancel").isEmpty())

                val interrupted = f.offer(session, "$marker-interrupted")
                session.sendAuthenticated(chunk(interrupted, 0, "AQI="))
                val offline = CompletableDeferred<Unit>()
                f.b.onPeerDisconnected = { offline.complete(Unit) }
                f.a.disconnect(f.b.self.deviceId)
                offline.await()
                val failed = awaitState("$marker-interrupted", TransferState.FAILED)
                assertEquals("Connection ended", failed.reason)
                assertTrue(rows("$marker-interrupted").isEmpty())
                val replacement = f.connect()
                assertTrue(replacement !== session)
                replacement.sendAuthenticated(chunk(interrupted, 1, "AwQ="))
                assertTrue(rows("$marker-interrupted").isEmpty())
            }
        } finally { f.stop() }
    }

    private suspend fun awaitState(name: String, state: TransferState) =
        ConduitRuntime.transfers.first { list -> list.any { it.name == name && it.state == state } }
            .single { it.name == name && it.state == state }

    private fun chunk(id: String, seq: Long, data: String) = packet(PacketType.FILE_CHUNK, id) {
        put("seq", seq); put("dataB64", data)
    }

    private fun packet(type: String, id: String, build: org.json.JSONObject.() -> Unit) = Packet.create(type) {
        put("transferId", id); build()
    }

    private fun rows(name: String): List<Uri> {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val column = MediaStore.Downloads.DISPLAY_NAME
        return buildList {
            resolver.query(collection, arrayOf(MediaStore.Downloads._ID), "$column LIKE ?", arrayOf("%$name%"), null)
                ?.use { while (it.moveToNext()) add(ContentUris.withAppendedId(collection, it.getLong(0))) }
        }
    }

    private fun store(suffix: String): AppStore {
        val alias = "conduit.file.test.$marker.$suffix"
        val directory = File(root, suffix).apply { mkdir() }
        aliases.add(alias)
        val wrapper = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(alias, mode)
        }
        check(wrapper.getSharedPreferences("conduit", Context.MODE_PRIVATE).edit().putString("deviceId", alias).commit())
        return AppStore(wrapper, alias)
    }

    private inner class Fixture {
        private val left = store("left")
        private val right = store("right")
        val a: ConduitNode
        val b: ConduitNode
        val sender: FileFeature
        val receiver: FileFeature
        private val replies = Channel<Packet>(32)

        init {
            left.loadIdentity()
            right.loadIdentity()
            fun pin(local: AppStore, remote: AppStore) {
                assertTrue(local.tryAddPaired(PairedDevice(remote.deviceId, remote.deviceName, DeviceType.ANDROID,
                    remote.loadIdentity().publicKeyBase64)))
            }
            pin(left, right)
            pin(right, left)
            a = ConduitNode(left, 0, false)
            b = ConduitNode(right, 0, false)
            sender = FileFeature(context, a)
            receiver = FileFeature(context, b)
            b.onPacket = { _, packet, session -> receiver.handle(packet, session) }
            a.onPacket = { _, packet, session ->
                if (packet.type == PacketType.FILE_ACCEPT) sender.handle(packet, session)
                replies.trySend(packet)
            }
        }

        suspend fun start(): PeerConnection {
            a.start()
            b.start()
            receiver.start()
            return connect()
        }

        suspend fun connect(): PeerConnection {
            val aOnline = CompletableDeferred<Unit>()
            val bOnline = CompletableDeferred<Unit>()
            a.onPeerConnected = { aOnline.complete(Unit) }
            b.onPeerConnected = { bOnline.complete(Unit) }
            val endpoint = DeviceInfo(b.self.deviceId, b.self.name, DeviceType.ANDROID,
                ipAddress = "127.0.0.1", tcpPort = b.self.tcpPort)
            a.observeEndpoint(endpoint)
            a.connect(endpoint)
            aOnline.await()
            bOnline.await()
            assertTrue(checkNotNull(b.authenticatedSessionFor(a.self.deviceId)).supportsVerifiedFiles)
            return checkNotNull(a.authenticatedSessionFor(b.self.deviceId)).also { assertTrue(it.supportsVerifiedFiles) }
        }

        suspend fun next(type: String): Packet {
            while (true) {
                val packet = replies.receive()
                if (packet.type == type) return packet
            }
        }

        suspend fun offer(session: PeerConnection, name: String): String {
            val id = UUID.randomUUID().toString().replace("-", "")
            session.sendAuthenticated(packet(PacketType.FILE_OFFER, id) {
                put("name", name); put("size", 4L); put("stream", false)
            })
            val accept = next(PacketType.FILE_ACCEPT)
            assertEquals(id, accept.getString("transferId"))
            assertTrue(rows(name).isEmpty())
            return id
        }

        suspend fun stop() {
            sender.stop()
            receiver.stop()
            a.stop().join()
            b.stop().join()
        }
    }
}
