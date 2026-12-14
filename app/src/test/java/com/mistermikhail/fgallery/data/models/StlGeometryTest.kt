package com.mistermikhail.fgallery.data.models

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StlGeometryTest {
    @Test fun pointCloudPreservesPositionsWithoutUploadingNormals() {
        val points = triangles(1).pointPositions {}
        assertEquals(9 * Float.SIZE_BYTES, points.remaining())
        assertArrayEquals(
            floatArrayOf(0f, 0f, 0f, 3f, 0f, 0f, 0f, 3f, 0f),
            FloatArray(9) { points.getFloat() },
            0f,
        )
    }

    @Test fun normalArrowUsesFaceCentroidAndStoredDirection() {
        val mesh = triangles(1)
        val lines = mesh.normalLines(StlCoordinates(0f, 0f, 0f, 1f)) {}
        assertEquals(6 * 3 * Float.SIZE_BYTES, lines.remaining())
        assertEquals(1f, lines.getFloat(), 0.0001f)
        assertEquals(1f, lines.getFloat(), 0.0001f)
        assertEquals(0.0008f, lines.getFloat(), 0.0001f)
        assertEquals(1f, lines.getFloat(), 0.0001f)
        assertEquals(1f, lines.getFloat(), 0.0001f)
        assertEquals(0.0558f, lines.getFloat(), 0.0001f)
    }

    @Test fun denseMeshCapsNormalArrowsAndSupportsCancellation() {
        val mesh = triangles(12_001)
        val coordinates = StlCoordinates(0f, 0f, 0f, 1f)
        val lines = mesh.normalLines(coordinates) {}
        assertEquals(4001 * 6 * 3 * Float.SIZE_BYTES, lines.remaining())
        var checks = 0
        assertThrows(CancellationException::class.java) {
            mesh.normalLines(coordinates) {
                if (++checks == 5) throw CancellationException()
            }
        }
        assertEquals(5, checks)
    }

    private fun triangles(count: Int): StlGeometry {
        val data = ByteBuffer.allocate(count * 3 * StlGeometry.VERTEX_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val vertexPositions = arrayOf(floatArrayOf(0f, 0f), floatArrayOf(3f, 0f), floatArrayOf(0f, 3f))
        repeat(count) {
            for ((x, y) in vertexPositions) {
                data.putFloat(x).putFloat(y).putFloat(0f)
                data.putFloat(0f).putFloat(0f).putFloat(1f)
            }
        }
        data.flip()
        return StlGeometry(data, count * 3)
    }
}
