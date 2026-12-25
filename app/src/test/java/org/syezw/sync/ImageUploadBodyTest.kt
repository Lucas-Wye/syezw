package org.syezw.sync

import com.google.gson.Gson
import okio.Buffer
import okio.buffer
import okio.sink
import okio.source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import javax.crypto.AEADBadTagException

class ImageUploadBodyTest {
    @get:Rule val dir = TemporaryFolder()
    private val key = deriveAesKeyFromPassphrase("test")

    private fun transfer(size: Long): Transfer {
        val file = dir.newFile()
        RandomAccessFile(file, "rw").use {
            it.setLength(size)
            it.seek(size - 1)
            it.write(123)
        }
        val ref = DiaryImageRefItem("id", file.name, imageHash(file), file.lastModified(), size)
        return Transfer(ref, file, 0)
    }

    private fun download(t: Transfer): Transfer {
        val file = File(dir.root, "${t.ref.hash}.part")
        return Transfer(t.ref, file, resumeOffset(file, t.ref.size))
    }

    @Test fun mixedRoundTrip() {
        val uploads = listOf(1L, 40000L, 524288L, 524289L, 80L * 1024 * 1024).map(::transfer)
        val batches = imageBatches(uploads).toList()
        assertEquals(3, batches.size)
        assertEquals(5, batches.first().distinctBy { it.hash }.size)
        for (batch in batches) {
            val wire = dir.newFile()
            wire.sink().buffer().use { ImageUploadBody(batch, key).writeTo(it) }
            assertTrue(wire.length() <= BATCH_LIMIT)
            assertEquals(batch.sumOf { it.wireSize.toLong() }, wire.length())
            val parts = imageBatches(uploads.map(::download)).first()
            assertEquals(Gson().toJson(batch), Gson().toJson(parts))
            assertFalse(Gson().toJson(parts).contains("file"))
            wire.source().buffer().use { receiveImages(it, parts, key) }
        }
        uploads.forEach { assertEquals(it.ref.hash, imageHash(download(it).file)) }
    }

    @Test fun interruptedDownload() {
        val upload = transfer(2L * PART_SIZE + 1)
        val parts = imageBatches(listOf(upload)).first()
        val wire = Buffer()
        ImageUploadBody(parts, key).writeTo(wire)
        val truncated = Buffer().apply { write(wire, parts.first().wireSize + 200L) }
        assertThrows(java.io.EOFException::class.java) {
            receiveImages(truncated, imageBatches(listOf(download(upload))).first(), key)
        }
        val resumed = download(upload)
        assertEquals(PART_SIZE.toLong(), resumed.start)
        val remaining = imageBatches(listOf(upload.copy(start = resumed.start))).first()
        val retry = Buffer()
        ImageUploadBody(remaining, key).writeTo(retry)
        receiveImages(retry, imageBatches(listOf(resumed)).first(), key)
        assertEquals(upload.ref.hash, imageHash(resumed.file))
    }

    @Test fun tamperedDataIsRejected() {
        val t = transfer(500)
        val wire = Buffer()
        ImageUploadBody(imageBatches(listOf(t)).first(), key).writeTo(wire)
        val bytes = wire.readByteArray()
        bytes[100] = bytes[100].inc()
        assertThrows(AEADBadTagException::class.java) {
            receiveImages(Buffer().write(bytes), imageBatches(listOf(download(t))).first(), key)
        }
        assertFalse(download(t).file.exists())
    }
}
