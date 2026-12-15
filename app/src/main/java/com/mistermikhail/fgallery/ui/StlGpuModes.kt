package com.mistermikhail.fgallery.ui

import android.content.res.Resources
import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.VertexBuffer
import com.google.android.filament.gltfio.FilamentAsset
import com.mistermikhail.fgallery.R
import com.mistermikhail.fgallery.data.models.StlGeometry
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Renderer-thread resources. The live STL modes keep the glTF asset and its camera. */
internal class StlGpuModes(
    private val engine: Engine,
    private val scene: Scene,
    asset: FilamentAsset,
    private val resources: Resources,
    private val floorHeight: Float,
) {
    private val renderables = engine.renderableManager
    private val mesh = renderables.getInstance(asset.renderableEntities.single())
    private val defaultMaterial = renderables.getMaterialInstanceAt(mesh, 0)
    private val materials = mutableMapOf<Int, Material>()
    private val instances = mutableMapOf<Int, MaterialInstance>()
    private var normals: DrawObject? = null
    private var floor: DrawObject? = null
    val normalsReady: Boolean get() = normals != null

    fun display(mode: StlDisplayMode, floorMode: StlPhotoFloor): Boolean {
        val studio = mode == StlDisplayMode.PHOTO
        val showFloor = studio && floorMode != StlPhotoFloor.OFF
        val surface = if (studio) material(R.raw.stl_studio) else material(R.raw.stl_faces).apply {
            setParameter("mode", when (mode) {
                StlDisplayMode.COMBINED -> 1
                StlDisplayMode.WIREFRAME -> 2
                StlDisplayMode.FACES -> 3
                else -> 0
            })
        }
        renderables.setMaterialInstanceAt(mesh, 0, surface)
        renderables.setCastShadows(mesh, showFloor)
        normals?.show(mode == StlDisplayMode.NORMALS)
        if (showFloor) {
            val ground = floor ?: createFloor().also { floor = it }
            material(R.raw.stl_floor).setParameter("grid", floorMode == StlPhotoFloor.GRID)
            ground.show(true)
        } else {
            floor?.show(false)
        }
        return showFloor
    }

    fun installNormals(buffer: ByteBuffer) {
        if (normals != null) return
        val surface = material(R.raw.stl_vectors).apply { setParameter("tint", 1f, 0.58f, 0.08f, 1f) }
        normals = createDrawObject(
            buffer, RenderableManager.PrimitiveType.LINES, surface,
            Box(0f, 0f, 0f, 1.2f, 1.2f, 1.2f), receiveShadows = false,
        )
    }

    private fun createFloor(): DrawObject {
        val edge = 64f
        val plane = ByteBuffer.allocateDirect(6 * StlGeometry.POSITION_BYTES).order(ByteOrder.nativeOrder())
        for ((x, z) in listOf(-edge to -edge, edge to edge, edge to -edge, -edge to -edge, -edge to edge, edge to edge)) {
            plane.putFloat(x).putFloat(floorHeight).putFloat(z)
        }
        plane.flip()
        return createDrawObject(
            plane, RenderableManager.PrimitiveType.TRIANGLES, material(R.raw.stl_floor),
            Box(0f, floorHeight, 0f, edge, 0.001f, edge), receiveShadows = true,
        )
    }

    private fun createDrawObject(
        buffer: ByteBuffer,
        primitive: RenderableManager.PrimitiveType,
        surface: MaterialInstance,
        bounds: Box,
        receiveShadows: Boolean,
    ): DrawObject {
        val stride = StlGeometry.POSITION_BYTES
        val count = buffer.remaining() / stride
        val vertices = VertexBuffer.Builder().vertexCount(count).bufferCount(1)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, stride)
            .build(engine)
        vertices.setBufferAt(engine, 0, buffer)
        val entity = engine.entityManager.create()
        RenderableManager.Builder(1)
            .boundingBox(bounds)
            .geometry(0, primitive, vertices, 0, count)
            .material(0, surface)
            .culling(false).castShadows(false).receiveShadows(receiveShadows)
            .build(engine, entity)
        return DrawObject(entity, vertices)
    }

    private fun material(id: Int): MaterialInstance = instances.getOrPut(id) {
        val bytes = resources.openRawResource(id).use { it.readBytes() }
        val payload = ByteBuffer.allocateDirect(bytes.size)
        payload.put(bytes).flip()
        val material = Material.Builder().payload(payload, payload.remaining()).build(engine)
        materials[id] = material
        material.createInstance()
    }

    fun destroy() {
        renderables.setMaterialInstanceAt(mesh, 0, defaultMaterial)
        normals?.destroy()
        floor?.destroy()
        instances.values.forEach(engine::destroyMaterialInstance)
        materials.values.forEach(engine::destroyMaterial)
    }

    private inner class DrawObject(private val entity: Int, private val vertices: VertexBuffer) {
        private var shown = false

        fun show(show: Boolean) {
            if (show == shown) return
            if (show) scene.addEntity(entity) else scene.removeEntity(entity)
            shown = show
        }

        fun destroy() {
            show(false)
            engine.destroyEntity(entity)
            engine.entityManager.destroy(entity)
            engine.destroyVertexBuffer(vertices)
        }
    }
}
