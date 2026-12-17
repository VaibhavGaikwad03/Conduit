package io.conduit.features

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A Downloads item remains pending under a .part name until verification and fsync finish. */
internal class FileDestination private constructor(
    private val context: Context,
    private val uri: Uri?,
    private val part: File?,
    val output: FileOutputStream,
) {
    fun publish(name: String): Uri {
        output.close()
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            if (context.contentResolver.update(uri, values, null, null) != 1)
                throw IOException("Could not publish Downloads item")
            return uri
        }

        val temporary = checkNotNull(part)
        // Legacy Android has no provider-managed pending Downloads item. A hard link publishes a
        // complete file with exclusive creation on the app's private filesystem.
        for (index in 0 until 10_000) {
            val final = File(temporary.parentFile, FileTransferPolicy.candidate(name, index))
            val published = FileProvider.getUriForFile(context, "${context.packageName}.received", final)
            try {
                Os.link(temporary.absolutePath, final.absolutePath)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EEXIST) continue
                throw IOException("Could not publish received file", e)
            }
            if (!temporary.delete()) {
                final.delete()
                throw IOException("Could not remove partial file after publication")
            }
            return published
        }
        throw IOException("Could not reserve a unique filename")
    }

    fun discard() {
        runCatching { output.close() }
        if (uri != null) {
            context.contentResolver.delete(uri, null, null)
        } else if (part != null && part.exists() && !part.delete()) {
            throw IOException("Could not remove partial file")
        }
    }

    companion object {
        private fun legacyDirectory(context: Context) = File(context.filesDir, "received")
        private fun partName(id: String) = "conduit-$id.part"

        @Suppress("DEPRECATION")
        fun available(context: Context): Long = StatFs(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Environment.getExternalStorageDirectory().path
            else context.filesDir.path,
        ).availableBytes

        fun create(context: Context, id: String): FileDestination {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, partName(id))
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Could not allocate Downloads item")
                try {
                    val fd = resolver.openFileDescriptor(uri, "w") ?: throw IOException("Could not open Downloads item")
                    return FileDestination(context, uri, null, ParcelFileDescriptor.AutoCloseOutputStream(fd))
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }.exceptionOrNull()?.let(e::addSuppressed)
                    throw e
                }
            }
            val dir = legacyDirectory(context)
            if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Could not create received files directory")
            val part = File(dir, partName(id))
            if (!part.createNewFile()) throw IOException("Could not allocate partial file")
            try { return FileDestination(context, null, part, FileOutputStream(part)) }
            catch (e: Exception) { part.delete(); throw e }
        }
    }
}
