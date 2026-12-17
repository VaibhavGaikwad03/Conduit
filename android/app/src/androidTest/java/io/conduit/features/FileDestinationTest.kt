package io.conduit.features

import android.os.Build
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

class FileDestinationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver

    @Test fun pendingFileIsOnlyPublishedAfterSyncAndCollisionDoesNotOverwrite() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val marker = UUID.randomUUID().toString().replace("-", "")
        val name = "Conduit test $marker 資料.bin"
        val one = FileDestination.create(context, "${marker}1")
        val two = FileDestination.create(context, "${marker}2")
        var first: android.net.Uri? = null
        var second: android.net.Uri? = null
        try {
            one.output.write(byteArrayOf(1))
            two.output.write(byteArrayOf(2))
            val pending = rows(marker, includePending = true)
            assertEquals(2, pending.size)
            assertTrue(pending.all { it.first.endsWith(".part") && it.second })
            assertTrue(rows(marker).isEmpty())
            one.output.fd.sync()
            first = one.publish(name)
            two.output.fd.sync()
            second = two.publish(name)
            val published = rows(marker)
            assertEquals(2, published.size)
            assertTrue(published.all { !it.second && it.first.endsWith(".bin") })
            assertNotEquals(published[0].first, published[1].first)
            assertArrayEquals(byteArrayOf(1), resolver.openInputStream(first)!!.use { it.readBytes() })
            assertArrayEquals(byteArrayOf(2), resolver.openInputStream(second)!!.use { it.readBytes() })
        } finally {
            first?.let { resolver.delete(it, null, null) } ?: one.discard()
            second?.let { resolver.delete(it, null, null) } ?: two.discard()
        }
        assertTrue(rows(marker, includePending = true).isEmpty())
    }

    @Test fun discardedPartialDisappearsWithoutPublishing() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val id = UUID.randomUUID().toString()
        val target = FileDestination.create(context, id)
        try {
            target.output.write(7)
            assertFalse(rows(id, includePending = true).isEmpty())
            assertTrue(rows(id).isEmpty())
        } finally {
            target.discard()
        }
        assertTrue(rows(id, includePending = true).isEmpty())
    }

    @Suppress("DEPRECATION")
    private fun rows(marker: String, includePending: Boolean = false): List<Pair<String, Boolean>> {
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = if (includePending) MediaStore.setIncludePending(downloads) else downloads
        val name = MediaStore.Downloads.DISPLAY_NAME
        val pending = MediaStore.Downloads.IS_PENDING
        return buildList {
            resolver.query(uri, arrayOf(name, pending), "$name LIKE ?", arrayOf("%$marker%"), null)?.use {
                while (it.moveToNext()) add(it.getString(0) to (it.getInt(1) == 1))
            }
        }
    }
}
