package com.mistermikhail.fgallery.data.models

import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

internal data class StlMesh(
    val triangleCount: Int,
    val sourceTriangleCount: Int,
    val min: FloatArray,
    val max: FloatArray,
) {
    val byteCount: Int get() = triangleCount * 72

    companion object {
        private const val HEADER_BYTES = 84
        private const val TRIANGLE_BYTES = 50
        private const val LARGE_PREVIEW_TRIANGLES = 750_000

        /** Writes interleaved glTF vertices without retaining the STL mesh in the heap. */
        fun write(source: InputStream, size: Long, output: OutputStream, maxTriangles: Int, checkActive: () -> Unit): StlMesh {
            val input = PushbackInputStream(source.buffered(), HEADER_BYTES)
            val header = ByteArray(HEADER_BYTES)
            val headerSize = input.readBlock(header, header.size)
            val declared = if (headerSize == HEADER_BYTES)
                ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(80).toUInt().toLong() else 0L
            val binary = declared > 0 && HEADER_BYTES + TRIANGLE_BYTES * declared == size
            val writer = VertexWriter(output)
            val facet = FloatArray(12)
            val sourceCount: Int
            if (binary) {
                sourceCount = declared.toInt()
                val previewCount = if (sourceCount > maxTriangles) minOf(maxTriangles, LARGE_PREVIEW_TRIANGLES)
                    else sourceCount
                var sample = 0
                var candidate = false
                val block = ByteArray(TRIANGLE_BYTES * 1024)
                val words = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
                var remaining = declared.toInt()
                while (remaining > 0) {
                    checkActive()
                    val count = minOf(remaining, block.size / TRIANGLE_BYTES)
                    val bytes = count * TRIANGLE_BYTES
                    require(input.readBlock(block, bytes) == bytes) { "STL обрывается до конца модели" }
                    words.position(0)
                    repeat(count) {
                        for (component in facet.indices) facet[component] = words.float
                        words.short // Attribute count.
                        writer.validate(facet)
                        // Take one visible facet per evenly spaced interval across the file.
                        // Keep the first valid facet in each interval so degenerate records cannot hide it.
                        if (!candidate) candidate = writer.add(facet)
                        sample += previewCount
                        if (sample >= sourceCount) {
                            sample -= sourceCount
                            candidate = false
                        }
                    }
                    remaining -= count
                }
                require(input.read() == -1) { "Размер STL изменился во время чтения" }
            } else {
                input.unread(header, 0, headerSize)
                sourceCount = InputStreamReader(input, Charsets.US_ASCII).let { reader ->
                    val tokens = StlTokens(reader)
                    tokens.expect("solid")
                    tokens.skipName()
                    var facets = 0
                    while (true) {
                        if (facets % 1024 == 0) checkActive()
                        val token = tokens.next()
                        if (token.equals("endsolid", ignoreCase = true)) break
                        require(facets < maxTriangles) { "В STL больше ${maxTriangles.formatTriangleCount()} треугольников" }
                        require(token.equals("facet", ignoreCase = true)) { "Некорректная грань STL" }
                        tokens.expect("normal")
                        tokens.vector(facet, 0)
                        tokens.expect("outer")
                        tokens.expect("loop")
                        repeat(3) { vertex ->
                            tokens.expect("vertex")
                            tokens.vector(facet, 3 + 3 * vertex)
                        }
                        tokens.expect("endloop")
                        tokens.expect("endfacet")
                        writer.validate(facet)
                        writer.add(facet)
                        facets++
                    }
                    facets
                }
            }
            checkActive()
            return writer.finish(sourceCount)
        }

        private fun InputStream.readBlock(bytes: ByteArray, count: Int): Int {
            var filled = 0
            while (filled < count) {
                val countRead = read(bytes, filled, count - filled)
                if (countRead < 0) break
                if (countRead == 0) {
                    val byte = read()
                    if (byte < 0) break
                    bytes[filled++] = byte.toByte()
                } else {
                    filled += countRead
                }
            }
            return filled
        }
    }

    private class StlTokens(private val reader: Reader) {
        private val buffer = CharArray(16 * 1024)
        private var offset = 0
        private var length = 0
        private var current = readChar()
        private val token = StringBuilder()

        private fun readChar(): Int {
            if (offset == length) {
                length = reader.read(buffer)
                offset = 0
            }
            return if (length <= 0) -1 else buffer[offset++].code
        }

        fun next(): String {
            while (current != -1 && current.toChar().isWhitespace()) current = readChar()
            require(current != -1) { "STL обрывается до конца модели" }
            token.clear()
            while (current != -1 && !current.toChar().isWhitespace()) {
                require(token.length < 128) { "Некорректное значение в STL" }
                token.append(current.toChar())
                current = readChar()
            }
            return token.toString()
        }

        fun expect(value: String) {
            require(next().equals(value, ignoreCase = true)) { "Некорректная структура STL" }
        }

        fun skipName() {
            var length = 0
            while (current != -1 && current != '\n'.code) {
                require(length++ < 4096) { "Некорректное имя STL" }
                current = readChar()
            }
        }

        fun vector(facet: FloatArray, offset: Int) {
            repeat(3) { axis -> facet[offset + axis] = next().toFloat() }
        }
    }

    private class VertexWriter(private val output: OutputStream) {
        private val chunk = ByteBuffer.allocate(24 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        private var count = 0
        private val min = FloatArray(3) { Float.POSITIVE_INFINITY }
        private val max = FloatArray(3) { Float.NEGATIVE_INFINITY }

        fun validate(facet: FloatArray) {
            require(facet.all { it.isFinite() && abs(it) <= 1e15f }) { "Некорректное число в STL" }
        }

        fun add(facet: FloatArray): Boolean {
            val ux = facet[6].toDouble() - facet[3]
            val uy = facet[7].toDouble() - facet[4]
            val uz = facet[8].toDouble() - facet[5]
            val vx = facet[9].toDouble() - facet[3]
            val vy = facet[10].toDouble() - facet[4]
            val vz = facet[11].toDouble() - facet[5]
            val nx = uy * vz - uz * vy
            val ny = uz * vx - ux * vz
            val nz = ux * vy - uy * vx
            val magnitude = sqrt(nx * nx + ny * ny + nz * nz)
            if (magnitude == 0.0) return false // Degenerate facets have no surface.
            val normalX = (nx / magnitude).toFloat()
            val normalY = (ny / magnitude).toFloat()
            val normalZ = (nz / magnitude).toFloat()
            for (vertex in 0..2) {
                for (axis in 0..2) {
                    val value = facet[3 + vertex * 3 + axis]
                    chunk.putFloat(value)
                    min[axis] = minOf(min[axis], value)
                    max[axis] = maxOf(max[axis], value)
                }
                chunk.putFloat(normalX).putFloat(normalY).putFloat(normalZ)
                if (!chunk.hasRemaining()) flush()
            }
            count++
            return true
        }

        private fun flush() {
            output.write(chunk.array(), 0, chunk.position())
            chunk.clear()
        }

        fun finish(sourceCount: Int): StlMesh {
            require(count > 0) { "В STL нет видимых граней" }
            flush()
            return StlMesh(count, sourceCount, min, max)
        }
    }
}

private fun Int.formatTriangleCount(): String = java.text.NumberFormat.getIntegerInstance().format(this)
