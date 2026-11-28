package com.mistermikhail.fgallery.data.models

import java.io.InputStream
import java.nio.ByteBuffer

private const val MB = 1_000_000

internal data class ModelLimits(
    val sourceBytes: Int,
    val preparedBytes: Int,
    val geometryBytes: Long,
    val texturePixels: Long,
    val textureEdge: Int,
    val stlTriangles: Int,
) {
    fun checkSource(size: Long) {
        require(size <= sourceBytes) { "Размер файла модели превышает ${sourceBytes / MB} МБ" }
    }

    companion object {
        val standard = ModelLimits(512 * MB, 192 * MB, 144L * MB, 24L * MB, 2048, 2_000_000)
        val lowMemory = ModelLimits(256 * MB, 96 * MB, 72L * MB, 8L * MB, 1024, 1_000_000)
    }
}

internal fun ByteBuffer.asInputStream(): InputStream = object : InputStream() {
    override fun read(): Int = if (hasRemaining()) get().toInt() and 0xff else -1

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!hasRemaining()) return -1
        val count = minOf(remaining(), length)
        get(bytes, offset, count)
        return count
    }

    override fun skip(count: Long): Long {
        val amount = count.coerceIn(0L, remaining().toLong()).toInt()
        position(position() + amount)
        return amount.toLong()
    }

    override fun available(): Int = remaining()
}
