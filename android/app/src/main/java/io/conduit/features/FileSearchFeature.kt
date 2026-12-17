package io.conduit.features

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.conduit.logging.ConduitLog
import io.conduit.network.PeerConnection
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Backs the cross-device file-search feature on the phone: finds files whose name contains a
 * query via MediaStore (Downloads, Documents, images/video/audio — no extra permission), and
 * remembers each hit under an opaque id so the PC can download it. A `file-request` is only
 * honored for an id from a recent result, so the peer can never pull an arbitrary file.
 */
class FileSearchFeature(private val context: Context) {
    private val log = ConduitLog.tag("FileSearch")

    /** One match; [id] is the opaque token the peer echoes back to download it. */
    data class Result(
        val id: String,
        val name: String,
        val size: Long,
        val folder: String,
        val mime: String,
    )

    /** One row in a directory listing: a folder or a file, each with a descend/download token. */
    data class Entry(
        val token: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val mime: String,
    )

    /** A listed directory: name, breadcrumb path, parent token (null at the top), children, error. */
    data class Listing(
        val name: String,
        val path: String,
        val parent: String?,
        val entries: List<Entry>,
        val error: String?,
    )

    // Opaque id -> content URI, bounded so stale tokens age out (insertion-ordered = FIFO).
    private data class DownloadGrant(val uri: Uri, val owner: WeakReference<PeerConnection>, val created: Long)
    private val tokens = object : LinkedHashMap<String, DownloadGrant>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DownloadGrant>?) = size > MAX_TOKENS
    }

    // Opaque id -> folder, for the remote browser. A bigger budget so a deep browse stack stays valid.
    private val dirTokens = object : LinkedHashMap<String, File>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, File>?) = size > MAX_DIR_TOKENS
    }

    /**
     * Searches by filename substring; returns the matches and whether the list was capped.
     * With "All files access" granted we walk shared storage directly (finds APKs, docs, zips
     * — everything); otherwise we fall back to MediaStore (media + Downloads only).
     */
    @Synchronized
    fun search(query: String, owner: PeerConnection, isCancelled: () -> Boolean = { false }): Pair<List<Result>, Boolean> {
        val q = query.trim()
        if (q.length < MIN_QUERY_LEN) return emptyList<Result>() to false
        return if (hasAllFilesAccess()) searchFileSystem(q, owner, isCancelled) else searchMediaStore(q, owner, isCancelled)
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /** Recursively walks shared storage (skipping the app-private Android/ tree) for name matches. */
    private fun searchFileSystem(q: String, owner: PeerConnection, isCancelled: () -> Boolean): Pair<List<Result>, Boolean> {
        val results = mutableListOf<Result>()
        val root = Environment.getExternalStorageDirectory() ?: return results to false
        val needle = q.lowercase()
        var truncated = false
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            if (isCancelled()) return results to truncated
            val children = stack.removeLast().listFiles() ?: continue
            for (f in children) {
                if (f.isDirectory) {
                    // Skip Android/ (data/obb/media) — huge and mostly inaccessible even here.
                    if (!(f.parentFile == root && f.name == "Android")) stack.addLast(f)
                } else if (f.name.lowercase().contains(needle)) {
                    if (results.size >= MAX_RESULTS) { truncated = true; break }
                    val token = registerFile(Uri.fromFile(f), owner)
                    results.add(Result(token, f.name, f.length(), f.parentFile?.name ?: "", guessMime(f.name)))
                }
            }
            if (truncated) break
        }
        log.i("Search '$q' (all-files) -> ${results.size} result(s)${if (truncated) " (truncated)" else ""}")
        return results to truncated
    }

    private fun searchMediaStore(q: String, owner: PeerConnection, isCancelled: () -> Boolean): Pair<List<Result>, Boolean> {
        val results = mutableListOf<Result>()
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.RELATIVE_PATH,
        )
        val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$q%")
        val sort = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

        var truncated = false
        try {
            context.contentResolver.query(collection, projection, selection, args, sort)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                val pathCol = c.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
                while (c.moveToNext()) {
                    if (isCancelled()) break
                    if (results.size >= MAX_RESULTS) { truncated = true; break }
                    val name = c.getString(nameCol) ?: continue
                    val size = c.getLong(sizeCol)
                    val mime = c.getString(mimeCol) ?: "application/octet-stream"
                    val uri = ContentUris.withAppendedId(collection, c.getLong(idCol))
                    val relPath = if (pathCol >= 0) c.getString(pathCol) ?: "" else ""
                    val folder = relPath.trimEnd('/').substringAfterLast('/')
                    val token = registerFile(uri, owner)
                    results.add(Result(token, name, size, folder, mime))
                }
            }
        } catch (e: Exception) {
            log.w(e, "File search failed")
        }
        log.i("Search '$q' -> ${results.size} result(s)${if (truncated) " (truncated)" else ""}")
        return results to truncated
    }

    /** Consumes an unexpired download authorization issued to this authenticated session. */
    @Synchronized
    fun takeDownload(id: String, owner: PeerConnection): Uri? {
        val grant = tokens[id] ?: return null
        if (!owner.isAuthenticated || grant.owner.get() !== owner ||
            System.nanoTime() - grant.created >= TimeUnit.MINUTES.toNanos(10)) return null
        tokens.remove(id)
        return grant.uri
    }

    // ---- Directory browsing ----------------------------------------------------

    /**
     * Lists a directory one level deep for the remote browser. An empty [token] (or [ROOT_TOKEN])
     * opens the top level — internal storage with All-files access, else the readable public
     * folders; otherwise it lists the folder that token was handed out for. Every child is
     * registered under a fresh token — folders for [listDir], files for download — so the peer can
     * only ever descend or pull something we just offered, never an arbitrary path. The reply also
     * carries the breadcrumb path and the parent token so the requester can navigate up statelessly.
     */
    @Synchronized
    fun listDir(token: String?, owner: PeerConnection): Listing {
        val t = token?.trim().orEmpty()
        if (t.isEmpty() || t == ROOT_TOKEN) return listRoots(owner)
        val dir = dirTokens[t]
        if (dir == null || !dir.isDirectory) {
            return Listing("", "", ROOT_TOKEN, emptyList(), "That folder is no longer available.")
        }
        return listChildren(dir, owner)
    }

    private fun listRoots(owner: PeerConnection): Listing {
        if (hasAllFilesAccess()) {
            val root = Environment.getExternalStorageDirectory()
            if (root != null && root.isDirectory) return listChildren(root, owner)
        }
        // Scoped storage: no real tree, so offer the standard public folders we can read.
        val entries = mutableListOf<Entry>()
        val types = listOf(
            Environment.DIRECTORY_DOWNLOADS,
            Environment.DIRECTORY_DCIM,
            Environment.DIRECTORY_PICTURES,
            Environment.DIRECTORY_DOCUMENTS,
            Environment.DIRECTORY_MOVIES,
            Environment.DIRECTORY_MUSIC,
        )
        for (type in types) {
            val f = Environment.getExternalStoragePublicDirectory(type)
            if (f != null && f.isDirectory) entries.add(Entry(registerDir(f), f.name, true, 0, ""))
        }
        val error = if (entries.isEmpty()) "Nothing available to browse." else null
        return Listing("Internal storage", "Internal storage", null, entries, error)
    }

    private fun listChildren(dir: File, owner: PeerConnection): Listing {
        val children = dir.listFiles()
            ?: return Listing(dirName(dir), breadcrumb(dir), parentToken(dir), emptyList(), "Couldn't read that folder.")
        val entries = mutableListOf<Entry>()
        val dirs = children.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        val files = children.filter { it.isFile }.sortedBy { it.name.lowercase() }
        for (d in dirs) {
            if (entries.size >= MAX_ENTRIES) break
            entries.add(Entry(registerDir(d), d.name, true, 0, ""))
        }
        for (f in files) {
            if (entries.size >= MAX_ENTRIES) break
            entries.add(Entry(registerFile(Uri.fromFile(f), owner), f.name, false, f.length(), guessMime(f.name)))
        }
        log.i("Listed ${dir.path} -> ${entries.size} entr(ies)")
        return Listing(dirName(dir), breadcrumb(dir), parentToken(dir), entries, null)
    }

    /** The top-of-tree label ("Internal storage") at the storage root, else the folder's own name. */
    private fun dirName(dir: File): String {
        val root = Environment.getExternalStorageDirectory()
        return if (root != null && dir.absolutePath == root.absolutePath) "Internal storage" else dir.name
    }

    /** Builds the "Internal storage / DCIM / Camera" breadcrumb for a folder under shared storage. */
    private fun breadcrumb(dir: File): String {
        val root = Environment.getExternalStorageDirectory() ?: return "Internal storage / ${dir.name}"
        if (dir.absolutePath == root.absolutePath) return "Internal storage"
        val rel = dir.absolutePath.removePrefix(root.absolutePath).trim('/')
        val crumb = StringBuilder("Internal storage")
        if (rel.isNotEmpty()) rel.split('/').filter { it.isNotEmpty() }.forEach { crumb.append(" / ").append(it) }
        return crumb.toString()
    }

    /** The token to list [dir]'s parent, [ROOT_TOKEN] just under the storage root, or null at the top. */
    private fun parentToken(dir: File): String? {
        val root = Environment.getExternalStorageDirectory()
        if (root != null && dir.absolutePath == root.absolutePath) return null
        val parent = dir.parentFile ?: return null
        if (root != null && parent.absolutePath == root.absolutePath) return ROOT_TOKEN
        return registerDir(parent)
    }

    private fun registerDir(f: File): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        dirTokens[token] = f
        return token
    }

    private fun registerFile(uri: Uri, owner: PeerConnection): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        tokens[token] = DownloadGrant(uri, WeakReference(owner), System.nanoTime())
        return token
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        "apk" -> "application/vnd.android.package-archive"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    private companion object {
        const val MAX_RESULTS = 100
        const val MAX_TOKENS = 1000
        const val MAX_DIR_TOKENS = 4000
        const val MAX_ENTRIES = 5000
        const val MIN_QUERY_LEN = 2
        const val ROOT_TOKEN = "@root"
    }
}
