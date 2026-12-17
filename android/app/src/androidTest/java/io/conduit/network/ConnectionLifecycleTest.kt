package io.conduit.network

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import io.conduit.model.ConnectionState
import io.conduit.model.DeviceInfo
import io.conduit.model.DeviceType
import io.conduit.model.PairedDevice
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.storage.AppStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class ConnectionLifecycleTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtures = mutableListOf<Pair<String, File>>()

    @After fun cleanIdentityFixtures() {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        fixtures.forEach { (alias, directory) ->
            context.deleteSharedPreferences(alias)
            keys.deleteEntry(alias)
            directory.deleteRecursively()
        }
    }

    @Test fun numericPairingSendsTheFinalAcknowledgmentBeforeNewFeatureTraffic() = runBlocking {
        val a = ConduitNode(store("a-pairing-order"), 0, false)
        val b = ConduitNode(store("b-pairing-order"), 0, false)
        a.start()
        b.start()
        try {
            withTimeout(10_000) {
                val aPrompt = CompletableDeferred<PairingPrompt>()
                val bPrompt = CompletableDeferred<PairingPrompt>()
                val sent = CompletableDeferred<PacketSend>()
                val received = CompletableDeferred<Unit>()
                a.onPairingRequest = { aPrompt.complete(it) }
                b.onPairingRequest = { bPrompt.complete(it) }
                a.onPacket = { _, packet, _ -> if (packet.type == PacketType.CLIPBOARD) received.complete(Unit) }
                b.onPeerConnected = { sent.complete(b.sendTo(a.self.deviceId, Packet.create(PacketType.CLIPBOARD))) }
                a.startPairing(address(b))
                val left = aPrompt.await()
                val right = bPrompt.await()
                assertEquals(left.code, right.code)
                left.respond(true)
                right.respond(true)
                assertEquals(SendStatus.TRANSMITTED, sent.await().await())
                received.await()
                assertTrue(a.isConnected(b.self.deviceId) && b.isConnected(a.self.deviceId))
            }
        } finally {
            a.stop().join()
            b.stop().join()
        }
    }

    @Test fun crossedDialsAgreeAndManualDisconnectAndForgetPreventRetries() = runBlocking {
        val (first, second) = pairedStores()
        val a = ConduitNode(first, 0, false)
        val b = ConduitNode(second, 0, false)
        a.start()
        b.start()
        val release = CompletableDeferred<Unit>()
        val toA = Relay(this, a.self.tcpPort, release)
        val toB = Relay(this, b.self.tcpPort, release)
        try {
            withTimeout(12_000) {
                val aOnline = CompletableDeferred<Unit>()
                val bOnline = CompletableDeferred<Unit>()
                val aSessions = AtomicInteger()
                val bSessions = AtomicInteger()
                a.onPeerConnected = { aSessions.incrementAndGet(); aOnline.complete(Unit) }
                b.onPeerConnected = { bSessions.incrementAndGet(); bOnline.complete(Unit) }

                a.connect(address(b, toB.port))
                b.connect(address(a, toA.port))
                toA.accepted.await()
                toB.accepted.await()
                release.complete(Unit)
                aOnline.await()
                bOnline.await()
                select { toA.job.onJoin {}; toB.job.onJoin {} }
                val key = checkNotNull(a.sessionKeyFor(b.self.deviceId))
                assertArrayEquals(key, b.sessionKeyFor(a.self.deviceId))
                assertEquals(1, aSessions.get())
                assertEquals(1, bSessions.get())
                assertEquals(ConnectionState.AUTHENTICATED, peer(a, b).state)

                val bOffline = CompletableDeferred<Unit>()
                b.onPeerDisconnected = { bOffline.complete(Unit) }
                a.disconnect(b.self.deviceId)
                bOffline.await()
                a.observeEndpoint(address(b))
                b.observeEndpoint(address(a))
                assertFalse(a.isConnected(b.self.deviceId))
                assertFalse(b.isConnected(a.self.deviceId))
                assertTrue(peer(a, b).state in setOf(ConnectionState.DISCONNECTING, ConnectionState.DISCONNECTED))

                val aReconnected = CompletableDeferred<Unit>()
                val bReconnected = CompletableDeferred<Unit>()
                a.onPeerConnected = { aReconnected.complete(Unit) }
                b.onPeerConnected = { bReconnected.complete(Unit) }
                b.connect(address(a))
                aReconnected.await()
                bReconnected.await()
                assertFalse(key.contentEquals(a.sessionKeyFor(b.self.deviceId)))

                val bForgot = CompletableDeferred<Unit>()
                b.onPeerDisconnected = { bForgot.complete(Unit) }
                a.forget(b.self.deviceId)
                bForgot.await()
                a.observeEndpoint(address(b))
                assertEquals(ConnectionState.DISCOVERED, peer(a, b).state)
                assertFalse(first.isPaired(b.self.deviceId))
                assertFalse(second.isPaired(a.self.deviceId))
            }
        } finally {
            a.stop()
            b.stop()
            toA.close()
            toB.close()
            a.stop().join()
            b.stop().join()
        }
    }

    @Test fun heartbeatClosesBlackholedSocketRevokesVideoAndUsesFreshEndpoint() = runBlocking {
        val (first, second) = pairedStores()
        val a = ConduitNode(first, 0, false)
        val b = ConduitNode(second, 0, false)
        a.start()
        b.start()
        val relay = Relay(this, b.self.tcpPort, CompletableDeferred(Unit))
        try {
            withTimeout(40_000) {
                val aOnline = CompletableDeferred<Unit>()
                val bOnline = CompletableDeferred<Unit>()
                a.onPeerConnected = { aOnline.complete(Unit) }
                b.onPeerConnected = { bOnline.complete(Unit) }
                a.connect(address(b, relay.port))
                aOnline.await()
                bOnline.await()
                val video = checkNotNull(a.createVideoRequest(b.self.deviceId, VideoKind.WEBCAM))
                val offline = CompletableDeferred<Unit>()
                val recovered = CompletableDeferred<Unit>()
                a.onPeerDisconnected = { offline.complete(Unit) }
                a.onPeerConnected = { recovered.complete(Unit) }
                relay.blackhole = true
                offline.await()
                assertTrue(video.session.closed)
                assertFalse(a.isConnected(b.self.deviceId))
                assertEquals(ConnectionState.RECONNECTING, peer(a, b).state)
                a.observeEndpoint(address(b, ip = "127.0.0.2"))
                recovered.await()
                assertEquals("127.0.0.2", a.ipFor(b.self.deviceId))
                assertEquals(ConnectionState.AUTHENTICATED, peer(a, b).state)
            }
        } finally {
            a.stop()
            b.stop()
            relay.close()
            a.stop().join()
            b.stop().join()
        }
    }

    @Test fun heartbeatsBypassBlockedFeatureDispatchAndFilePacketsRemainOrdered() = runBlocking {
        val (first, second) = pairedStores()
        val a = ConduitNode(first, 0, false)
        val b = ConduitNode(second, 0, false)
        a.start()
        b.start()
        val release = CountDownLatch(1)
        try {
            withTimeout(24_000) {
                val aOnline = CompletableDeferred<Unit>()
                val bOnline = CompletableDeferred<Unit>()
                val blocked = CompletableDeferred<Unit>()
                val completed = CompletableDeferred<Unit>()
                val sequence = mutableListOf<Int>()
                a.onPeerConnected = { aOnline.complete(Unit) }
                b.onPeerConnected = { bOnline.complete(Unit) }
                b.onPacket = { _, packet, _ ->
                    when (packet.type) {
                        PacketType.FILE_OFFER -> {
                            blocked.complete(Unit)
                            release.await()
                        }
                        PacketType.FILE_CHUNK -> sequence.add(packet.getInt("seq"))
                        PacketType.FILE_COMPLETE -> completed.complete(Unit)
                    }
                }
                a.connect(address(b))
                aOnline.await()
                bOnline.await()
                val sender = checkNotNull(a.authenticatedSessionFor(b.self.deviceId))
                val receiver = checkNotNull(b.authenticatedSessionFor(a.self.deviceId))
                sender.sendAuthenticated(Packet.create(PacketType.FILE_OFFER))
                blocked.await()
                val data = "x".repeat(86 * 1024)
                val sends = (0 until 16).map { seq -> sender.enqueue(Packet.create(PacketType.FILE_CHUNK) {
                    put("seq", seq)
                    put("dataB64", data)
                }) } + sender.enqueue(Packet.create(PacketType.FILE_COMPLETE))
                for (send in sends) assertEquals(SendStatus.TRANSMITTED, send.await())
                while (sender.roundTripMs == null || receiver.roundTripMs == null) delay(20)

                assertFalse(completed.isCompleted)
                assertTrue(sender.isAuthenticated && receiver.isAuthenticated)
                val metrics = sender.sendQueueMetrics
                android.util.Log.i("ConduitQueueTest", "Loopback with blocked feature dispatch: " +
                    "RTT ${sender.roundTripMs}/${receiver.roundTripMs} ms, peak ${metrics.peakDepth} packets/" +
                    "${metrics.peakBytes} wire bytes, max queue wait ${metrics.maxWaitNanos / 1_000_000.0} ms")
                release.countDown()
                completed.await()
                assertEquals((0 until 16).toList(), sequence)
            }
        } finally {
            release.countDown()
            a.stop().join()
            b.stop().join()
        }
    }

    @Test fun protectsListenerFromHalfOpenSessionsAndCanBindAgainAfterShutdown() = runBlocking {
        val store = store("half-open")
        var port = 0
        repeat(3) {
            val node = ConduitNode(store, port, false)
            node.start()
            port = node.self.tcpPort
            val clients = mutableListOf<Socket>()
            try {
                repeat(ConnectionPolicy.PENDING_LIMIT) {
                    val socket = Socket("127.0.0.1", port).also { it.soTimeout = 3_000; clients.add(it) }
                    assertTrue(FrameCodec.readFrame(socket.getInputStream()) != null)
                }
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 3_000
                    assertClosed(socket)
                }
                withTimeout(3_000) { node.stop().join() }
                clients.forEach(::assertClosed)
            } finally {
                clients.forEach { it.close() }
                node.stop().join()
            }
        }
    }

    private fun assertClosed(socket: Socket) {
        try { assertEquals(-1, socket.getInputStream().read()) }
        catch (_: SocketException) { /* A reset also closes the connection. */ }
    }

    private fun store(id: String): AppStore {
        val alias = "conduit.lifecycle.test.${UUID.randomUUID()}"
        val directory = File(context.noBackupFilesDir, alias)
        check(directory.mkdir())
        fixtures.add(alias to directory)
        val fixture = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                context.getSharedPreferences(alias, mode)
        }
        check(fixture.getSharedPreferences("conduit", Context.MODE_PRIVATE).edit().putString("deviceId", id).commit())
        return AppStore(fixture, alias)
    }

    private fun pairedStores(): Pair<AppStore, AppStore> {
        val a = store("a-android-lifecycle")
        val b = store("b-android-lifecycle")
        a.loadIdentity()
        b.loadIdentity()
        fun pin(local: AppStore, remote: AppStore) {
            assertTrue(local.tryAddPaired(PairedDevice(remote.deviceId, remote.deviceName, DeviceType.ANDROID,
                remote.loadIdentity().publicKeyBase64)))
        }
        pin(a, b)
        pin(b, a)
        return a to b
    }

    private fun address(node: ConduitNode, port: Int = node.self.tcpPort, ip: String = "127.0.0.1") =
        DeviceInfo(node.self.deviceId, node.self.name, DeviceType.ANDROID, ipAddress = ip, tcpPort = port)

    private fun peer(node: ConduitNode, remote: ConduitNode) =
        node.knownDevices.single { it.deviceId == remote.self.deviceId }

    private class Relay(scope: CoroutineScope, private val destination: Int, private val release: CompletableDeferred<Unit>) {
        private val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        @Volatile private var downstream: Socket? = null
        @Volatile private var upstream: Socket? = null
        @Volatile var blackhole = false
        val port = listener.localPort
        val accepted = CompletableDeferred<Unit>()
        val job = scope.launch(Dispatchers.IO) {
            try {
                listener.accept().use { from ->
                    downstream = from
                    Socket("127.0.0.1", destination).use { to ->
                        upstream = to
                        accepted.complete(Unit)
                        release.await()
                        coroutineScope {
                            val left = async { pump(from, to) }
                            val right = async { pump(to, from) }
                            select { left.onAwait {}; right.onAwait {} }
                            from.close()
                            to.close()
                        }
                    }
                }
            } catch (_: IOException) { /* The test or session closed the relay. */ }
        }

        private fun pump(from: Socket, to: Socket) {
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                val data = ByteArray(4096)
                while (true) {
                    val count = input.read(data)
                    if (count < 0) return
                    if (!blackhole) output.write(data, 0, count)
                }
            } catch (_: IOException) { /* The other pump may have closed the relay. */ }
        }

        fun close() {
            listener.close()
            downstream?.close()
            upstream?.close()
            job.cancel()
        }
    }
}
