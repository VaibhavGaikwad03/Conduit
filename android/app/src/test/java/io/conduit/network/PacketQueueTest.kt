package io.conduit.network

import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.stream.IntStream

class PacketQueueTest {
    @Test fun concurrentFloodBoundsCountAndBytesAndReleasesAcceptedSends() = runBlocking {
        val countQueue = OutgoingPackets()
        val tiny = Packet.create(PacketType.FILE_CHUNK)
        val countResults = ConcurrentLinkedQueue<PacketSend>()
        IntStream.range(0, 256).parallel().forEach { countResults.add(countQueue.submit(tiny)) }
        assertEquals(20, countResults.count { it.admission == SendStatus.ACCEPTED })
        assertEquals(20, countQueue.metrics().peakDepth)

        val byteQueue = OutgoingPackets()
        val data = "x".repeat(600 * 1024)
        val big = Packet.create(PacketType.FILE_CHUNK) { put("data", data) }
        val byteResults = ConcurrentLinkedQueue<PacketSend>()
        IntStream.range(0, 48).parallel().forEach { byteResults.add(byteQueue.submit(big)) }
        val held = byteQueue.metrics()
        assertEquals(6, held.depth)
        assertEquals(6, byteResults.count { it.admission == SendStatus.ACCEPTED })
        assertTrue(held.peakBytes in (6 * data.length)..(4 * 1024 * 1024))
        assertEquals(42L, held.failures)
        val oversized = Packet.create(PacketType.FILE_CHUNK) { put("data", "x".repeat(1024 * 1024)) }
        assertEquals(SendStatus.REJECTED, byteQueue.submit(oversized).admission)
        println("Blocked queue flood: ${held.peakDepth} accepted large packets, ${held.peakBytes} wire bytes retained, ${held.failures} rejected.")

        for ((queue, results) in listOf(countQueue to countResults, byteQueue to byteResults)) {
            queue.close()
            assertEquals(0, queue.metrics().bytes)
            withTimeout(2_000) {
                for (result in results) {
                    val expected = if (result.admission == SendStatus.ACCEPTED) SendStatus.CANCELLED else SendStatus.REJECTED
                    assertEquals(expected, result.await())
                }
            }
        }
        assertEquals(0, OutgoingPackets().metrics().depth)
        assertEquals(SendStatus.CANCELLED, countQueue.submit(tiny).admission)
    }

    @Test fun weightedSchedulingKeepsFileAndInputOrderAndAllLanesProgress() = runBlocking {
        var now = 0L
        val queue = OutgoingPackets { now }
        val fileTypes = listOf(PacketType.FILE_OFFER, PacketType.FILE_CHUNK, PacketType.FILE_COMPLETE)
        fileTypes.forEach { queue.submit(Packet.create(it)) }
        val inputActions = listOf("down", "move", "up")
        inputActions.forEach { queue.submit(input(it)) }
        repeat(8) { queue.submit(Packet.create(PacketType.PING)) }
        queue.submit(Packet.create(PacketType.NOTIFICATION))
        queue.submit(Packet.create(PacketType.CLIPBOARD))

        now = 10_000_000
        val read = drain(queue)
        assertEquals(PacketType.PING, read[0].type)
        assertEquals(PacketType.PC_INPUT, read[1].type)
        assertEquals(PacketType.FILE_OFFER, read[7].type)
        assertEquals(inputActions, read.filter { it.type == PacketType.PC_INPUT }.map { it.getString("action") })
        assertEquals(fileTypes, read.filter { PacketScheduling.priority(it.type, 0) == PacketPriority.BULK }.map { it.type })
        assertEquals(10_000_000L, queue.metrics().maxWaitNanos)
        assertEquals(160_000_000L, queue.metrics().totalWaitNanos)
    }

    @Test fun coalescingReplacesSnapshotsAndAdjacentAbsoluteMovesWithInputBarriers() = runBlocking {
        val queue = OutgoingPackets()
        val battery = queue.submit(Packet.create(PacketType.BATTERY) { put("level", 20) })
        queue.submit(Packet.create(PacketType.BATTERY) { put("level", 80) })
        queue.submit(input("down"))
        val replaced = queue.submit(input("moveabs", 1))
        val kept = queue.submit(input("moveabs", 2))
        queue.submit(input("up"))
        queue.submit(input("moveabs", 3))
        queue.submit(input("move", 4))
        queue.submit(input("move", -2))
        assertEquals(SendStatus.COALESCED, battery.await())
        assertEquals(SendStatus.COALESCED, replaced.await())
        assertFalse(kept.isComplete)

        val read = drain(queue)
        assertEquals(listOf(0, 2, 0, 3, 4, -2), read.filter { it.type == PacketType.PC_INPUT }.map { it.getInt("value") })
        assertEquals(80, read.single { it.type == PacketType.BATTERY }.getInt("level"))
        assertEquals(SendStatus.TRANSMITTED, kept.await())
        assertEquals(2L, queue.metrics().coalesced)
    }

    @Test fun waitingProducerCanCancelAndLaterReliablePacketsRemainOrdered() = runBlocking {
        val queue = OutgoingPackets()
        fun chunk(seq: Int) = Packet.create(PacketType.FILE_CHUNK) { put("seq", seq) }
        repeat(16) { queue.submit(chunk(it)) }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { queue.send(chunk(16)) }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { queue.send(chunk(17)) }
        assertEquals(18, queue.metrics().depth)
        assertFalse(waiting.isCompleted)
        cancelled.cancel()
        cancelled.join()
        withTimeout(2_000) {
            repeat(17) { index ->
                val entry = checkNotNull(queue.take())
                assertEquals(if (index == 16) 17 else index, Packet.fromJson(entry.data.toString(Charsets.UTF_8)).getInt("seq"))
                queue.complete(entry, if (index == 16) SendStatus.FAILED else SendStatus.TRANSMITTED)
            }
            assertEquals(SendStatus.FAILED, waiting.await())
        }
        assertEquals(1L, queue.metrics().failures)
        assertEquals(0, queue.metrics().bytes)
    }

    @Test fun invalidLengthsAreRejectedFromTheHeaderAlone() {
        for (declared in intArrayOf(0, 65537, -1)) {
            val stream = ByteArrayInputStream(ByteBuffer.allocate(4).putInt(declared).array())
            assertThrows(IOException::class.java) { FrameCodec.readFrame(stream, 65536, 29) }
            assertEquals(0, stream.available())
        }
    }

    private fun input(action: String, value: Int = 0) = Packet.create(PacketType.PC_INPUT) {
        put("action", action)
        put("value", value)
    }

    private suspend fun drain(queue: OutgoingPackets): List<Packet> = withTimeout(2_000) {
        val packets = mutableListOf<Packet>()
        while (queue.metrics().depth > 0) {
            val entry = checkNotNull(queue.take())
            packets.add(Packet.fromJson(entry.data.toString(Charsets.UTF_8)))
            queue.complete(entry, SendStatus.TRANSMITTED)
        }
        packets
    }
}
