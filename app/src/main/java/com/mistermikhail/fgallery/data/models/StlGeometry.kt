package com.mistermikhail.fgallery.data.models

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** The interleaved POSITION / NORMAL stream already produced for the STL preview. */
internal class StlGeometry(private val vertices: ByteBuffer, val vertexCount: Int) {
    val triangleCount: Int get() = vertexCount / 3

    fun pointPositions(checkActive: () -> Unit): ByteBuffer {
        val points = ByteBuffer.allocateDirect(vertexCount * POSITION_BYTES).order(ByteOrder.nativeOrder())
        repeat(vertexCount) { vertex ->
            if (vertex and 1023 == 0) checkActive()
            val offset = vertex * VERTEX_BYTES
            for (axis in 0..2) points.putFloat(vertices.getFloat(offset + axis * Float.SIZE_BYTES))
        }
        points.flip()
        return points
    }

    fun position(triangle: Int, corner: Int, axis: Int): Float =
        vertices.getFloat((triangle * 3 + corner) * VERTEX_BYTES + axis * Float.SIZE_BYTES)

    fun normal(triangle: Int, axis: Int): Float =
        vertices.getFloat(triangle * 3 * VERTEX_BYTES + (axis + 3) * Float.SIZE_BYTES)

    companion object {
        const val POSITION_BYTES = 3 * Float.SIZE_BYTES
        const val VERTEX_BYTES = 2 * POSITION_BYTES
    }
}

internal data class StlCoordinates(val x: Float, val y: Float, val z: Float, val scale: Float) {
    fun center(axis: Int): Float = when (axis) {
        0 -> x
        1 -> y
        else -> z
    }

    fun position(mesh: StlGeometry, triangle: Int, corner: Int, axis: Int): Float =
        ((mesh.position(triangle, corner, axis).toDouble() - center(axis)) * scale).toFloat()
}

internal fun StlGeometry.normalLines(coordinates: StlCoordinates, checkActive: () -> Unit): ByteBuffer {
    val step = (triangleCount + MAX_NORMALS - 1) / MAX_NORMALS
    val count = (triangleCount + step - 1) / step
    val data = ByteBuffer.allocateDirect(count * 6 * 3 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    val start = FloatArray(3)
    val tip = FloatArray(3)
    val direction = FloatArray(3)
    val side = FloatArray(3)
    for (triangle in 0 until triangleCount step step) {
        checkActive()
        for (axis in 0..2) {
            direction[axis] = normal(triangle, axis)
            start[axis] = (coordinates.position(this, triangle, 0, axis) +
                coordinates.position(this, triangle, 1, axis) +
                coordinates.position(this, triangle, 2, axis)) / 3f + direction[axis] * 0.0008f
            tip[axis] = start[axis] + direction[axis] * 0.055f
        }
        // Choose an axis that is not parallel to the normal for the arrowhead.
        if (abs(direction[0]) < 0.8f) {
            side[0] = 0f
            side[1] = -direction[2]
            side[2] = direction[1]
        } else {
            side[0] = direction[2]
            side[1] = 0f
            side[2] = -direction[0]
        }
        for (value in start) data.putFloat(value)
        for (value in tip) data.putFloat(value)
        for (sign in -1..1 step 2) {
            for (value in tip) data.putFloat(value)
            for (axis in 0..2) data.putFloat(tip[axis] - direction[axis] * 0.016f + side[axis] * 0.009f * sign)
        }
    }
    data.flip()
    return data
}

private const val MAX_NORMALS = 6000
