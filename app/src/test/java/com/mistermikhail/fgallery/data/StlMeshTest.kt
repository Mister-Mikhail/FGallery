package com.mistermikhail.fgallery.data

import com.mistermikhail.fgallery.data.models.StlMesh
import com.mistermikhail.fgallery.data.models.ModelLimits
import com.mistermikhail.fgallery.data.models.asInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StlMeshTest {
    @Test fun binaryHeaderMayStartWithSolid() {
        val binary = ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN)
        binary.put("solid binary header".toByteArray())
        binary.position(80)
        binary.putInt(1)
        floatArrayOf(0f, 0f, 0f, -4f, 1f, 0f, 6f, 1f, 0f, 2f, 3f, 0f).forEach { binary.putFloat(it) }
        binary.putShort(0)
        binary.flip()
        assertTriangle(parse(binary))
    }

    @Test fun asciiWhitespaceAndBounds() {
        assertTriangle(parse(ByteBuffer.wrap(ascii.toByteArray())))
    }

    @Test fun truncatedAndNonFiniteInputsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            parse(ByteBuffer.wrap(ascii.substringBefore("endfacet").toByteArray()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse(ByteBuffer.wrap(ascii.replace("-4", "NaN").toByteArray()))
        }
    }

    @Test fun largeBinaryMeshWritesTheCompleteGeometry() {
        val count = 300_000
        val bytes = ByteBuffer.allocate(84 + count * 50).order(ByteOrder.LITTLE_ENDIAN)
        bytes.position(80)
        bytes.putInt(count)
        val facet = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
        floatArrayOf(0f, 0f, 1f, -4f, 1f, 0f, 6f, 1f, 0f, 2f, 3f, 0f).forEach { facet.putFloat(it) }
        repeat(count) { bytes.put(facet.array()) }
        bytes.flip()
        var total = 0L
        val output = object : OutputStream() {
            override fun write(value: Int) { total++ }
            override fun write(buffer: ByteArray, offset: Int, length: Int) { total += length }
        }
        val mesh = StlMesh.write(bytes.duplicate().asInputStream(), bytes.remaining().toLong(),
            output, ModelLimits.standard.stlTriangles) {}
        assertEquals(count, mesh.triangleCount)
        assertEquals(72L * count, total)
        assertArrayEquals(floatArrayOf(6f, 3f, 0f), mesh.max, 0f)
        total = 0L
        val preview = StlMesh.write(bytes.duplicate().asInputStream(), bytes.remaining().toLong(),
            output, count / 10) {}
        assertEquals(count, preview.sourceTriangleCount)
        assertEquals(count / 10, preview.triangleCount)
        assertEquals(72L * count / 10, total)
        assertArrayEquals(mesh.max, preview.max, 0f)
    }

    private fun parse(data: ByteBuffer): StlMesh =
        StlMesh.write(data.duplicate().asInputStream(), data.remaining().toLong(),
            OutputStream.nullOutputStream(), ModelLimits.standard.stlTriangles) {}

    private fun assertTriangle(mesh: StlMesh) {
        assertEquals(1, mesh.triangleCount)
        assertArrayEquals(floatArrayOf(-4f, 1f, 0f), mesh.min, 0f)
        assertArrayEquals(floatArrayOf(6f, 3f, 0f), mesh.max, 0f)
        assertEquals(72, mesh.byteCount)
    }

    private val ascii = """
        solid example
          facet normal 0 0 1
            outer  loop
              vertex -4 1 0
              vertex 6 1 0
              vertex 2 3 0
            endloop
          endfacet
        endsolid example
    """.trimIndent()
}
