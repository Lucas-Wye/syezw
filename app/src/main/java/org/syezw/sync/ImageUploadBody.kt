package org.syezw.sync

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.BufferedSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// 30 MB的数据
internal const val BATCH_LIMIT = 30 * 1024 * 1024
internal const val PART_SIZE = 512 * 1024
private const val HEADER = 80
private const val IV = 12
private const val TAG = 16
private val hashPattern = Regex("[0-9a-f]{64}")

internal fun imageHash(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal data class Transfer(
    val ref: DiaryImageRefItem,
    val file: File,
    val start: Long,
) {
    init {
        require(hashPattern.matches(ref.hash) && ref.size > 0)
        require(start in 0..ref.size && (start == ref.size || start % PART_SIZE == 0L))
    }
}

// Only hash, size and offset are serialized in the download request.
internal class ImagePart(
    @Transient val transfer: Transfer,
    val offset: Long,
) {
    val hash = transfer.ref.hash
    val size = transfer.ref.size
    val length get() = minOf(PART_SIZE.toLong(), size - offset).toInt()
    val wireSize get() = HEADER + IV + length + TAG
    val last get() = offset + length == size

    fun header(): ByteArray = ByteBuffer.allocate(HEADER).put(hash.toByteArray()).putLong(size).putLong(offset).array()
}

internal fun imageBatches(files: List<Transfer>) =
    sequence<List<ImagePart>> {
        var batch = mutableListOf<ImagePart>()
        var bytes = 0
        for (file in files) {
            var offset = file.start
            while (offset < file.ref.size) {
                val part = ImagePart(file, offset)
                if (bytes + part.wireSize > BATCH_LIMIT || batch.size >= 1024) {
                    yield(batch)
                    batch = mutableListOf()
                    bytes = 0
                }
                batch.add(part)
                bytes += part.wireSize
                offset += part.length
            }
        }
        if (batch.isNotEmpty()) yield(batch)
    }

private fun cipher(
    mode: Int,
    key: SecretKeySpec,
    iv: ByteArray,
    header: ByteArray,
) = Cipher.getInstance("AES/GCM/NoPadding").apply {
    init(mode, key, GCMParameterSpec(128, iv))
    updateAAD(header)
}

internal class ImageUploadBody(
    private val parts: List<ImagePart>,
    private val key: SecretKeySpec,
) : RequestBody() {
    private val bytes = parts.sumOf { it.wireSize.toLong() }

    init {
        require(bytes in 1..BATCH_LIMIT.toLong())
    }

    override fun contentType() = "application/octet-stream".toMediaType()

    override fun contentLength() = bytes

    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) {
        val random = SecureRandom()
        val plain = ByteArray(PART_SIZE)
        for (part in parts) {
            val file = part.transfer.file
            RandomAccessFile(file, "r").use {
                it.seek(part.offset)
                it.readFully(plain, 0, part.length)
            }
            if (file.length() != part.size || file.lastModified() != part.transfer.ref.updatedAt) {
                throw IOException("图片已变化，请重试：${file.name}")
            }
            val header = part.header()
            val iv = ByteArray(IV).also(random::nextBytes)
            val encrypted = cipher(Cipher.ENCRYPT_MODE, key, iv, header).doFinal(plain, 0, part.length)
            sink.write(header).write(iv).write(encrypted)
        }
    }
}

internal fun resumeOffset(
    file: File,
    size: Long,
): Long {
    val length = file.length()
    if (length == size && size > 0 && imageHash(file) == file.nameWithoutExtension) return size
    val offset = if (length >= size) 0L else length - length % PART_SIZE
    if (length != offset) RandomAccessFile(file, "rw").use { it.setLength(offset) }
    return offset
}

internal fun receiveImages(
    source: BufferedSource,
    parts: List<ImagePart>,
    key: SecretKeySpec,
) {
    require(parts.sumOf { it.wireSize.toLong() } <= BATCH_LIMIT)
    for (part in parts) {
        val header = source.readByteArray(HEADER.toLong())
        if (!header.contentEquals(part.header())) throw IOException("图片分片顺序错误")
        val iv = source.readByteArray(IV.toLong())
        val data = source.readByteArray(part.length.toLong() + TAG)
        val plain = cipher(Cipher.DECRYPT_MODE, key, iv, header).doFinal(data)
        val file = part.transfer.file
        if (file.length() != part.offset) throw IOException("图片缓存长度错误")
        file.appendBytes(plain)
        if (part.last && imageHash(file) != part.hash) {
            file.delete()
            throw IOException("图片内容校验失败")
        }
    }
    if (!source.exhausted()) throw IOException("图片响应长度错误")
}
