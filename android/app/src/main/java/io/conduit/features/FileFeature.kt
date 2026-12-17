package io.conduit.features

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import io.conduit.logging.ConduitLog
import io.conduit.network.ConduitNode
import io.conduit.network.PeerConnection
import io.conduit.network.SendStatus
import io.conduit.protocol.Packet
import io.conduit.protocol.PacketType
import io.conduit.runtime.ConduitRuntime
import io.conduit.runtime.TransferUi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

class FileFeature(
    private val context: Context,
    private val node: ConduitNode,
    private val limits: FileTransferLimits = FileTransferLimits(),
) {
    private val log = ConduitLog.tag("FileTransfer")
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val stream = FileStreamFeature(node, this)
    private val sendAttempts = Semaphore(limits.concurrent)
    private val gate = Any()
    private data class Key(val session: PeerConnection, val id: String, val sending: Boolean)
    private val active = mutableMapOf<Key, Transfer>()
    private val seen = WeakHashMap<PeerConnection, MutableSet<String>>()
    private var reserved = 0L
    private var stopped = false
    private val random = SecureRandom()

    internal class Transfer(
        val session: PeerConnection,
        val id: String,
        val name: String,
        val size: Long,
        val sending: Boolean,
        val raw: Boolean,
        timeout: Long,
    ) {
        val uiId = newId()
        val accepted = CompletableDeferred<Unit>()
        val result = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val integrity = FileIntegrity(size)
        var state = TransferState.OFFERED
        val terminal get() = state in terminalStates
        var pending = !sending
        var worker = sending
        var announced = false
        var block = 0
        var lastPercent = -1
        var transferred = 0L
        var grant: ByteArray? = null
        var digest: ByteArray? = null
        var destination: FileDestination? = null
        var deadline = now() + timeout
        var watchdog: Job? = null
        var sendingJob: Job? = null
        var sessionClose: DisposableHandle? = null
    }

    fun start() = stream.start()

    fun stop() {
        val snapshot = synchronized(gate) {
            stopped = true
            active.values.toList()
        }
        stream.stop()
        snapshot.forEach { end(it, TransferState.CANCELLED, "Service stopped") }
        scope.cancel()
        snapshot.forEach { ConduitRuntime.removeTransfer(it.uiId) }
    }

    fun sendFile(deviceId: String, uri: Uri) {
        sendFile(node.authenticatedSessionFor(deviceId), uri)
    }

    internal fun sendFile(session: PeerConnection?, uri: Uri): Job {
        if (!sendAttempts.tryAcquire()) {
            ConduitRuntime.lastEvent.value = "Transfer capacity reached"
            return Job().apply { complete() }
        }
        return scope.launch {
            var transfer: Transfer? = null
            var name = "File"
            try {
                if (session?.isAuthenticated != true) throw IOException("Peer is disconnected")
                if (!session.supportsVerifiedFiles) throw IOException("Update the peer to enable verified file transfers")
                val source = describe(uri)
                name = source.first
                val size = source.second
                if (!FileTransferPolicy.safeName(name)) throw IOException("Unsafe filename")
                if (size !in 0..limits.fileBytes) throw IOException("File size is unknown or exceeds the size limit")
                val raw = size >= FileTransferPolicy.STREAM_THRESHOLD
                if (raw && session.remoteAddress == null) throw IOException("Peer address unavailable")
                val t = reserve(session, newId(), name, size, true, raw)
                transfer = t
                val job = currentCoroutineContext()[Job]
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Could not open file")
                val closeInput = t.ended.invokeOnCompletion { runCatching { input.close() } }
                try {
                    input.use {
                        val offer = synchronized(t) {
                            checkLive(t)
                            t.sendingJob = job
                            t.announced = true
                            // Submit while holding ownership so a cancellation cannot overtake the offer.
                            session.enqueue(message(PacketType.FILE_OFFER, t.id) {
                                put("name", name); put("size", size); put("stream", raw)
                            })
                        }
                        if (offer.await() != SendStatus.TRANSMITTED) throw IOException("File offer send failed")
                        t.accepted.await()
                        synchronized(t) {
                            checkLive(t)
                            transition(t, TransferState.TRANSFERRING)
                        }
                        if (raw) stream.send(t, input) else sendChunks(t, input)
                        t.result.await()
                    }
                } finally { closeInput.dispose() }
            } catch (e: Exception) {
                transfer?.let { fail(it, e) } ?: reportFailure(name, e.message ?: "Could not open file")
            } finally {
                transfer?.let { finishWorker(it) }
            }
        }.also { job -> job.invokeOnCompletion { sendAttempts.release() } }
    }

    private suspend fun sendChunks(t: Transfer, source: InputStream) {
        val buffer = ByteArray(t.block)
        var remaining = t.size
        while (remaining > 0) {
            val count = minOf(buffer.size.toLong(), remaining).toInt()
            readSource(source, buffer, count)
            val seq = recordSent(t, buffer, count)
            val encoded = Base64.getEncoder().encodeToString(if (count == buffer.size) buffer else buffer.copyOf(count))
            t.session.sendAuthenticated(message(PacketType.FILE_CHUNK, t.id) {
                put("seq", seq); put("dataB64", encoded)
            })
            remaining -= count
        }
        if (source.read() != -1) throw FileIntegrityError("Source size changed")
        val digest = markSent(t)
        t.session.sendAuthenticated(message(PacketType.FILE_COMPLETE, t.id) {
            put("size", t.size); put("chunks", t.integrity.sequence); put("sha256", FileTransferPolicy.hex(digest))
        })
    }

    internal fun recordSent(t: Transfer, data: ByteArray, count: Int): Long = synchronized(t) {
        checkLive(t)
        val seq = t.integrity.sequence
        t.integrity.add(seq, data, count)
        updateProgress(t)
        seq
    }

    internal fun markSent(t: Transfer): ByteArray = synchronized(t) {
        checkLive(t)
        t.integrity.finish(t.size).also {
            t.digest = it
            transition(t, TransferState.VERIFYING)
        }
    }

    internal fun handle(packet: Packet, session: PeerConnection) {
        if (!session.isAuthenticated || !session.supportsVerifiedFiles) return
        val id = FileTransferPolicy.text(packet, "transferId") ?: return
        if (!FileTransferPolicy.isHex(id, 32)) return
        if (packet.type == PacketType.FILE_OFFER) {
            receiveOffer(packet, session, id)
            return
        }

        val sending = when (packet.type) {
            PacketType.FILE_ACCEPT, PacketType.FILE_RESULT -> true
            PacketType.FILE_CANCEL -> !(FileTransferPolicy.flag(packet, "sending") ?: return)
            else -> false
        }
        val t = find(session, id, sending) ?: return
        try {
            synchronized(t) {
                if (t.terminal) return
                checkLive(t)
                when (packet.type) {
                    PacketType.FILE_ACCEPT -> {
                        val grant = FileTransferPolicy.text(packet, "grant")
                        val block = FileTransferPolicy.number(packet, "blockBytes")
                        val max = if (t.raw) FileTransferPolicy.MAX_BLOCK else FileTransferPolicy.MAX_CHUNK
                        if (t.state != TransferState.OFFERED || !FileTransferPolicy.isHex(grant, 64) ||
                            block !in 1024L..max.toLong()) throw FileIntegrityError("Invalid transfer acceptance")
                        t.grant = FileTransferPolicy.unhex(grant!!)
                        t.block = minOf(block.toInt(), if (t.raw) limits.blockBytes else limits.chunkBytes)
                        transition(t, TransferState.ACCEPTED)
                        t.accepted.complete(Unit)
                    }
                    PacketType.FILE_RESULT -> {
                        val ok = FileTransferPolicy.flag(packet, "ok")
                        if (ok == false) end(t, TransferState.FAILED, peerFailure(FileTransferPolicy.text(packet, "reason")))
                        else if (ok == true && t.state == TransferState.VERIFYING &&
                            FileTransferPolicy.number(packet, "size") == t.size &&
                            FileTransferPolicy.text(packet, "sha256") == FileTransferPolicy.hex(t.digest!!))
                            end(t, TransferState.COMPLETED)
                        else throw FileIntegrityError("Invalid receiver acknowledgement")
                    }
                    PacketType.FILE_CANCEL -> {
                        val failed = FileTransferPolicy.flag(packet, "failed") ?: return
                        end(t, if (failed) TransferState.FAILED else TransferState.CANCELLED,
                            if (failed) "Peer could not complete the transfer" else "Cancelled by peer")
                    }
                    PacketType.FILE_CHUNK -> {
                        if (t.raw) throw FileIntegrityError("Unexpected control-channel chunk")
                        val data = FileTransferPolicy.decodeChunk(FileTransferPolicy.text(packet, "dataB64"), t.block)
                        receiveBytes(t, FileTransferPolicy.number(packet, "seq"), data, data.size)
                    }
                    PacketType.FILE_COMPLETE -> {
                        val digest = FileTransferPolicy.text(packet, "sha256")
                        if (t.raw || !FileTransferPolicy.isHex(digest, 64))
                            throw FileIntegrityError("Invalid file checksum")
                        queueVerification(t, FileTransferPolicy.number(packet, "size"), FileTransferPolicy.unhex(digest!!),
                            FileTransferPolicy.number(packet, "chunks"))
                    }
                }
            }
        } catch (e: Exception) { fail(t, e) }
    }

    private fun receiveOffer(packet: Packet, session: PeerConnection, id: String) {
        synchronized(gate) {
            val ids = seen.getOrPut(session) { mutableSetOf() }
            if (id in ids) return
            if (ids.size >= limits.offersPerSession) {
                notify(session, resultMessage(id, false, "offer-limit"))
                return
            }
            ids.add(id)
        }

        var t: Transfer? = null
        var reason = "invalid-offer"
        try {
            val name = FileTransferPolicy.text(packet, "name")
            val size = FileTransferPolicy.number(packet, "size")
            val raw = FileTransferPolicy.flag(packet, "stream") ?: throw FileIntegrityError("Missing file transport")
            if (!FileTransferPolicy.safeName(name) || size !in 0..limits.fileBytes ||
                (!raw && size >= FileTransferPolicy.STREAM_THRESHOLD)) throw FileIntegrityError("Invalid file offer")
            reason = "stream-unavailable"
            if (raw && !stream.listening) throw IOException("File listener unavailable")
            reason = "busy"
            t = reserve(session, id, name!!, size, false, raw)
            synchronized(t) {
                checkLive(t)
                reason = "storage"
                t.destination = FileDestination.create(context, t.uiId)
                t.grant = ByteArray(32).also(random::nextBytes)
                t.block = if (raw) limits.blockBytes else limits.chunkBytes
                transition(t, TransferState.ACCEPTED)
                val accepted = message(PacketType.FILE_ACCEPT, t.id) {
                    put("grant", FileTransferPolicy.hex(t.grant!!)); put("blockBytes", t.block)
                }
                t.session.enqueue(accepted).onComplete { status ->
                    if (status != SendStatus.TRANSMITTED)
                        scope.launch { fail(t, IOException("File acceptance send failed")) }
                }
            }
        } catch (e: Exception) {
            if (errorCode(e) == "disk-space") reason = "disk-space"
            if (t == null || end(t, TransferState.FAILED, peerFailure(reason)))
                notify(session, resultMessage(id, false, reason))
        }
    }

    private class DiskSpaceError : IOException()

    private fun reserve(session: PeerConnection, id: String, name: String, size: Long, sending: Boolean, raw: Boolean): Transfer {
        val t = synchronized(gate) {
            if (stopped || !session.isAuthenticated) throw IOException("Peer is disconnected")
            if (active.size >= limits.concurrent || (active.size + 1L) * limits.bufferCost > limits.bufferBytes ||
                (!sending && active.values.count { it.pending } >= limits.pendingOffers))
                throw IOException("Transfer capacity reached")
            if (!sending && !FileTransferPolicy.hasSpace(FileDestination.available(context), reserved, size, limits.freeSpaceReserve))
                throw DiskSpaceError()
            Transfer(session, id, name, size, sending, raw, limits.idleTimeoutMs).also {
                active[Key(session, id, sending)] = it
                if (!sending) reserved += size
            }
        }
        synchronized(t) {
            if (!t.terminal) {
                report(t)
                t.sessionClose = session.closed.invokeOnCompletion {
                    scope.launch { end(t, TransferState.FAILED, "Connection ended") }
                }
                t.watchdog = scope.launch { watch(t) }
            }
        }
        return t
    }

    private suspend fun watch(t: Transfer) {
        while (true) {
            val wait = synchronized(t) {
                if (t.terminal) return
                val remaining = t.deadline - now()
                if (remaining <= 0) {
                    if (end(t, TransferState.FAILED, "Transfer timed out")) {
                        if (t.sending && t.announced) notify(t.session, cancelMessage(t, true))
                        if (!t.sending) notify(t.session, resultMessage(t.id, false, "timeout"))
                    }
                    return
                }
                remaining
            }
            delay(wait)
        }
    }

    internal fun find(session: PeerConnection, id: String, sending: Boolean): Transfer? =
        synchronized(gate) { active[Key(session, id, sending)] }

    internal fun streamGrant(t: Transfer): ByteArray? = synchronized(t) {
        t.grant?.takeIf { t.raw && t.state == TransferState.ACCEPTED && t.session.isAuthenticated && now() < t.deadline }
    }

    internal fun claimStream(t: Transfer): Boolean = synchronized(t) {
        if (!t.raw || t.state != TransferState.ACCEPTED || !t.session.isAuthenticated || now() >= t.deadline) return false
        t.worker = true
        startReceiving(t)
        true
    }

    internal fun receiveBytes(t: Transfer, seq: Long, data: ByteArray, count: Int) = synchronized(t) {
        checkLive(t)
        if (t.state == TransferState.ACCEPTED && !t.raw) startReceiving(t)
        if (t.state != TransferState.TRANSFERRING || count > t.block) throw FileIntegrityError("Unexpected file chunk")
        t.integrity.add(seq, data, count)
        t.destination!!.output.write(data, 0, count)
        updateProgress(t)
    }

    private fun queueVerification(t: Transfer, count: Long, digest: ByteArray, chunks: Long) {
        if (t.state == TransferState.ACCEPTED) startReceiving(t)
        if (t.state != TransferState.TRANSFERRING) throw FileIntegrityError("Unexpected file completion")
        t.worker = true
        transition(t, TransferState.VERIFYING)
        scope.launch {
            try { verifyAndSave(t, count, digest, chunks) }
            catch (e: Exception) { fail(t, e) }
        }.invokeOnCompletion { finishWorker(t) }
    }

    internal fun verifyAndSave(t: Transfer, count: Long, digest: ByteArray, chunks: Long? = null) {
        val published = synchronized(t) {
            checkLive(t)
            if (t.raw && t.state == TransferState.TRANSFERRING) transition(t, TransferState.VERIFYING)
            if (t.state != TransferState.VERIFYING) throw FileIntegrityError("Unexpected file completion")
            t.integrity.verify(count, digest, chunks)
            val destination = t.destination!!
            destination.output.fd.sync()
            checkLive(t)
            destination.publish(t.name).also {
                t.destination = null
                end(t, TransferState.COMPLETED)
            }
        }
        notify(t.session, resultMessage(t.id, true, size = count, digest = digest), waitForSpace = true)
        ConduitRuntime.lastEvent.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            "Saved ${t.name} to Downloads" else "Saved ${t.name} in Conduit"
        notifyReceived(t.name, published)
    }

    fun cancel(uiId: String) {
        scope.launch {
            val t = synchronized(gate) { active.values.firstOrNull { it.uiId == uiId } } ?: return@launch
            if (end(t, TransferState.CANCELLED, "Cancelled locally") && (t.announced || !t.sending))
                notify(t.session, cancelMessage(t, false), waitForSpace = true)
        }
    }

    internal fun fail(t: Transfer, error: Exception) {
        val code = errorCode(error)
        val reason = when {
            !t.session.isAuthenticated -> "Connection ended"
            now() >= t.deadline -> "Transfer timed out"
            error is FileIntegrityError -> error.message
            code == "disk-space" -> "Not enough disk space"
            code == "integrity" -> "File data was incomplete or corrupt"
            else -> "File I/O or network failure"
        }
        if (!end(t, TransferState.FAILED, reason)) return
        if (t.sending) {
            if (t.announced) notify(t.session, cancelMessage(t, true))
        } else notify(t.session, resultMessage(t.id, false, code))
    }

    private fun errorCode(error: Exception): String = when {
        error is DiskSpaceError || (error.cause as? ErrnoException)?.errno == OsConstants.ENOSPC -> "disk-space"
        error is FileIntegrityError || error is EOFException || error is GeneralSecurityException -> "integrity"
        else -> "storage"
    }

    private fun end(t: Transfer, state: TransferState, reason: String? = null): Boolean = synchronized(t) {
        if (t.terminal) return false
        t.state = state
        t.sessionClose?.dispose()
        t.watchdog?.cancel()
        t.ended.complete(Unit)
        if (state == TransferState.COMPLETED && t.sending) t.result.complete(Unit)
        else if (state != TransferState.COMPLETED) {
            t.accepted.cancel()
            t.result.cancel()
            t.sendingJob?.cancel()
        }
        runCatching { t.destination?.discard() }.onFailure { log.w("Partial file cleanup failed (${it.javaClass.simpleName})") }
        t.destination = null
        report(t, reason)
        if (!t.worker) release(t)
        scope.launch { delay(4000); ConduitRuntime.removeTransfer(t.uiId) }
        true
    }

    internal fun finishWorker(t: Transfer) = synchronized(t) {
        t.worker = false
        if (t.terminal) release(t)
    }

    private fun release(t: Transfer) = synchronized(gate) {
        if (active.remove(Key(t.session, t.id, t.sending), t) && !t.sending) reserved -= t.size
    }

    private fun startReceiving(t: Transfer) {
        synchronized(gate) { t.pending = false }
        transition(t, TransferState.TRANSFERRING)
    }

    private fun checkLive(t: Transfer) {
        if (t.terminal || !t.session.isAuthenticated || now() >= t.deadline) throw IOException("Transfer session ended")
    }

    private fun transition(t: Transfer, state: TransferState) {
        t.state = state
        t.deadline = now() + limits.idleTimeoutMs
        report(t)
    }

    private fun updateProgress(t: Transfer) {
        t.deadline = now() + limits.idleTimeoutMs
        t.transferred = t.integrity.bytes
        val percent = if (t.size == 0L) 0 else (t.transferred * 100 / t.size).toInt()
        if (percent == t.lastPercent) return
        t.lastPercent = percent
        report(t)
    }

    private fun report(t: Transfer, reason: String? = null) {
        ConduitRuntime.upsertTransfer(TransferUi(t.uiId, t.name, t.sending, t.transferred, t.size, t.state, reason))
    }

    private fun reportFailure(name: String, reason: String) {
        val id = newId()
        ConduitRuntime.upsertTransfer(TransferUi(id, name, true, 0, 0, TransferState.FAILED, reason))
        scope.launch { delay(4000); ConduitRuntime.removeTransfer(id) }
    }

    private fun notify(session: PeerConnection, packet: Packet, waitForSpace: Boolean = false) {
        if (!session.isAuthenticated) return
        session.enqueue(packet, waitForSpace).onComplete {
            if (it != SendStatus.TRANSMITTED) log.d("File control ${packet.type} did not reach socket ($it)")
        }
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        if (uri.scheme == "file") {
            val file = File(uri.path ?: throw IOException("Missing file path"))
            if (!file.isFile) throw IOException("Could not open file")
            return file.name to file.length()
        }
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        val resolver = context.contentResolver
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
        if (size < 0) resolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
        return name to size
    }

    private fun notifyReceived(name: String, uri: Uri) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "File transfers", NotificationManager.IMPORTANCE_DEFAULT))
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val open = PendingIntent.getActivity(context, uri.hashCode(), intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setContentTitle("File received").setContentText(name)
                .setSmallIcon(io.conduit.R.drawable.ic_stat_conduit).setAutoCancel(true).setContentIntent(open).build()
            nm.notify(uri.hashCode(), notification)
        } catch (e: Exception) {
            log.w("Could not post file-received notification (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val CHANNEL_ID = "conduit_files"
        val terminalStates = setOf(TransferState.COMPLETED, TransferState.FAILED, TransferState.CANCELLED)
        fun newId() = UUID.randomUUID().toString().replace("-", "")
        fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

        fun message(type: String, id: String, build: JSONObject.() -> Unit) = Packet.create(type) {
            put("transferId", id); build()
        }

        fun cancelMessage(t: Transfer, failed: Boolean) = message(PacketType.FILE_CANCEL, t.id) {
            put("sending", t.sending); put("failed", failed)
        }

        fun resultMessage(id: String, ok: Boolean, reason: String? = null, size: Long = 0, digest: ByteArray? = null) =
            message(PacketType.FILE_RESULT, id) {
                put("ok", ok)
                if (ok) {
                    put("size", size); put("sha256", FileTransferPolicy.hex(digest!!))
                } else put("reason", reason)
            }

        fun peerFailure(reason: String?) = when (reason) {
            "disk-space" -> "Not enough disk space"
            "busy", "offer-limit" -> "Receiver transfer capacity reached"
            "timeout" -> "Receiver timed out"
            "integrity" -> "Receiver rejected file size, sequence or checksum"
            "invalid-offer" -> "Receiver rejected the file offer"
            "stream-unavailable" -> "Receiver file listener unavailable"
            else -> "Receiver could not save the file"
        }
    }
}

internal fun readSource(source: InputStream, buffer: ByteArray, count: Int) {
    var read = 0
    while (read < count) {
        val n = source.read(buffer, read, count - read)
        if (n <= 0) throw EOFException("Source ended before its declared size")
        read += n
    }
}
