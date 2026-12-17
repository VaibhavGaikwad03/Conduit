package io.conduit.network

import io.conduit.protocol.Packet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.LinkedList

enum class SendStatus { ACCEPTED, TRANSMITTED, REJECTED, CANCELLED, FAILED, COALESCED }

/** Admission and the eventual local write outcome. Transmission doesn't acknowledge remote delivery. */
class PacketSend internal constructor(val admission: SendStatus, private val completion: Deferred<SendStatus>) {
    val isComplete: Boolean get() = completion.isCompleted
    suspend fun await(): SendStatus = completion.await()

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun onComplete(action: (SendStatus) -> Unit) {
        completion.invokeOnCompletion { cause ->
            action(if (cause == null) completion.getCompleted() else SendStatus.CANCELLED)
        }
    }

    internal companion object {
        fun ended(status: SendStatus) = PacketSend(status, CompletableDeferred(status))
    }
}

data class SendQueueMetrics(
    val depth: Int, val bytes: Int, val peakDepth: Int, val peakBytes: Int,
    val dropped: Long, val coalesced: Long, val failures: Long, val writesStarted: Long,
    val totalWaitNanos: Long, val maxWaitNanos: Long,
)

/** Owns serialized packets from admission through completion, including bounded producer waiters. */
internal class OutgoingPackets(private val nanoTime: () -> Long = System::nanoTime) {
    private class Lane(val capacity: Int, val byteCapacity: Int) {
        val ready = LinkedList<Entry>()
        val waiting = LinkedList<Entry>()
        var readyBytes = 0
        var waitingBytes = 0
    }

    internal class Entry(
        val data: ByteArray, val lane: Int, val key: String?, val enqueuedAt: Long, val starting: (() -> Unit)?,
    ) {
        val done = CompletableDeferred<SendStatus>()
        val bytes get() = data.size + SessionCipher.OVERHEAD + Int.SIZE_BYTES
        val receipt get() = PacketSend(SendStatus.ACCEPTED, done)
    }

    private val lanes = arrayOf(Lane(16, 256 * 1024), Lane(32, 256 * 1024),
        Lane(32, 1024 * 1024), Lane(16, 2 * 1024 * 1024))
    private val gate = Any()
    private val available = Channel<Unit>(Channel.CONFLATED)
    private var closed = false
    private var sealedForFarewell = false
    private var next = 0
    private var writing: Entry? = null
    private var depth = 0
    private var bytes = 0
    private var peakDepth = 0
    private var peakBytes = 0
    private var dropped = 0L
    private var coalesced = 0L
    private var failures = 0L
    private var writesStarted = 0L
    private var totalWait = 0L
    private var maxWait = 0L

    fun metrics() = synchronized(gate) {
        SendQueueMetrics(depth, bytes, peakDepth, peakBytes, dropped, coalesced, failures, writesStarted, totalWait, maxWait)
    }

    fun submit(packet: Packet, waitForSpace: Boolean = true, farewell: Boolean = false, starting: (() -> Unit)? = null): PacketSend =
        submitInternal(packet, waitForSpace, farewell, starting).first

    private fun submitInternal(
        packet: Packet, waitForSpace: Boolean, farewell: Boolean, starting: (() -> Unit)?,
    ): Pair<PacketSend, Entry?> {
        var cancelled = emptyList<Entry>()
        var replaced: Entry? = null
        val receipt = synchronized(gate) {
            if (closed || sealedForFarewell) return@synchronized PacketSend.ended(SendStatus.CANCELLED) to null
            if (farewell) {
                sealedForFarewell = true
                cancelled = clear()
            }
            submitLocked(packet, waitForSpace, starting) { replaced = it }
        }
        cancelled.forEach { it.done.complete(SendStatus.CANCELLED) }
        replaced?.done?.complete(SendStatus.COALESCED)
        if (receipt.first.admission == SendStatus.ACCEPTED) available.trySend(Unit)
        return receipt
    }

    private inline fun submitLocked(
        packet: Packet, waitForSpace: Boolean, noinline starting: (() -> Unit)?, replaced: (Entry) -> Unit,
    ): Pair<PacketSend, Entry?> {
        val json = packet.toJson()
        val key = PacketScheduling.replaceableKey(packet)
        // UTF-8 is never shorter than the number of UTF-16 code units here. Avoid an oversized byte array.
        if (json.length > PacketScheduling.MAX_OUTGOING_FRAME - SessionCipher.OVERHEAD) {
            return reject(key) to null
        }
        val data = json.toByteArray(Charsets.UTF_8)
        val index = PacketScheduling.priority(packet.type, data.size).ordinal
        val lane = lanes[index]
        val entry = Entry(data, index, key, nanoTime(), starting)
        if (data.size > PacketScheduling.MAX_OUTGOING_FRAME - SessionCipher.OVERHEAD || entry.bytes > lane.byteCapacity) {
            return reject(key) to null
        }

        // Only replace a tail. An input press/release between two moves is an ordering barrier.
        val list = if (lane.waiting.isEmpty()) lane.ready else lane.waiting
        val tail = list.peekLast()
        val writing = writing?.takeIf { it.lane == index }
        val listBytes = if (list === lane.ready) lane.readyBytes + (writing?.bytes ?: 0) else lane.waitingBytes
        if (key != null && tail?.key == key && listBytes - tail.bytes + entry.bytes <= lane.byteCapacity) {
            list.removeLast()
            list.addLast(entry)
            if (list === lane.ready) lane.readyBytes += entry.bytes - tail.bytes
            else lane.waitingBytes += entry.bytes - tail.bytes
            release(tail)
            account(entry)
            coalesced++
            replaced(tail)
            return entry.receipt to entry
        }

        val ready = lane.waiting.isEmpty() && lane.ready.size + (if (writing == null) 0 else 1) < lane.capacity &&
            lane.readyBytes + (writing?.bytes ?: 0) + entry.bytes <= lane.byteCapacity
        if (!ready && (!waitForSpace || lane.waiting.size >= WAITING_SLOTS || lane.waitingBytes + entry.bytes > lane.byteCapacity)) {
            return reject(key) to null
        }
        if (ready) {
            lane.ready.addLast(entry)
            lane.readyBytes += entry.bytes
        } else {
            lane.waiting.addLast(entry)
            lane.waitingBytes += entry.bytes
        }
        account(entry)
        return entry.receipt to entry
    }

    suspend fun send(packet: Packet): SendStatus {
        currentCoroutineContext().ensureActive()
        val (receipt, entry) = submitInternal(packet, true, false, null)
        try {
            return receipt.await()
        } catch (e: CancellationException) {
            if (entry != null) cancel(entry)
            // The session writer owns an in-flight frame even when the producer stops waiting.
            throw e
        }
    }

    private fun reject(key: String?): PacketSend {
        if (key != null) dropped++
        failures++
        return PacketSend.ended(SendStatus.REJECTED)
    }

    private fun cancel(entry: Entry) {
        synchronized(gate) {
            val lane = lanes[entry.lane]
            when {
                lane.ready.remove(entry) -> lane.readyBytes -= entry.bytes
                lane.waiting.remove(entry) -> lane.waitingBytes -= entry.bytes
                else -> return
            }
            release(entry)
            promote(entry.lane)
        }
        available.trySend(Unit)
        entry.done.complete(SendStatus.CANCELLED)
    }

    private fun promote(index: Int) {
        val lane = lanes[index]
        val writing = writing?.takeIf { it.lane == index }
        while (lane.ready.size + (if (writing == null) 0 else 1) < lane.capacity) {
            val entry = lane.waiting.peekFirst() ?: break
            if (lane.readyBytes + (writing?.bytes ?: 0) + entry.bytes > lane.byteCapacity) break
            lane.waiting.removeFirst()
            lane.waitingBytes -= entry.bytes
            lane.ready.addLast(entry)
            lane.readyBytes += entry.bytes
        }
    }

    suspend fun take(): Entry? {
        while (true) {
            synchronized(gate) {
                if (closed) return null
                for (i in SCHEDULE.indices) {
                    val index = (next + i) % SCHEDULE.size
                    val lane = lanes[SCHEDULE[index]]
                    val entry = lane.ready.pollFirst() ?: continue
                    next = (index + 1) % SCHEDULE.size
                    lane.readyBytes -= entry.bytes
                    writing = entry
                    val elapsed = nanoTime() - entry.enqueuedAt
                    totalWait += elapsed
                    maxWait = maxOf(maxWait, elapsed)
                    writesStarted++
                    return entry
                }
            }
            available.receive()
        }
    }

    fun complete(entry: Entry, status: SendStatus) {
        synchronized(gate) {
            writing = null
            release(entry)
            if (status == SendStatus.FAILED) failures++
            promote(entry.lane)
        }
        entry.done.complete(status)
    }

    fun close() {
        val cancelled = synchronized(gate) {
            if (closed) return
            closed = true
            clear()
        }
        available.trySend(Unit)
        cancelled.forEach { it.done.complete(SendStatus.CANCELLED) }
    }

    private fun clear(): List<Entry> = buildList {
        for (lane in lanes) {
            while (lane.ready.isNotEmpty()) {
                val entry = lane.ready.removeFirst()
                lane.readyBytes -= entry.bytes
                release(entry)
                add(entry)
            }
            while (lane.waiting.isNotEmpty()) {
                val entry = lane.waiting.removeFirst()
                lane.waitingBytes -= entry.bytes
                release(entry)
                add(entry)
            }
        }
    }

    private fun release(entry: Entry) { depth--; bytes -= entry.bytes }

    private fun account(entry: Entry) {
        depth++
        bytes += entry.bytes
        peakDepth = maxOf(peakDepth, depth)
        peakBytes = maxOf(peakBytes, bytes)
    }

    private companion object {
        const val WAITING_SLOTS = 4
        val SCHEDULE = intArrayOf(0, 1, 0, 2, 0, 1, 0, 3, 0, 1, 0, 2, 0, 1, 0)
    }
}
