package com.mistermikhail.fgallery.data.models

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mistermikhail.fgallery.data.GlbHeader
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import org.json.JSONArray
import org.json.JSONObject

internal object GlbPreview {
    private const val JSON_CHUNK = 0x4E4F534A
    private const val BIN_CHUNK = 0x004E4942
    private const val STL_JSON_BYTES = 2048
    private const val MAX_JSON_BYTES = 8_000_000
    private const val MAX_BLOCKS = 16_384
    private const val WEBP_EXTENSION = "EXT_texture_webp"
    private const val WEBP_MIME = "image/webp"
    private val unsupportedExtensions = setOf(
        "KHR_draco_mesh_compression", "EXT_meshopt_compression", "KHR_meshopt_compression",
        "KHR_texture_basisu", "EXT_texture_avif", "MSFT_texture_dds",
    )
    private val supportedRequiredExtensions = setOf(
        "KHR_materials_unlit", "KHR_texture_transform", "KHR_mesh_quantization",
        "KHR_materials_pbrSpecularGlossiness",
        "KHR_materials_clearcoat", "KHR_materials_emissive_strength", "KHR_materials_ior",
        "KHR_materials_sheen", "KHR_materials_specular", "KHR_materials_transmission",
        "KHR_materials_volume", "KHR_lights_punctual", WEBP_EXTENSION,
    )

    /** Returns true when preparation produced a new file, or false to reuse the validated staged GLB. */
    fun prepare(source: ByteBuffer, output: File, limits: ModelLimits, checkActive: () -> Unit): Boolean {
        limits.checkSource(source.remaining().toLong())
        val (json, binary, changedEscapes) = parse(source)
        val views = json.optJSONArray("bufferViews") ?: error("GLB не содержит геометрию")
        require(views.length() in 1..MAX_BLOCKS) { "Слишком много блоков данных GLB" }
        val buffers = json.getJSONArray("buffers")
        require(buffers.length() == 1 && !buffers.getJSONObject(0).has("uri")) { "GLB содержит внешние ресурсы" }
        val buffer = buffers.getJSONObject(0)
        val declaredSize = buffer.getInt("byteLength")
        require(declaredSize in (binary.remaining() - 3)..binary.remaining()) { "Некорректная длина данных GLB" }
        for (index in 0 until views.length()) {
            val view = views.getJSONObject(index)
            val start = view.optInt("byteOffset", 0)
            val length = view.getInt("byteLength")
            require(view.getInt("buffer") == 0 && start >= 0 && length > 0 && start.toLong() + length <= declaredSize) {
                "Некорректный блок данных GLB"
            }
        }

        val changedScene = validateScene(json)
        val geometryViews = validateAccessors(json, views, binary, declaredSize, limits.geometryBytes, checkActive)
        val removedExtras = stripExtras(json)
        val images = json.optJSONArray("images") ?: JSONArray()
        require(images.length() <= 128) { "Слишком много текстур GLB" }
        val changedTextures = normalizeWebpSources(json, images, checkActive)
        val textures = mutableMapOf<Int, Texture>()
        for (index in 0 until images.length()) {
            checkActive()
            val image = images.getJSONObject(index)
            require(!image.has("uri")) { "Поддерживаются только текстуры внутри бинарного блока GLB" }
            val view = image.getInt("bufferView")
            require(view in 0 until views.length() && view !in geometryViews) { "Некорректная текстура GLB" }
            val mime = image.getString("mimeType")
            require(mime == "image/png" || mime == "image/jpeg" || mime == WEBP_MIME) { "Формат текстуры не поддерживается" }
            val texture = textures.getOrPut(view) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(binary.block(views.getJSONObject(view)).asInputStream(), null, bounds)
                require(bounds.outMimeType == mime && bounds.outWidth in 1..16_384 && bounds.outHeight in 1..16_384) {
                    "Повреждённая или слишком большая текстура GLB"
                }
                Texture(mime, bounds.outWidth, bounds.outHeight)
            }
            require(texture.mime == mime) { "Несовместимые форматы текстур GLB" }
        }
        val imageTextures = (0 until images.length()).map { textures.getValue(images.getJSONObject(it).getInt("bufferView")) }
        val textureEdge = textureEdge(imageTextures, limits)
        if (!changedScene && !removedExtras && !changedTextures && !changedEscapes &&
            source.remaining() <= limits.preparedBytes && imageTextures.none { it.needsPng(textureEdge) }) {
            return false
        }
        // Reserve room for updated byte offsets and MIME strings before writing the single BIN chunk.
        val jsonCapacity = json.toString().toByteArray(Charsets.UTF_8).size + 32 * views.length() + 16 * images.length() + 128
        write(output, jsonCapacity, limits.preparedBytes, checkActive) { packed ->
            for (index in 0 until views.length()) {
                checkActive()
                val view = views.getJSONObject(index)
                val bytes = binary.block(view)
                val newOffset = packed.size
                val texture = textures[index]
                if (texture == null || !texture.needsPng(textureEdge)) {
                    packed.copyFrom(bytes)
                } else {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = texture.sample(textureEdge)
                        inPremultiplied = false
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val bitmap = BitmapFactory.decodeStream(bytes.asInputStream(), null, options)
                        ?: error("Не удалось прочитать текстуру GLB")
                    try {
                        checkActive()
                        require(bitmap.width <= textureEdge && bitmap.height <= textureEdge)
                        // Preserve alpha and avoid further losses on material maps.
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, packed)) {
                            "Не удалось подготовить текстуру"
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                view.put("byteOffset", newOffset)
                view.put("byteLength", packed.size - newOffset)
                repeat(padding(packed.size)) { packed.write(0) }
            }
            for (index in 0 until images.length()) {
                val image = images.getJSONObject(index)
                if (textures.getValue(image.getInt("bufferView")).needsPng(textureEdge)) {
                    image.put("mimeType", "image/png")
                }
            }
            buffer.put("byteLength", packed.size)
            json.toString().withLiteralSlashes()
        }
        return true
    }

    /** Filament's core texture slot receives the converted WebP image, including when a fallback exists. */
    private fun normalizeWebpSources(json: JSONObject, images: JSONArray, checkActive: () -> Unit): Boolean {
        var changed = false
        val textures = json.optJSONArray("textures") ?: JSONArray()
        require(textures.length() <= MAX_BLOCKS) { "Слишком много текстур GLB" }
        for (index in 0 until textures.length()) {
            checkActive()
            val texture = textures.getJSONObject(index)
            val extensions = texture.optJSONObject("extensions") ?: continue
            if (!extensions.has(WEBP_EXTENSION)) continue
            val source = extensions.getJSONObject(WEBP_EXTENSION).optInt("source", -1)
            require(source in 0 until images.length() && images.getJSONObject(source).optString("mimeType") == WEBP_MIME) {
                "Некорректная ссылка на WebP-текстуру GLB"
            }
            texture.put("source", source)
            extensions.remove(WEBP_EXTENSION)
            if (extensions.length() == 0) texture.remove("extensions")
            changed = true
        }
        for (key in listOf("extensionsUsed", "extensionsRequired")) {
            val extensions = json.optJSONArray(key) ?: continue
            for (index in extensions.length() - 1 downTo 0) {
                if (extensions.optString(index) != WEBP_EXTENSION) continue
                extensions.remove(index)
                changed = true
            }
            if (extensions.length() == 0) json.remove(key)
        }
        return changed
    }

    private data class Texture(val mime: String, val width: Int, val height: Int) {
        fun needsPng(edge: Int): Boolean = mime == WEBP_MIME || sample(edge) > 1

        fun sample(edge: Int): Int {
            var sample = 1
            while ((maxOf(width, height) + sample - 1) / sample > edge) sample *= 2
            return sample
        }

        fun pixels(edge: Int): Long {
            val sample = sample(edge)
            return ((width + sample - 1) / sample).toLong() * ((height + sample - 1) / sample)
        }
    }

    private fun textureEdge(textures: Collection<Texture>, limits: ModelLimits): Int {
        var edge = limits.textureEdge
        while (textures.sumOf { it.pixels(edge) } > limits.texturePixels && edge > 128) edge /= 2
        require(textures.sumOf { it.pixels(edge) } <= limits.texturePixels) { "Текстуры GLB превышают доступный объём памяти" }
        return edge
    }

    private fun ByteBuffer.block(view: JSONObject): ByteBuffer {
        val offset = view.optInt("byteOffset", 0)
        return duplicate().apply { position(offset); limit(offset + view.getInt("byteLength")) }.slice()
    }

    fun writeStl(source: InputStream, sourceBytes: Long, output: File, limits: ModelLimits, checkActive: () -> Unit) {
        limits.checkSource(sourceBytes)
        write(output, STL_JSON_BYTES, limits.preparedBytes, checkActive) { stream ->
            val mesh = StlMesh.write(source, sourceBytes, stream, limits.stlTriangles, checkActive)
            val min = mesh.min.joinToString(",")
            val max = mesh.max.joinToString(",")
            val count = mesh.triangleCount * 3
            val reduced = mesh.sourceTriangleCount > limits.stlTriangles
            """
            {"asset":{"version":"2.0","extras":{"fgalleryReducedStl":$reduced}},"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0}],
            "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"material":0}]}],
            "materials":[{"doubleSided":true,"pbrMetallicRoughness":{"baseColorFactor":[0.59,0.66,0.75,1],
            "metallicFactor":0,"roughnessFactor":0.8}}],
            "buffers":[{"byteLength":${mesh.byteCount}}],
            "bufferViews":[{"buffer":0,"byteLength":${mesh.byteCount},"byteStride":24,"target":34962}],
            "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":$count,"min":[$min],"max":[$max]},
            {"bufferView":0,"byteOffset":12,"componentType":5126,"type":"VEC3","count":$count}]}
            """.trimIndent()
        }
    }

    /** Reads only the small header of an STL preview generated by this app. */
    fun isReducedStlPreview(source: ByteBuffer): Boolean {
        val data = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        if (data.remaining() < 20 + STL_JSON_BYTES || data.getInt(12) != STL_JSON_BYTES) return false
        data.position(20)
        val json = ByteArray(STL_JSON_BYTES).also { data.get(it) }
        return JSONObject(json.toString(Charsets.UTF_8).trim()).getJSONObject("asset")
            .optJSONObject("extras")?.optBoolean("fgalleryReducedStl") == true
    }

    /** A view of the existing mapped preview, with no second STL parse or vertex copy. */
    fun stlGeometry(source: ByteBuffer): StlGeometry {
        val (json, binary) = parse(source)
        val count = json.getJSONArray("accessors").getJSONObject(0).getInt("count")
        require(count > 0 && count % 3 == 0 && count.toLong() * StlGeometry.VERTEX_BYTES == binary.remaining().toLong())
        return StlGeometry(binary, count)
    }

    private data class ParsedGlb(val json: JSONObject, val binary: ByteBuffer, val changedEscapes: Boolean)

    private fun parse(source: ByteBuffer): ParsedGlb {
        val data = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val size = data.remaining()
        require(size >= 20) { "Недопустимый размер GLB" }
        val prefix = ByteArray(20).also { data.get(it) }
        require(GlbHeader.isValidPrefix(prefix, size.toLong())) { "Поддерживается только целый файл GLB 2.0" }
        val jsonLength = data.getInt(12)
        require(jsonLength <= MAX_JSON_BYTES) { "Слишком сложное описание GLB" }
        val jsonText = ByteArray(jsonLength).also { data.get(it) }.toString(Charsets.UTF_8).trim()
        validateJsonDepth(jsonText)
        val normalizedJson = jsonText.withLiteralSlashes()
        val json = JSONObject(normalizedJson)
        require(json.getJSONObject("asset").getString("version") == "2.0") { "Поддерживается только GLB 2.0" }
        require(data.remaining() >= 8) { "GLB не содержит бинарных данных" }
        val binaryLength = data.int
        require(data.int == BIN_CHUNK && binaryLength == data.remaining() && binaryLength % 4 == 0) {
            "Повреждённый бинарный блок GLB"
        }
        return ParsedGlb(json, data.slice().order(ByteOrder.LITTLE_ENDIAN), normalizedJson !== jsonText)
    }

    /** cgltf uses the raw MIME string for decoder lookup. Android's JSON writer escapes every slash. */
    private fun String.withLiteralSlashes(): String {
        var index = indexOf('\\')
        if (index < 0) return this
        var output: StringBuilder? = null
        var copiedUntil = 0
        while (index < lastIndex) {
            if (this[index] != '\\') {
                index++
                continue
            }
            val escapeLength = when {
                this[index + 1] == '/' -> 2
                this[index + 1] == 'u' && regionMatches(index + 1, "u002f", 0, 5, ignoreCase = true) -> 6
                else -> 0
            }
            if (escapeLength == 0) {
                index += 2
                continue
            }
            val builder = output ?: StringBuilder(length).also { output = it }
            builder.append(this, copiedUntil, index).append('/')
            index += escapeLength
            copiedUntil = index
        }
        return output?.append(this, copiedUntil, length)?.toString() ?: this
    }

    private fun validateJsonDepth(text: String) {
        var depth = 0
        var quoted = false
        var escaped = false
        for (character in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (character == '\\') escaped = true
                else if (character == '"') quoted = false
            } else {
                when (character) {
                    '"' -> quoted = true
                    '{', '[' -> depth++
                    '}', ']' -> depth--
                }
                require(depth in 0..48) { "Слишком сложное описание GLB" }
            }
        }
        require(!quoted && depth == 0) { "Повреждённое описание GLB" }
    }

    private fun validateScene(json: JSONObject): Boolean {
        val used = json.optJSONArray("extensionsUsed") ?: JSONArray()
        val required = json.optJSONArray("extensionsRequired") ?: JSONArray()
        for (index in 0 until used.length()) {
            val extension = used.getString(index)
            require(extension !in unsupportedExtensions) { "Расширение GLB не поддерживается: $extension" }
        }
        for (index in 0 until required.length()) {
            val extension = required.getString(index)
            require(extension in supportedRequiredExtensions) { "Расширение GLB не поддерживается: $extension" }
        }
        val scenes = json.getJSONArray("scenes")
        val selectedScene = json.optInt("scene", 0)
        val scene = scenes.getJSONObject(selectedScene)
        val nodes = json.getJSONArray("nodes")
        val meshCount = json.getJSONArray("meshes").length()
        require(nodes.length() in 1..8192 && meshCount in 1..8192) { "Слишком сложная сцена GLB" }

        val visited = BooleanArray(nodes.length())
        fun visit(index: Int, depth: Int) {
            require(index in visited.indices && !visited[index] && depth <= 64) { "Некорректная иерархия GLB" }
            visited[index] = true
            val node = nodes.getJSONObject(index)
            val children = node.optJSONArray("children") ?: JSONArray()
            for (child in 0 until children.length()) visit(children.getInt(child), depth + 1)
        }
        val roots = scene.getJSONArray("nodes")
        for (root in 0 until roots.length()) visit(roots.getInt(root), 0)
        if (scenes.length() == 1 && selectedScene == 0) return false
        // Filament otherwise includes all scenes in its aggregate world-space bounds.
        json.put("scenes", JSONArray().put(scene))
        json.put("scene", 0)
        return true
    }

    private fun stripExtras(value: Any): Boolean {
        var changed = false
        when (value) {
            is JSONObject -> {
                changed = value.remove("extras") != null
                value.keys().forEach { if (stripExtras(value.get(it))) changed = true }
            }
            is JSONArray -> for (index in 0 until value.length()) if (stripExtras(value.get(index))) changed = true
        }
        return changed
    }

    private fun validateAccessors(
        json: JSONObject,
        views: JSONArray,
        binary: ByteBuffer,
        size: Int,
        maxGeometryBytes: Long,
        checkActive: () -> Unit,
    ): Set<Int> {
        val accessors = json.getJSONArray("accessors")
        require(accessors.length() in 1..MAX_BLOCKS) { "Слишком много атрибутов GLB" }
        val geometryViews = mutableSetOf<Int>()
        val accessorBytes = LongArray(accessors.length())
        var geometryBytes = 0L
        fun checkView(index: Int, offset: Int, count: Int, elementSize: Int, strided: Boolean = false) {
            require(index in 0 until views.length() && offset >= 0) { "Некорректный атрибут GLB" }
            val view = views.getJSONObject(index)
            val stride = if (strided) view.optInt("byteStride", elementSize) else elementSize
            require(stride in elementSize..252 && offset.toLong() + (count - 1L) * stride + elementSize <=
                view.getInt("byteLength")) { "Атрибут выходит за пределы блока GLB" }
            geometryViews += index
        }
        for (index in 0 until accessors.length()) {
            val accessor = accessors.getJSONObject(index)
            checkActive()
            val elements = accessor.getInt("count")
            require(elements > 0) { "Некорректный размер атрибута GLB" }
            val component = when (accessor.getInt("componentType")) {
                5120, 5121 -> 1
                5122, 5123 -> 2
                5125, 5126 -> 4
                else -> error("Тип атрибута GLB не поддерживается")
            }
            val elementSize = when (accessor.getString("type")) {
                "SCALAR" -> component
                "VEC2" -> component * 2
                "VEC3" -> component * 3
                "VEC4" -> component * 4
                "MAT2" -> 2 * (component * 2 + padding(component * 2))
                "MAT3" -> 3 * (component * 3 + padding(component * 3))
                "MAT4" -> component * 16
                else -> error("Тип атрибута GLB не поддерживается")
            }
            accessorBytes[index] = elements.toLong() * maxOf(elementSize, Int.SIZE_BYTES)
            geometryBytes += accessorBytes[index]
            require(geometryBytes <= maxGeometryBytes) { "Геометрия GLB превышает доступный объём памяти" }
            if (accessor.has("bufferView")) {
                checkView(accessor.getInt("bufferView"), accessor.optInt("byteOffset"), elements, elementSize, strided = true)
            }
            accessor.optJSONObject("sparse")?.let { sparse ->
                val sparseCount = sparse.getInt("count")
                require(sparseCount in 1..elements) { "Некорректный разреженный атрибут GLB" }
                val indices = sparse.getJSONObject("indices")
                val indexSize = when (indices.getInt("componentType")) {
                    5121 -> 1
                    5123 -> 2
                    5125 -> 4
                    else -> error("Некорректный индекс GLB")
                }
                val values = sparse.getJSONObject("values")
                val indexView = indices.getInt("bufferView")
                val byteOffset = indices.optInt("byteOffset")
                checkView(indexView, byteOffset, sparseCount, indexSize)
                checkView(values.getInt("bufferView"), values.optInt("byteOffset"), sparseCount, elementSize)
                val viewOffset = views.getJSONObject(indexView).optInt("byteOffset")
                val start = viewOffset.toLong() + byteOffset
                require(viewOffset >= 0 && start + sparseCount.toLong() * indexSize <= size)
                var previous = -1
                repeat(sparseCount) { index ->
                    if (index % 1024 == 0) checkActive()
                    val offset = start.toInt() + index * indexSize
                    val value = when (indexSize) {
                        1 -> binary.get(offset).toInt() and 0xff
                        2 -> binary.getShort(offset).toInt() and 0xffff
                        else -> binary.getInt(offset)
                    }
                    require(value > previous && value < elements) { "Некорректный индекс GLB" }
                    previous = value
                }
            }
        }
        validatePrimitiveBudget(json.getJSONArray("meshes"), accessorBytes, maxGeometryBytes, checkActive)
        return geometryViews
    }

    private fun validatePrimitiveBudget(
        meshes: JSONArray,
        accessorBytes: LongArray,
        maxGeometryBytes: Long,
        checkActive: () -> Unit,
    ) {
        var bytes = 0L
        var primitiveCount = 0
        fun reserve(index: Int) {
            require(index in accessorBytes.indices) { "Некорректный атрибут геометрии GLB" }
            bytes += accessorBytes[index]
            require(bytes <= maxGeometryBytes) { "Геометрия GLB превышает доступный объём памяти" }
        }
        fun reserveAttributes(attributes: JSONObject) {
            for (name in attributes.keys()) reserve(attributes.getInt(name))
        }
        for (mesh in 0 until meshes.length()) {
            val primitives = meshes.getJSONObject(mesh).getJSONArray("primitives")
            for (index in 0 until primitives.length()) {
                checkActive()
                require(++primitiveCount <= MAX_BLOCKS) { "Слишком много частей геометрии GLB" }
                val primitive = primitives.getJSONObject(index)
                reserveAttributes(primitive.getJSONObject("attributes"))
                if (primitive.has("indices")) reserve(primitive.getInt("indices"))
                val targets = primitive.optJSONArray("targets") ?: continue
                for (target in 0 until targets.length()) reserveAttributes(targets.getJSONObject(target))
            }
        }
    }

    private fun write(
        destination: File,
        jsonCapacity: Int,
        limit: Int,
        checkActive: () -> Unit,
        binary: (BoundedOutput) -> String,
    ) {
        val jsonSize = jsonCapacity + padding(jsonCapacity)
        val dataStart = 28 + jsonSize
        require(dataStart < limit) { "Описание модели превышает допустимый размер" }
        destination.outputStream().use { file ->
            file.channel.position(dataStart.toLong())
            val packed = BoundedOutput(file.buffered(), limit - dataStart, checkActive)
            val text = binary(packed).toByteArray(Charsets.UTF_8)
            require(text.size <= jsonSize) { "Не удалось сохранить описание модели" }
            repeat(padding(packed.size)) { packed.write(0) }
            packed.flush()
            checkActive()
            file.channel.position(0)
            val header = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x46546C67).putInt(2).putInt(dataStart + packed.size).putInt(jsonSize).putInt(JSON_CHUNK)
            val binHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(packed.size).putInt(BIN_CHUNK)
            file.buffered().use { output ->
                output.write(header.array())
                output.write(text)
                val spaces = ByteArray(8192) { 0x20 }
                var remaining = jsonSize - text.size
                while (remaining > 0) {
                    val count = minOf(spaces.size, remaining)
                    output.write(spaces, 0, count)
                    remaining -= count
                }
                output.write(binHeader.array())
            }
        }
    }

    private fun padding(length: Int): Int = (4 - length % 4) % 4

    private class BoundedOutput(
        out: OutputStream,
        private val limit: Int,
        private val checkActive: () -> Unit,
    ) : FilterOutputStream(out) {
        private val buffer = ByteArray(64 * 1024)
        var size = 0
            private set

        private fun reserve(bytes: Int) {
            require(size.toLong() + bytes <= limit) { "Подготовленная модель превышает допустимый размер" }
            size += bytes
        }

        override fun write(value: Int) {
            reserve(1)
            out.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length)
            out.write(bytes, offset, length)
        }

        fun copyFrom(source: ByteBuffer) {
            while (source.hasRemaining()) {
                checkActive()
                val length = minOf(source.remaining(), buffer.size)
                source.get(buffer, 0, length)
                write(buffer, 0, length)
            }
        }
    }
}

internal fun File.mapModel(limit: Int): ByteBuffer = inputStream().use { input ->
    val size = input.channel.size()
    require(size in 1..limit.toLong()) { "Недопустимый размер файла модели" }
    input.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
}
