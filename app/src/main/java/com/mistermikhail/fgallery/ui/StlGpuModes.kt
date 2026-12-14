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

/** Renderer-thread resources. Mesh modes swap only one material on the loaded STL. */
internal class StlGpuModes(
    private val engine: Engine,
    private val scene: Scene,
    private val asset: FilamentAsset,
    private val resources: Resources,
) {
    private val renderables = engine.renderableManager
    private val entity = asset.renderableEntities.single()
    private val instance = renderables.getInstance(entity)
    private val defaultMaterial = renderables.getMaterialInstanceAt(instance, 0)
    private var faceMaterial: Material? = null
    private var faceInstance: MaterialInstance? = null
    private var vectorMaterial: Material? = null
    private var points: DrawObject? = null
    private var normals: DrawObject? = null
    private var meshShown = true
    val normalsReady: Boolean get() = normals != null

    fun display(mode: StlDisplayMode, size: Float, geometry: StlGeometry?) {
        val showMesh = mode != StlDisplayMode.POINTS
        if (mode == StlDisplayMode.POINTS && points == null) {
            val mesh = checkNotNull(geometry)
            points = createDrawObject(mesh.buffer(), mesh.vertexCount, StlGeometry.VERTEX_BYTES, true)
        }
        val alternate = when (mode) {
            StlDisplayMode.COMBINED -> face(1)
            StlDisplayMode.WIREFRAME -> face(2)
            StlDisplayMode.FACES -> face(3)
            else -> defaultMaterial
        }
        renderables.setMaterialInstanceAt(instance, 0, alternate)
        if (showMesh != meshShown) {
            if (showMesh) scene.addEntity(entity) else scene.removeEntity(entity)
            meshShown = showMesh
        }
        points?.show(mode == StlDisplayMode.POINTS)
        points?.material?.setParameter("size", size)
        normals?.show(mode == StlDisplayMode.NORMALS)
    }

    fun installNormals(buffer: ByteBuffer) {
        if (normals == null) normals = createDrawObject(buffer, buffer.remaining() / 12, 12, false)
    }

    private fun face(mode: Int): MaterialInstance {
        val material = faceInstance ?: loadMaterial(R.raw.stl_faces).let {
            faceMaterial = it
            it.createInstance().also { created -> faceInstance = created }
        }
        material.setParameter("mode", mode)
        return material
    }

    private fun createDrawObject(buffer: ByteBuffer, count: Int, stride: Int, pointCloud: Boolean): DrawObject {
        val material = vectorMaterial ?: loadMaterial(R.raw.stl_vectors).also { vectorMaterial = it }
        val instance = material.createInstance()
        instance.setParameter("tint", 0.21f, 0.66f, 1f, 1f)
        instance.setParameter("size", 3f)
        val vertexBuffer = VertexBuffer.Builder().vertexCount(count).bufferCount(1)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, stride)
            .build(engine)
        vertexBuffer.setBufferAt(engine, 0, buffer)
        val entity = engine.entityManager.create()
        val primitive = if (pointCloud) RenderableManager.PrimitiveType.POINTS else RenderableManager.PrimitiveType.LINES
        RenderableManager.Builder(1)
            .boundingBox(if (pointCloud) asset.boundingBox else Box(0f, 0f, 0f, 1.2f, 1.2f, 1.2f))
            .geometry(0, primitive, vertexBuffer, 0, count)
            .material(0, instance)
            .culling(false).castShadows(false).receiveShadows(false)
            .build(engine, entity)
        if (pointCloud) {
            val transform = engine.transformManager
            val root = transform.getInstance(asset.root)
            // Share the STL's normalization transform with points in model coordinates.
            if (transform.hasComponent(entity)) transform.setParent(transform.getInstance(entity), root)
            else transform.create(entity, root, floatArrayOf(
                1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f,
            ))
        }
        return DrawObject(entity, vertexBuffer, instance)
    }

    private fun loadMaterial(id: Int): Material {
        val bytes = resources.openRawResource(id).use { it.readBytes() }
        val payload = ByteBuffer.allocateDirect(bytes.size)
        payload.put(bytes).flip()
        return Material.Builder().payload(payload, payload.remaining()).build(engine)
    }

    fun destroy() {
        renderables.setMaterialInstanceAt(instance, 0, defaultMaterial)
        normals?.destroy()
        points?.destroy()
        faceInstance?.let(engine::destroyMaterialInstance)
        faceMaterial?.let(engine::destroyMaterial)
        vectorMaterial?.let(engine::destroyMaterial)
    }

    private inner class DrawObject(
        private val entity: Int,
        private val vertices: VertexBuffer,
        val material: MaterialInstance,
    ) {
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
            engine.destroyMaterialInstance(material)
        }
    }
}
