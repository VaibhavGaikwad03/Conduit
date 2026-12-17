package io.conduit.features

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest

class FileTransferPolicyTest {
    @Test fun filenamesOfferSizesAndDiskChecksAreStrict() {
        assertTrue(FileTransferPolicy.safeName("🗂資料 é.txt"))
        listOf("../test", "..\\test", "C:foo", "CON.txt", "LPT¹.log", "test. ", "fake\u202Etxt", "file\u0000")
            .forEach { assertFalse(it, FileTransferPolicy.safeName(it)) }
        val size = (4L shl 30) + 1
        assertTrue(FileTransferPolicy.hasSpace(size + 2, 1, size, 1))
        assertFalse(FileTransferPolicy.hasSpace(size + 1, 1, size, 1))
        assertThrows(FileIntegrityError::class.java) { FileIntegrity(size).finish(size) }
    }

    @Test fun integrityHandlesEmptyFilesAndRejectsBadCountsHashesAndOrder() {
        val data = byteArrayOf(1, 2, 3)
        val sha = MessageDigest.getInstance("SHA-256")
        FileIntegrity(0).verify(0, sha.digest(), 0)
        FileIntegrity(3).apply {
            assertThrows(FileIntegrityError::class.java) { add(1, data, 3) }
            add(0, data, 3)
            assertThrows(FileIntegrityError::class.java) { add(0, data, 3) }
            assertThrows(FileIntegrityError::class.java) { finish(2, 1) }
            assertThrows(FileIntegrityError::class.java) { finish(3, 2) }
            assertArrayEquals(sha.digest(data), finish(3, 1))
        }
        assertThrows(FileIntegrityError::class.java) {
            FileIntegrity(3).apply { add(0, data, 3); verify(3, ByteArray(32), 1) }
        }
    }

    @Test fun chunkEncodingAndRecordBoundsRejectMalformedData() {
        assertArrayEquals(byteArrayOf(1), FileTransferPolicy.decodeChunk("AQ==", 1))
        for (encoded in listOf("AQ", "AR==", "AQI=", " AQ==", "%%%", "")) {
            assertThrows(FileIntegrityError::class.java) { FileTransferPolicy.decodeChunk(encoded, 1) }
        }
        val oversized = byteArrayOf(0, 0, 4, 1)
        assertThrows(FileIntegrityError::class.java) { reader(oversized).read(1024, 1) }
    }

    @Test fun replayedReorderedAndTamperedRecordsFailAuthentication() {
        val output = ByteArrayOutputStream()
        val sender = FileStreamFeature.Records(input(byteArrayOf()), output, key(), 1024, sending = true)
        sender.write(byteArrayOf(1), 1)
        sender.write(byteArrayOf(2), 1)
        val data = output.toByteArray()
        val first = data.copyOfRange(0, 21)
        val second = data.copyOfRange(21, 42)
        reader(data).apply {
            assertEquals(1, read(1024, 1))
            assertEquals(1.toByte(), plain[0])
            assertEquals(1, read(1024, 1))
            assertEquals(2.toByte(), plain[0])
        }
        assertThrows(GeneralSecurityException::class.java) { reader(second + first).read(1024, 1) }
        assertThrows(GeneralSecurityException::class.java) {
            reader(first + first).apply { read(1024, 1); read(1024, 1) }
        }
        val corrupt = data.clone().also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertThrows(GeneralSecurityException::class.java) { reader(corrupt).read(1024, 1) }
    }

    private fun key() = ByteArray(32) { it.toByte() }
    private fun input(data: ByteArray) = DataInputStream(ByteArrayInputStream(data))
    private fun reader(data: ByteArray) = FileStreamFeature.Records(input(data), ByteArrayOutputStream(), key(), 1024, false)
}
