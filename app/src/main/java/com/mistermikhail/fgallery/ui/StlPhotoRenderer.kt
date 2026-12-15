package com.mistermikhail.fgallery.ui

import android.graphics.Bitmap
import android.os.SystemClock
import com.mistermikhail.fgallery.data.models.StlCoordinates
import com.mistermikhail.fgallery.data.models.StlGeometry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

/** Progressive offline rendering of the same mesh and field of view used by the viewer. */
internal fun renderStlPhoto(
    mesh: StlGeometry,
    coordinates: StlCoordinates,
    camera: StlCamera,
    floorHeight: Float,
    settings: StlPhotoSettings,
    checkActive: () -> Unit,
    onFrame: (Bitmap, Int) -> Unit,
) {
    val end = SystemClock.elapsedRealtime() + settings.seconds * 1000L
    fun checkBudget() {
        checkActive()
        if (SystemClock.elapsedRealtime() >= end) throw PhotoTimeElapsed()
    }

    try {
        val scene = PhotoMesh(mesh, coordinates, ::checkBudget)
        val width = (min(camera.aspect, 1.0) * settings.resolution).roundToInt().coerceAtLeast(1)
        val height = (min(1.0 / camera.aspect, 1.0) * settings.resolution).roundToInt().coerceAtLeast(1)
        val cameraRay = PhotoCamera(camera, width, height)
        val random = Random(31)
        val primary = Ray()
        val shadow = Ray()
        val color = FloatArray(3)
        val pixels = IntArray(width * height)
        val red = FloatArray(pixels.size)
        val green = FloatArray(pixels.size)
        val blue = FloatArray(pixels.size)

        // Publish a coarse frame first so even a short run has a useful preview.
        for (y in 0 until height step 4) {
            checkBudget()
            for (x in 0 until width step 4) {
                cameraRay.set(primary, x + 0.5f, y + 0.5f)
                shade(scene, primary, shadow, floorHeight, settings.floor, random, color)
                val value = encoded(color[0], color[1], color[2])
                for (line in y until min(y + 4, height)) {
                    pixels.fill(value, line * width + x, line * width + min(x + 4, width))
                }
            }
        }
        checkActive()
        onFrame(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888), 0)

        var samples = 0
        var lastPresented = 0L
        while (true) {
            samples++
            val reciprocal = 1f / samples
            for (y in 0 until height) {
                checkBudget()
                for (x in 0 until width) {
                    cameraRay.set(primary, x + random.nextFloat(), y + random.nextFloat())
                    shade(scene, primary, shadow, floorHeight, settings.floor, random, color)
                    val index = y * width + x
                    red[index] += color[0]
                    green[index] += color[1]
                    blue[index] += color[2]
                    pixels[index] = encoded(red[index] * reciprocal, green[index] * reciprocal, blue[index] * reciprocal)
                }
            }
            checkActive()
            val now = SystemClock.elapsedRealtime()
            if (now - lastPresented >= 250L) {
                lastPresented = now
                onFrame(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888), samples)
            }
        }
    } catch (_: PhotoTimeElapsed) {
        // The last complete frame remains visible. The acceleration structure and pixel buffers die here.
    }
}

private class PhotoTimeElapsed : RuntimeException(null, null, false, false)

private class PhotoCamera(private val camera: StlCamera, val width: Int, val height: Int) {
    private val forward = Vec(
        (camera.targetX - camera.eyeX).toFloat(),
        (camera.targetY - camera.eyeY).toFloat(),
        (camera.targetZ - camera.eyeZ).toFloat(),
    ).normalized()
    private val right = Vec(-forward.z, 0f, forward.x).normalized()
    private val up = right.cross(forward)
    private val vertical = tan(camera.fov * PI / 360.0).toFloat()
    private val horizontal = vertical * camera.aspect.toFloat()

    fun set(ray: Ray, x: Float, y: Float) {
        val h = (2f * x / width - 1f) * horizontal
        val v = (1f - 2f * y / height) * vertical
        ray.set(camera.eyeX.toFloat(), camera.eyeY.toFloat(), camera.eyeZ.toFloat(),
            forward.x + h * right.x + v * up.x,
            forward.y + h * right.y + v * up.y,
            forward.z + h * right.z + v * up.z)
        // The direction has unit depth along the camera axis, as in the perspective matrix.
        ray.near = camera.near.toFloat()
    }

    private data class Vec(val x: Float, val y: Float, val z: Float) {
        fun normalized(): Vec {
            val length = sqrt(x * x + y * y + z * z)
            return Vec(x / length, y / length, z / length)
        }

        fun cross(other: Vec): Vec = Vec(
            y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x,
        )
    }
}

private class Ray {
    var x = 0f; private set
    var y = 0f; private set
    var z = 0f; private set
    var dx = 0f; private set
    var dy = 0f; private set
    var dz = 0f; private set
    var ix = 0f; private set
    var iy = 0f; private set
    var iz = 0f; private set
    var near = 0.0001f

    fun set(x: Float, y: Float, z: Float, dx: Float, dy: Float, dz: Float) {
        this.x = x
        this.y = y
        this.z = z
        this.dx = dx
        this.dy = dy
        this.dz = dz
        ix = inverse(dx)
        iy = inverse(dy)
        iz = inverse(dz)
    }

    private fun inverse(value: Float): Float = if (abs(value) < 1e-20f) 1e20f else 1f / value
}

/** Median-split BVH. Leaves index existing STL triangles rather than copying their vertices. */
private class PhotoMesh(
    val mesh: StlGeometry,
    private val coordinates: StlCoordinates,
    checkBudget: () -> Unit,
) {
    private val order = IntArray(mesh.triangleCount) { it }
    private val capacity = 2 * (mesh.triangleCount / (LEAF / 2) + 1)
    private val bounds = FloatArray(capacity * 6)
    private val first = IntArray(capacity)
    private val size = IntArray(capacity)
    private val stack = IntArray(64)
    private var nodes = 0
    var hitTriangle = -1
        private set

    init {
        build(0, order.size, checkBudget)
    }

    fun intersect(ray: Ray, limit: Float, any: Boolean = false): Float {
        hitTriangle = -1
        var distance = limit
        var depth = 1
        stack[0] = 0
        while (depth > 0) {
            val node = stack[--depth]
            if (!intersectsBounds(node, ray, distance)) continue
            if (size[node] == 0) {
                // Both children were allocated together, before building either subtree.
                val left = first[node]
                stack[depth++] = left + 1
                stack[depth++] = left
                continue
            }
            val start = first[node]
            for (i in start until start + size[node]) {
                val triangle = order[i]
                val hit = intersectsTriangle(triangle, ray)
                if (hit >= ray.near && hit < distance) {
                    hitTriangle = triangle
                    if (any) return hit
                    distance = hit
                }
            }
        }
        return distance
    }

    private fun build(lo: Int, hi: Int, checkBudget: () -> Unit) {
        nodes = 1
        buildNode(0, lo, hi, checkBudget)
    }

    private fun buildNode(node: Int, lo: Int, hi: Int, checkBudget: () -> Unit) {
        val offset = node * 6
        for (axis in 0..2) {
            bounds[offset + axis] = Float.POSITIVE_INFINITY
            bounds[offset + axis + 3] = Float.NEGATIVE_INFINITY
        }
        for (i in lo until hi) {
            if (i and 1023 == 0) checkBudget()
            val tri = order[i]
            for (corner in 0..2) for (axis in 0..2) {
                val position = vertex(tri, corner, axis)
                bounds[offset + axis] = min(bounds[offset + axis], position)
                bounds[offset + axis + 3] = max(bounds[offset + axis + 3], position)
            }
        }
        if (hi - lo <= LEAF) {
            first[node] = lo
            size[node] = hi - lo
            return
        }
        var axis = 0
        for (candidate in 1..2) {
            if (bounds[offset + candidate + 3] - bounds[offset + candidate] >
                bounds[offset + axis + 3] - bounds[offset + axis]) axis = candidate
        }
        val middle = (lo + hi) / 2
        partition(lo, hi, middle, axis, checkBudget)
        val left = nodes
        nodes += 2
        first[node] = left
        buildNode(left, lo, middle, checkBudget)
        buildNode(left + 1, middle, hi, checkBudget)
    }

    private fun partition(lo: Int, hi: Int, middle: Int, axis: Int, checkBudget: () -> Unit) {
        var low = lo
        var high = hi - 1
        while (low < high) {
            checkBudget()
            val pivot = centroid(order[(low + high) / 2], axis)
            var a = low
            var b = high
            while (a <= b) {
                while (centroid(order[a], axis) < pivot) a++
                while (centroid(order[b], axis) > pivot) b--
                if (a <= b) {
                    val swap = order[a]
                    order[a++] = order[b]
                    order[b--] = swap
                }
            }
            when {
                middle <= b -> high = b
                middle >= a -> low = a
                else -> return
            }
        }
    }

    private fun centroid(triangle: Int, axis: Int): Float =
        vertex(triangle, 0, axis) + vertex(triangle, 1, axis) + vertex(triangle, 2, axis)

    private fun vertex(triangle: Int, corner: Int, axis: Int): Float =
        coordinates.position(mesh, triangle, corner, axis)

    private fun intersectsBounds(node: Int, ray: Ray, limit: Float): Boolean {
        val offset = node * 6
        val x0 = (bounds[offset] - ray.x) * ray.ix
        val x1 = (bounds[offset + 3] - ray.x) * ray.ix
        val y0 = (bounds[offset + 1] - ray.y) * ray.iy
        val y1 = (bounds[offset + 4] - ray.y) * ray.iy
        val z0 = (bounds[offset + 2] - ray.z) * ray.iz
        val z1 = (bounds[offset + 5] - ray.z) * ray.iz
        return maxOf(ray.near, min(x0, x1), min(y0, y1), min(z0, z1)) <=
            minOf(limit, max(x0, x1), max(y0, y1), max(z0, z1))
    }

    private fun intersectsTriangle(tri: Int, ray: Ray): Float {
        val x = vertex(tri, 0, 0)
        val y = vertex(tri, 0, 1)
        val z = vertex(tri, 0, 2)
        val ax = vertex(tri, 1, 0) - x
        val ay = vertex(tri, 1, 1) - y
        val az = vertex(tri, 1, 2) - z
        val bx = vertex(tri, 2, 0) - x
        val by = vertex(tri, 2, 1) - y
        val bz = vertex(tri, 2, 2) - z
        val px = ray.dy * bz - ray.dz * by
        val py = ray.dz * bx - ray.dx * bz
        val pz = ray.dx * by - ray.dy * bx
        val determinant = ax * px + ay * py + az * pz
        if (abs(determinant) < 1e-12f) return -1f
        val inv = 1f / determinant
        val tx = ray.x - x
        val ty = ray.y - y
        val tz = ray.z - z
        val u = (tx * px + ty * py + tz * pz) * inv
        if (u < 0f || u > 1f) return -1f
        val qx = ty * az - tz * ay
        val qy = tz * ax - tx * az
        val qz = tx * ay - ty * ax
        val v = (ray.dx * qx + ray.dy * qy + ray.dz * qz) * inv
        if (v < 0f || u + v > 1f) return -1f
        return (bx * qx + by * qy + bz * qz) * inv
    }

    private companion object {
        const val LEAF = 12
    }
}

private fun shade(
    scene: PhotoMesh, ray: Ray, shadow: Ray, floorHeight: Float, floorMode: StlPhotoFloor,
    random: Random, color: FloatArray,
) {
    val floorHit = if (floorMode == StlPhotoFloor.OFF || ray.dy >= -0.0001f) Float.POSITIVE_INFINITY
        else ((floorHeight - ray.y) / ray.dy).takeIf { it > ray.near } ?: Float.POSITIVE_INFINITY
    val distance = scene.intersect(ray, floorHit)
    val triangle = scene.hitTriangle
    if (!distance.isFinite()) {
        val glow = (0.25f + 0.35f * (ray.dy + 0.5f)).coerceIn(0.06f, 0.65f)
        color[0] = glow * 0.55f
        color[1] = glow * 0.63f
        color[2] = glow * 0.78f
        return
    }
    val x = ray.x + distance * ray.dx
    val y = ray.y + distance * ray.dy
    val z = ray.z + distance * ray.dz
    var nx = if (triangle >= 0) scene.mesh.normal(triangle, 0) else 0f
    var ny = if (triangle >= 0) scene.mesh.normal(triangle, 1) else 1f
    var nz = if (triangle >= 0) scene.mesh.normal(triangle, 2) else 0f
    if (ray.dx * nx + ray.dy * ny + ray.dz * nz > 0f) {
        nx = -nx; ny = -ny; nz = -nz
    }

    // Sample a rectangular studio light. Averaging the shadow rays produces soft penumbrae.
    val lx = -2f + random.nextFloat() * 2f - x
    val ly = 3.5f - y
    val lz = 1.5f + random.nextFloat() * 2f - z
    val length = sqrt(lx * lx + ly * ly + lz * lz)
    val nDotL = max(0f, (nx * lx + ny * ly + nz * lz) / length)
    shadow.set(x + nx * 0.0005f, y + ny * 0.0005f, z + nz * 0.0005f, lx, ly, lz)
    val lit = nDotL > 0f && scene.intersect(shadow, 1f, any = true) >= 1f
    val diffuse = 0.14f + 0.10f * max(0f, ny) + if (lit) nDotL * 0.88f else 0f
    val viewLength = sqrt(ray.dx * ray.dx + ray.dy * ray.dy + ray.dz * ray.dz)
    val hx = lx / length - ray.dx / viewLength
    val hy = ly / length - ray.dy / viewLength
    val hz = lz / length - ray.dz / viewLength
    val halfLength = max(sqrt(hx * hx + hy * hy + hz * hz), 1e-6f)
    val highlight = if (lit) 0.46f * max(0f, (hx * nx + hy * ny + hz * nz) / halfLength).pow(40f) else 0f

    if (triangle >= 0) {
        color[0] = 0.036f * diffuse + highlight
        color[1] = 0.29f * diffuse + highlight
        color[2] = 0.66f * diffuse + highlight
    } else {
        val grid = floorMode == StlPhotoFloor.GRID && (floor(x / 0.25f).toInt() + floor(z / 0.25f).toInt()) % 2 != 0
        val base = if (grid) 0.30f else 0.51f
        color[0] = base * diffuse
        color[1] = base * diffuse
        color[2] = base * diffuse
    }
}

private val srgb = IntArray(4096) { index ->
    val value = index / 4095f
    ((if (value <= 0.0031308f) 12.92f * value else 1.055f * value.pow(1f / 2.4f) - 0.055f) * 255f).roundToInt()
}

private fun encoded(red: Float, green: Float, blue: Float): Int =
    0xff000000.toInt() or (srgb[(red.coerceIn(0f, 1f) * 4095f).toInt()] shl 16) or
        (srgb[(green.coerceIn(0f, 1f) * 4095f).toInt()] shl 8) or srgb[(blue.coerceIn(0f, 1f) * 4095f).toInt()]
