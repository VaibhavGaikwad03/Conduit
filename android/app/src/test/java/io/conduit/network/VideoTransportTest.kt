package io.conduit.network

import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class VideoTransportTest {
    @Test(timeout = 10_000)
    fun allKindsSurviveSilentAndWrongSessionCandidatesAndCloseWithSession() {
        for (kind in VideoKind.entries) {
            val live = session()
            val receiver = checkNotNull(live.create(kind))
            ServerSocket(0, 8, loopback).use { server ->
                val accepting = CompletableFuture.supplyAsync { VideoTransport.accept(server, receiver) }
                val port = server.localPort
                Socket(server.inetAddress, port).use {
                    val wrongId = receiver.id.clone().apply { this[15] = (this[15].toInt() xor 1).toByte() }
                    assertThrows(IOException::class.java) {
                        VideoTransport.connect("127.0.0.1", port, VideoRequest(session(), kind, wrongId, sending = true))
                    }
                    val otherPeer = VideoSession(root.reversedArray(), "other-paired-peer")
                    val wrong = VideoRequest(otherPeer, kind, receiver.id, sending = true)
                    assertThrows(IOException::class.java) { VideoTransport.connect("127.0.0.1", port, wrong) }
                    val sender = VideoRequest(session(), kind, receiver.id, sending = true)
                    VideoTransport.connect("127.0.0.1", port, sender).use { outgoing ->
                        accepting.get(3, TimeUnit.SECONDS).use { incoming ->
                            outgoing.writeFrame(ByteBuffer.allocateDirect(frame.size).apply { put(frame); flip() })
                            incoming.readFrame { data, size -> assertArrayEquals(frame, data.copyOf(size)) }
                            assertThrows(IOException::class.java) {
                                VideoTransport.connect("127.0.0.1", port, sender)
                            }
                            live.close()
                            assertThrows(IOException::class.java) {
                                incoming.readFrame { _, _ -> error("Frame after revocation") }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000)
    fun goldenFrameDecodesAndReplayTamperingAndOversizeFailClosed() {
        for (fault in listOf("replay", "tamper", "oversize")) {
            val request = VideoRequest(session(), VideoKind.DESKTOP, id, sending = false)
            ServerSocket(0, 8, loopback).use { server ->
                val accepting = CompletableFuture.supplyAsync { VideoTransport.accept(server, request) }
                Socket(server.inetAddress, server.localPort).use { client ->
                    client.soTimeout = 3000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    val transcript = id + bytes(32) + ByteArray(32)
                    output.write(transcript, 0, 48)
                    input.readFully(transcript, 48, 32)
                    output.write(VideoTransport.proof(request, transcript, sender = true))
                    val ack = ByteArray(32).also(input::readFully)
                    assertArrayEquals(VideoTransport.proof(request, transcript, sender = false), ack)
                    accepting.get(3, TimeUnit.SECONDS).use { incoming ->
                        when (fault) {
                            "replay" -> {
                                output.write(record)
                                incoming.readFrame { data, size -> assertArrayEquals(frame, data.copyOf(size)) }
                                output.write(record)
                                assertThrows(GeneralSecurityException::class.java) {
                                    incoming.readFrame { _, _ -> error("Replayed frame reached decoder") }
                                }
                            }
                            "tamper" -> {
                                output.write(record.copyOf().apply { this[4] = (this[4].toInt() xor 1).toByte() })
                                assertThrows(GeneralSecurityException::class.java) {
                                    incoming.readFrame { _, _ -> error("Modified frame reached decoder") }
                                }
                            }
                            else -> {
                                output.write(decode("00800001"))
                                assertThrows(IOException::class.java) {
                                    incoming.readFrame { _, _ -> error("Oversized frame reached decoder") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun crossPlatformProofVectorsBindRoleKindAndStreamId() {
        val transcript = bytes(80)
        val request = VideoRequest(session(), VideoKind.DESKTOP, id, sending = false)
        val sender = VideoTransport.proof(request, transcript, sender = true)
        assertArrayEquals(decode("8b2ccee1423d4a644af89d470e2ec327427478bf5a6ead216298b56960061c89"), sender)
        assertArrayEquals(decode("6247b9e34dd4bbb03028f52a3b3d4385e6378ea05ba35bf30deb6cf68ad77c65"),
            VideoTransport.proof(request, transcript, sender = false))
        val otherKind = VideoRequest(request.session, VideoKind.SCREEN, id, sending = false)
        val otherId = VideoRequest(request.session, VideoKind.DESKTOP, bytes(16), sending = false)
        assertFalse(sender.contentEquals(VideoTransport.proof(otherKind, transcript, sender = true)))
        assertFalse(sender.contentEquals(VideoTransport.proof(otherId, transcript, sender = true)))
    }

    @Test
    fun rejectsExpiredDuplicateAndRevokedRequests() {
        val session = session()
        val start = Packet.create(PacketType.DESKTOP_START) { put("streamId", "00000000000000010203040506070809") }
        val accepted = checkNotNull(session.accept(VideoKind.DESKTOP, start))
        assertNull(session.accept(VideoKind.DESKTOP, start))
        assertNull(session.accept(VideoKind.DESKTOP, Packet.create(PacketType.DESKTOP_START) { put("streamId", 7) }))
        assertFalse(accepted.matches(session(), start))
        var now = 0L
        val expired = VideoRequest(session, VideoKind.DESKTOP, id, sending = true) { now }
        now = TimeUnit.SECONDS.toNanos(60)
        assertFalse(expired.claim())
        session.close()
        assertFalse(accepted.claim())
        assertNull(session.create(VideoKind.WEBCAM))
        assertEquals("00000000000000010203040506070809", accepted.streamId)
    }

    private fun session() = VideoSession(root, "fixture-peer")

    companion object {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private fun bytes(size: Int) = ByteArray(size) { it.toByte() }
        private fun decode(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        private val root = bytes(32)
        private val id = decode("00000000000000010203040506070809")
        private val frame = decode("000000016580")
        private val record = decode("00000006663f4281762c2cdb1f676782252bf52dfc53d825cc07")
    }
}
