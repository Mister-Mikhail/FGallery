package com.mistermikhail.fgallery.data.models

import java.io.BufferedReader
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

internal data class StlMesh(
    val triangleCount: Int,
    val min: FloatArray,
    val max: FloatArray,
) {
    val byteCount: Int get() = triangleCount * 72

    companion object {
        private const val HEADER_BYTES = 84
        private const val TRIANGLE_BYTES = 50

        /** Writes interleaved glTF vertices without retaining the STL mesh in the heap. */
        fun write(data: ByteBuffer, output: OutputStream, maxTriangles: Int, checkActive: () -> Unit): StlMesh {
            val input = data.slice().order(ByteOrder.LITTLE_ENDIAN)
            val declared = if (input.remaining() >= HEADER_BYTES) input.getInt(80).toUInt().toLong() else 0L
            val binary = declared > 0 && HEADER_BYTES + TRIANGLE_BYTES * declared == input.remaining().toLong()
            val writer = VertexWriter(output)
            val facet = FloatArray(12)
            if (binary) {
                require(declared <= maxTriangles) { "В STL больше ${maxTriangles.formatTriangleCount()} треугольников" }
                input.position(HEADER_BYTES)
                repeat(declared.toInt()) { index ->
                    if (index % 1024 == 0) checkActive()
                    for (component in facet.indices) facet[component] = input.float
                    input.short // Attribute count.
                    writer.add(facet)
                }
            } else {
                input.asInputStream().bufferedReader(Charsets.US_ASCII).use { reader ->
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
                        writer.add(facet)
                        facets++
                    }
                }
            }
            checkActive()
            return writer.finish()
        }
    }

    private class StlTokens(private val reader: BufferedReader) {
        private var current = reader.read()
        private val token = StringBuilder()

        fun next(): String {
            while (current != -1 && current.toChar().isWhitespace()) current = reader.read()
            require(current != -1) { "STL обрывается до конца модели" }
            token.clear()
            while (current != -1 && !current.toChar().isWhitespace()) {
                require(token.length < 128) { "Некорректное значение в STL" }
                token.append(current.toChar())
                current = reader.read()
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
                current = reader.read()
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

        fun add(facet: FloatArray) {
            require(facet.all { it.isFinite() && abs(it) <= 1e15f }) { "Некорректное число в STL" }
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
            if (magnitude == 0.0) return // Degenerate facets have no surface.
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
        }

        private fun flush() {
            output.write(chunk.array(), 0, chunk.position())
            chunk.clear()
        }

        fun finish(): StlMesh {
            require(count > 0) { "В STL нет видимых граней" }
            flush()
            return StlMesh(count, min, max)
        }
    }
}

private fun Int.formatTriangleCount(): String = java.text.NumberFormat.getIntegerInstance().format(this)
