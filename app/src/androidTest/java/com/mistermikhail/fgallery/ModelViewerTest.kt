package com.mistermikhail.fgallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.mistermikhail.fgallery.data.MediaItem
import com.mistermikhail.fgallery.data.MediaKind
import com.mistermikhail.fgallery.data.ModelFormat
import com.mistermikhail.fgallery.data.models.ModelLoadPhase
import com.mistermikhail.fgallery.data.models.ModelPreviewCache
import com.mistermikhail.fgallery.ui.ModelSurface
import com.mistermikhail.fgallery.ui.ModelViewer
import com.mistermikhail.fgallery.ui.StlCamera
import com.mistermikhail.fgallery.ui.StlDisplayMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ModelViewerTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val context get() = rule.activity.applicationContext

    @Test fun glbWithEmbeddedTextureDrawsAndReportsTransformedBounds() {
        val file = File(context.cacheDir, "transformed-textured.glb")
        writeTexturedModelFixture(file)
        val original = file.readBytes()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val item = item(file, uri)
        val startTime = SystemClock.elapsedRealtime()
        val initialPss = Debug.getPss()
        android.util.Log.i("FGallery3DQA", "opening transformed-textured.glb")
        rule.setContent { ModelViewer(item, {}) }
        assertRendered("4 × 3 × 0 м")
        rule.onNodeWithTag("stl-display-mode").assertDoesNotExist()
        android.util.Log.i("FGallery3DQA",
            "fixture=${file.name},open_ms=${SystemClock.elapsedRealtime() - startTime},pss_delta_kib=${Debug.getPss() - initialPss}")
        rule.onNodeWithText("м").performClick()
        rule.onNodeWithText("400 × 300 × 0 см").assertIsDisplayed()
        rule.onNodeWithText("Вписать").performClick()
        rule.onNodeWithText("Сбросить").performClick()
        rule.onNodeWithText("400 × 300 × 0 см").assertIsDisplayed()

        val pngColors = sampleModelColors(wideSample = true)
        val mostOrange = pngColors.maxBy { Color.red(it) - Color.blue(it) }
        assertTrue("Reference PNG frame color is ${Integer.toHexString(mostOrange)}",
            pngColors.any { Color.red(it) > Color.green(it) + 22 && Color.green(it) > Color.blue(it) + 8 })

        val cache = File(context.cacheDir, "model-previews").listFiles().orEmpty().filter { it.extension == "glb" }
        val rendered = runBlocking { ModelPreviewCache.load(context, item, ModelFormat.GLB) }
        val (json, bin) = parse(rendered)
        val view = json.getJSONArray("bufferViews").getJSONObject(3)
        val image = ByteArray(view.getInt("byteLength"))
        bin.position(view.getInt("byteOffset"))
        bin.get(image)
        val png = BitmapFactory.decodeByteArray(image, 0, image.size)
        try {
            assertTrue(png.width <= 2048)
            assertTrue(png.hasAlpha())
            assertTrue(Color.alpha(png.getPixel(png.width / 2, png.height / 2)) in 100..250)
        } finally {
            png.recycle()
        }
        assertEquals(cache.map { it.name }.toSet(),
            File(context.cacheDir, "model-previews").listFiles().orEmpty().filter { it.extension == "glb" }.map { it.name }.toSet())
        assertArrayEquals(original, file.readBytes())
        android.util.Log.i("FGallery3DQA", "fixture=${file.name},cache_bytes=${cache.sumOf(File::length)}")
    }

    @Test fun glbWithRequiredSpecularGlossinessRendersItsTexturedMaterial() {
        val file = File(context.cacheDir, "specular-glossiness.glb")
        writeTexturedModelFixture(
            file,
            material = """{"doubleSided":true,"extensions":{"KHR_materials_pbrSpecularGlossiness":{
                "diffuseTexture":{"index":0},"specularGlossinessTexture":{"index":0},"glossinessFactor":0.8}}}""",
            requiredExtension = "KHR_materials_pbrSpecularGlossiness",
        )
        val original = file.readBytes()
        rule.setContent { ModelViewer(item(file, Uri.fromFile(file)), {}) }
        assertRendered("4 × 3 × 0 м")
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun glbWithEscapedMimeRepacksASmallTexture() {
        val file = File(context.cacheDir, "escaped-png.glb")
        writeTexturedModelFixture(file, textureWidth = 32)
        val data = ByteBuffer.wrap(file.readBytes())
        val (json, bin) = parse(data)
        val binary = ByteArray(bin.remaining()).also { bin.get(it) }
        val name = "part\\/left"
        json.getJSONArray("nodes").getJSONObject(0).put("name", name)
        val escapedJson = json.toString().replace("""image\/png""", """image\u002Fpng""")
        assertTrue(escapedJson.contains("""image\u002Fpng"""))
        writeFixtureGlb(file, escapedJson.toByteArray(Charsets.UTF_8), binary)
        val original = file.readBytes()
        val prepared = runBlocking {
            ModelPreviewCache.load(context, item(file, Uri.fromFile(file)), ModelFormat.GLB)
        }
        val header = prepared.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val jsonBytes = ByteArray(header.getInt(12))
        header.position(20)
        header.get(jsonBytes)
        assertTrue(jsonBytes.toString(Charsets.UTF_8).contains("image/png"))
        assertEquals(name, parse(prepared).first.getJSONArray("nodes").getJSONObject(0).getString("name"))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun glbWithRequiredWebpShowsColorAndPreservesAlpha() {
        val file = File(context.cacheDir, "required-webp.glb")
        writeWebpFixture(file, withFallback = false)
        val original = file.readBytes()
        val model = item(file, Uri.fromFile(file))
        rule.setContent { ModelViewer(model, {}) }
        assertRendered("4 × 3 × 0 м")
        assertPreparedWebp(model, wasRequired = true)
        var colors = IntArray(0)
        try {
            rule.waitUntil(8_000) {
                colors = sampleModelColors(wideSample = true)
                colors.any { color -> Color.blue(color) >= 120 && Color.blue(color) > Color.green(color) + 25 &&
                    Color.green(color) > Color.red(color) + 28 }
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val counts = colors.toList().groupingBy { Integer.toHexString(it) }.eachCount()
            throw AssertionError("Blue model texture was not visible. Frame sample: $counts", failure)
        }
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun glbPrefersWebpOverAnOptionalFallback() {
        val file = File(context.cacheDir, "optional-webp.glb")
        writeWebpFixture(file, withFallback = true)
        assertPreparedWebp(item(file, Uri.fromFile(file)), wasRequired = false)
    }

    private fun assertPreparedWebp(model: MediaItem, wasRequired: Boolean) {
        val prepared = runBlocking { ModelPreviewCache.load(context, model, ModelFormat.GLB) }
        val (json, bin) = parse(prepared)
        val texture = json.getJSONArray("textures").getJSONObject(0)
        assertEquals(1, texture.getInt("source"))
        assertTrue(!texture.has("extensions"))
        assertEquals("KHR_texture_transform", json.getJSONArray("extensionsUsed").getString(0))
        if (wasRequired) assertTrue(!json.has("extensionsRequired"))
        val image = json.getJSONArray("images").getJSONObject(1)
        assertEquals("image/png", image.getString("mimeType"))
        val view = json.getJSONArray("bufferViews").getJSONObject(image.getInt("bufferView"))
        val png = ByteArray(view.getInt("byteLength"))
        bin.position(view.getInt("byteOffset"))
        bin.get(png)
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        try {
            val color = bitmap.getPixel(16, 16)
            assertTrue(Color.alpha(color) in 190..197)
            assertTrue(Color.red(color) in 37..43)
            assertTrue(Color.green(color) in 152..158)
            assertTrue(Color.blue(color) in 236..242)
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeWebpFixture(file: File, withFallback: Boolean) {
        writeTexturedModelFixture(file, material = """{"doubleSided":true,"pbrMetallicRoughness":{
            "baseColorTexture":{"index":0,"extensions":{"KHR_texture_transform":{"offset":[0,0]}}},
            "metallicFactor":0,"roughnessFactor":0.8}}""")
        val (json, bin) = parse(ByteBuffer.wrap(file.readBytes()))
        val original = ByteArray(bin.remaining()).also { bin.get(it) }
        val webp = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.argb(194, 40, 155, 239))
            check(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, webp))
        } finally {
            bitmap.recycle()
        }
        val extension = "EXT_texture_webp"
        val texture = json.getJSONArray("textures").getJSONObject(0)
        if (!withFallback) texture.remove("source")
        texture.put("extensions", JSONObject().put(extension, JSONObject().put("source", 1)))
        json.put("extensionsUsed", JSONArray().put("KHR_texture_transform").put(extension))
        if (!withFallback) json.put("extensionsRequired", JSONArray().put(extension))
        val views = json.getJSONArray("bufferViews")
        json.getJSONArray("images").put(JSONObject().put("mimeType", "image/webp").put("bufferView", views.length()))
        views.put(JSONObject().put("buffer", 0).put("byteOffset", original.size).put("byteLength", webp.size()))
        val bytes = original + webp.toByteArray()
        json.getJSONArray("buffers").getJSONObject(0).put("byteLength", bytes.size)
        writeFixtureGlb(file, json.toString().toByteArray(Charsets.UTF_8), bytes)
    }

    @Test fun goldMetalReflectsEnoughLightToShowItsColor() {
        val file = File(context.cacheDir, "reflective-gold.glb")
        writeTexturedModelFixture(
            file,
            material = """{"doubleSided":true,"pbrMetallicRoughness":{
                "baseColorFactor":[1,0.56,0.05,1],"metallicFactor":1,"roughnessFactor":0.55}}""",
        )
        rule.setContent { ModelViewer(item(file, Uri.fromFile(file)), {}) }
        assertRendered("4 × 3 × 0 м")

        val color = sampleModelCenterColor()
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        assertTrue("Expected visible gold, got RGB $red/$green/$blue",
            red >= 135 && green >= 85 && red >= green + 8 && green >= blue + 20)
    }

    private fun sampleModelCenterColor(): Int {
        val colors = sampleModelColors(wideSample = false)
        val center = 6
        return colors[center * 12 + center]
    }

    private fun sampleModelColors(wideSample: Boolean): IntArray {
        val frame = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        try {
            val copied = CountDownLatch(1)
            var status = PixelCopy.ERROR_UNKNOWN
            rule.runOnIdle {
                val surface = checkNotNull(findModelSurface(rule.activity.window.decorView))
                val x = surface.width / 2
                val y = surface.height / 2
                val halfWidth = if (wideSample) x / 2 else 6
                val halfHeight = if (wideSample) y / 2 else 6
                val rect = Rect(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight)
                PixelCopy.request(surface, rect, frame, { result ->
                    status = result
                    copied.countDown()
                }, Handler(Looper.getMainLooper()))
            }
            assertTrue("Model frame copy timed out", copied.await(5, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status)
            return IntArray(frame.width * frame.height).also { pixels ->
                frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
            }
        } finally {
            frame.recycle()
        }
    }

    private fun findModelSurface(view: View): ModelSurface? {
        if (view is ModelSurface) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findModelSurface(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    @Test fun stlDrawsAndViewerCanLeaveReopenAndRejectAnotherModel() {
        val file = File(context.cacheDir, "flat-shape.stl")
        file.writeText("""
            solid plane
              facet normal 0 0 1
                outer loop
                  vertex -3 -2 0
                  vertex 3 -2 0
                  vertex 0 2 0
                endloop
              endfacet
            endsolid plane
        """.trimIndent())
        val bad = File(context.cacheDir, "truncated.glb").apply { writeBytes("glTF".toByteArray()) }
        val selection = mutableStateOf<MediaItem?>(item(file, Uri.fromFile(file)))
        rule.setContent { selection.value?.let { ModelViewer(it, {}) } }
        assertRendered("6 × 4 × 0 ед. модели")
        rule.runOnIdle { selection.value = item(bad, Uri.fromFile(bad)) }
        rule.waitUntil(12_000) { rule.onAllNodesWithTag("model-error").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Открыть в другом приложении").assertIsDisplayed()
        rule.runOnIdle { selection.value = null }
        rule.waitForIdle()
        rule.runOnIdle { selection.value = item(file, Uri.fromFile(file)) }
        assertRendered("6 × 4 × 0 ед. модели")
    }

    @Test fun allStlModesKeepCameraAndDrawSmallMesh() = withStlFixture(8, 6) { selection, model ->
        checkInteractiveStlModes(96, repetitions = 3)
        checkStlPhoto(triangles = 96, seconds = 8)
        selectStlMode(StlDisplayMode.PHOTO, 96)
        rule.runOnIdle { selection.value = null }
        rule.waitForIdle()
        rule.runOnIdle { selection.value = model }
        assertRendered("8 × 6 × 0 ед. модели", 60_000)
        rule.onNodeWithTag("stl-display-mode")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, StlDisplayMode.SHADED.label))
    }

    @Test fun interactiveModesKeepCameraAndDrawMillionTriangleMesh() = withStlFixture(800, 625) { _, _ ->
        checkInteractiveStlModes(1_000_000, repetitions = 1)
    }

    @Test fun photoModeKeepsCameraAndDrawsMillionTriangleMesh() = withStlFixture(800, 625) { _, _ ->
        checkStlPhoto(triangles = 1_000_000, seconds = 30)
    }

    private fun checkInteractiveStlModes(triangles: Int, repetitions: Int) {
        val initialCamera = captureCamera()
        val firstFrame = sampleStlDisplay()
        assertTrue("The default STL material must show blue", bluePixels(firstFrame) > 20)
        rule.onNodeWithTag("stl-display-mode").performClick()
        rule.onNodeWithText("Точки").assertDoesNotExist()
        rule.onNodeWithTag("stl-mode-SHADED").performClick()
        val gestures = rule.onNodeWithTag("model-gestures")
        gestures.performTouchInput {
            swipe(start = center, end = center + Offset(width * 0.13f, height * 0.08f))
            pinch(
                start0 = center - Offset(width * 0.13f, 0f), end0 = center - Offset(width * 0.18f, height * 0.05f),
                start1 = center + Offset(width * 0.13f, 0f), end1 = center + Offset(width * 0.21f, 0f),
            )
        }
        val adjustedCamera = captureCamera()
        assertNotEquals(initialCamera, adjustedCamera)
        rule.waitUntil(7_500) { changedPixels(firstFrame, sampleStlDisplay()) > firstFrame.size / 20 }
        val cameraFrame = sampleStlDisplay()
        for (mode in StlDisplayMode.entries.filterNot { it == StlDisplayMode.SHADED || it == StlDisplayMode.PHOTO }) {
            selectStlMode(mode, triangles)
            rule.waitUntil("STL frame for $mode", 7_500) {
                changedPixels(cameraFrame, sampleStlDisplay()) > 4
            }
            assertEquals("Camera moved on switching to $mode", adjustedCamera, captureCamera())
        }
        selectStlMode(StlDisplayMode.SHADED, triangles)
        assertEquals("Mode switching changed the camera", adjustedCamera, captureCamera())
        rule.waitUntil(7_500) {
            changedPixels(cameraFrame, sampleStlDisplay()) < cameraFrame.size / 20
        }
        repeat(repetitions) {
            selectStlMode(StlDisplayMode.WIREFRAME, triangles)
            selectStlMode(StlDisplayMode.SHADED, triangles)
        }
        assertEquals("Repeated mode switching changed the camera", adjustedCamera, captureCamera())
    }

    private fun checkStlPhoto(triangles: Int, seconds: Int) {
        selectStlMode(StlDisplayMode.PHOTO, triangles)
        rule.waitUntil("Colored live studio", 10_000) { bluePixels(sampleStlDisplay()) > 20 }
        val liveFrame = sampleStlDisplay()
        val initialCamera = captureCamera()
        rule.onNodeWithTag("model-gestures").performTouchInput {
            swipe(start = center, end = center + Offset(width * 0.12f, height * 0.06f))
        }
        val adjustedCamera = captureCamera()
        assertNotEquals(initialCamera, adjustedCamera)
        rule.waitUntil("Live studio follows camera movement", 7_500) {
            val current = sampleStlDisplay()
            bluePixels(current) > 20 && changedPixels(liveFrame, current) > 20
        }
        rule.onNodeWithTag("stl-photo-frame").assertDoesNotExist()
        if (seconds != 8) {
            rule.onNodeWithContentDescription("Настройки фотореалистичного рендера").performClick()
            rule.onNodeWithText("8 с").performClick()
            rule.onNodeWithText("$seconds с").performClick()
            rule.onNodeWithText("Применить").performClick()
        }
        rule.onNodeWithTag("stl-photo-capture").performClick()
        rule.waitUntil("First STL photo frame", 35_000) {
            rule.onAllNodesWithTag("stl-photo-frame").fetchSemanticsNodes().isNotEmpty()
        }
        Log.i("FGallery3DQA", "stl_photo_frame,triangles=$triangles")
        if (rule.onAllNodesWithTag("stl-photo-stop").fetchSemanticsNodes().isNotEmpty()) {
            rule.onNodeWithTag("stl-photo-stop").performClick()
        }
        rule.onNodeWithTag("stl-photo-close").performClick()
        rule.onNodeWithTag("stl-photo-frame").assertDoesNotExist()
        assertEquals(adjustedCamera, captureCamera())
        selectStlMode(StlDisplayMode.SHADED, triangles)
        assertEquals(adjustedCamera, captureCamera())
    }

    private fun selectStlMode(mode: StlDisplayMode, triangles: Int) {
        val started = SystemClock.elapsedRealtime()
        Log.i("FGallery3DQA", "stl_select,triangles=$triangles,mode=$mode")
        rule.onNodeWithTag("stl-display-mode").performClick()
        rule.onNodeWithTag("stl-mode-${mode.name}").performClick()
        val description = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, mode.label)
        rule.waitUntil("STL mode $mode applied", 20_000) {
            rule.onAllNodes(description).fetchSemanticsNodes().isNotEmpty()
        }
        Log.i("FGallery3DQA", "stl_switch,triangles=$triangles,mode=$mode,ms=${SystemClock.elapsedRealtime() - started}")
    }

    private fun withStlFixture(columns: Int, rows: Int, check: (MutableState<MediaItem?>, MediaItem) -> Unit) {
        val file = File.createTempFile("stl-modes-", ".stl", context.cacheDir)
        try {
            writeBenchmarkStl(file, columns, rows)
            val model = item(file, Uri.fromFile(file))
            val selection = mutableStateOf<MediaItem?>(model)
            rule.setContent { selection.value?.let { ModelViewer(it, {}) } }
            assertRendered("$columns × $rows × 0 ед. модели", 60_000)
            rule.onNodeWithTag("stl-display-mode").assertIsDisplayed()
            rule.onNodeWithTag("stl-display-mode")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, StlDisplayMode.SHADED.label))
            check(selection, model)
        } finally {
            file.delete()
        }
    }

    /** Sample the composited view. On the ANGLE emulator the transient SurfaceView
     * buffer can disappear while PixelCopy requests readback during rapid redraws. */
    private fun sampleStlDisplay(): IntArray {
        var crop = Rect()
        rule.runOnIdle {
            val surface = checkNotNull(findModelSurface(rule.activity.window.decorView))
            val position = IntArray(2)
            surface.getLocationOnScreen(position)
            val x = position[0] + surface.width / 2
            val y = position[1] + surface.height / 2
            val radiusX = surface.width / 4
            val radiusY = surface.height / 4
            crop = Rect(x - radiusX, y - radiusY, x + radiusX, y + radiusY)
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Android 13's emulator can return null from UiAutomation's capture path.
        // Capture the same composed display via SurfaceFlinger in that case.
        val screen = automation.takeScreenshot() ?: ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("screencap -p"),
        ).use { stream ->
            requireNotNull(BitmapFactory.decodeStream(stream)) { "Could not capture the STL viewer display" }
        }
        val bitmap = if (screen.config == Bitmap.Config.HARDWARE) checkNotNull(screen.copy(Bitmap.Config.ARGB_8888, false)) else screen
        try {
            val edge = 144
            return IntArray(edge * edge) { index ->
                val x = crop.left + (2 * (index % edge) + 1) * crop.width() / (2 * edge)
                val y = crop.top + (2 * (index / edge) + 1) * crop.height() / (2 * edge)
                bitmap.getPixel(x, y)
            }
        } finally {
            if (bitmap !== screen) bitmap.recycle()
            screen.recycle()
        }
    }

    private fun captureCamera(): StlCamera {
        val read = CountDownLatch(1)
        var pose: StlCamera? = null
        rule.runOnIdle {
            checkNotNull(findModelSurface(rule.activity.window.decorView)).captureCamera {
                pose = it
                read.countDown()
            }
        }
        assertTrue("Camera snapshot timed out", read.await(5, TimeUnit.SECONDS))
        return checkNotNull(pose)
    }

    private fun bluePixels(frame: IntArray): Int = frame.count { pixel ->
        Color.blue(pixel) >= 55 && Color.blue(pixel) - Color.red(pixel) >= 25 &&
            Color.green(pixel) - Color.red(pixel) >= 10
    }

    private fun changedPixels(before: IntArray, after: IntArray): Int = before.indices.count { i ->
        kotlin.math.abs(Color.red(before[i]) - Color.red(after[i])) > 8 ||
            kotlin.math.abs(Color.green(before[i]) - Color.green(after[i])) > 8 ||
            kotlin.math.abs(Color.blue(before[i]) - Color.blue(after[i])) > 8
    }

    @Test fun glbBeyondTheFormerSizeLimitDrawsTheCompleteMesh() {
        assertLargeModel(ModelFormat.GLB, width = 600, height = 600, bounds = "600 × 600 × 0 м")
    }

    @Test fun binaryStlWithOneMillionTrianglesDrawsTheCompleteMesh() {
        assertLargeModel(ModelFormat.STL, width = 800, height = 625, bounds = "800 × 625 × 0 ед. модели")
    }

    @Test fun binaryStlAboveTheTriangleBudgetDrawsALabeledPreview() {
        val file = File.createTempFile("dense-model-", ".stl", context.cacheDir)
        try {
            writeDenseModel(file, ModelFormat.STL, width = 1000, height = 1001)
            val original = sha256(file)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            rule.setContent { ModelViewer(item(file, uri), {}) }
            rule.waitUntil(50_000) {
                rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() ||
                    rule.onAllNodesWithTag("model-error").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag("model-ready").assertIsDisplayed()
            rule.onNodeWithText("Облегчённое превью STL · часть граней скрыта").assertIsDisplayed()
            assertArrayEquals(original, sha256(file))
        } finally {
            file.delete()
        }
    }

    @Test fun providerWithoutIndexedTimestampReusesAValidatedGlbAndRejectsAStaleCacheEntry() = runBlocking {
        val file = File.createTempFile("model-provider-", ".glb", context.cacheDir)
        try {
            writeDenseModel(file, ModelFormat.GLB, width = 2, height = 3)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val model = item(file, uri).copy(dateModifiedMillis = 0)
            val originalTimestamp = file.lastModified()
            val phases = mutableListOf<ModelLoadPhase>()
            suspend fun load(): ByteArray {
                phases.clear()
                val prepared = ModelPreviewCache.load(context, model, ModelFormat.GLB) { phases += it }
                return ByteArray(prepared.remaining()).also { prepared.get(it) }
            }
            assertArrayEquals(file.readBytes(), load())
            assertEquals(listOf(ModelLoadPhase.READING, ModelLoadPhase.PREPARING), phases)
            assertArrayEquals(file.readBytes(), load())
            assertEquals(listOf(ModelLoadPhase.READING, ModelLoadPhase.CACHE), phases)
            writeDenseModel(file, ModelFormat.GLB, width = 3, height = 2)
            assertEquals(model.sizeBytes, file.length())
            assertTrue(file.setLastModified(originalTimestamp))
            assertArrayEquals(file.readBytes(), load())
            assertEquals(listOf(ModelLoadPhase.READING, ModelLoadPhase.PREPARING), phases)
        } finally {
            file.delete()
        }
        Unit
    }

    private fun assertLargeModel(format: ModelFormat, width: Int, height: Int, bounds: String) {
        val file = File.createTempFile("dense-model-", ".${format.extension}", context.cacheDir)
        try {
            writeDenseModel(file, format, width, height)
            val original = sha256(file)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val model = item(file, uri)
            val started = SystemClock.elapsedRealtime()
            val initialPss = Debug.getPss()
            rule.setContent { ModelViewer(model, {}) }
            assertRendered(bounds, timeoutMillis = 50_000)
            android.util.Log.i("FGallery3DQA",
                "format=$format,bytes=${file.length()},triangles=${width * height * 2}," +
                    "open_ms=${SystemClock.elapsedRealtime() - started},pss_delta_kib=${Debug.getPss() - initialPss}")
            val cached = runBlocking { ModelPreviewCache.load(context, model, format) }
            val (json, _) = parse(cached)
            assertEquals(width * height * 6, json.getJSONArray("accessors").getJSONObject(0).getInt("count"))
            assertArrayEquals(original, sha256(file))
        } finally {
            file.delete()
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.forEachBlock { bytes, count -> digest.update(bytes, 0, count) }
        return digest.digest()
    }

    private fun assertRendered(bounds: String, timeoutMillis: Long = 22_000) {
        rule.waitUntil(timeoutMillis) {
            rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodesWithTag("model-error").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("model-ready").assertIsDisplayed()
        rule.onNodeWithText(bounds).assertIsDisplayed()
        android.util.Log.i("FGallery3DQA", "Filament completed the first GPU frame")
    }

    private fun item(file: File, uri: Uri) = MediaItem(
        id = file.name.hashCode().toLong(),
        uri = uri,
        name = file.name,
        mimeType = "application/octet-stream",
        kind = MediaKind.MODEL,
        dateTakenMillis = 0,
        width = 0,
        height = 0,
        durationMillis = 0,
        album = "Tests",
        relativePath = "",
        sizeBytes = file.length(),
        dateModifiedMillis = file.lastModified(),
    )

    private fun parse(source: ByteBuffer): Pair<JSONObject, ByteBuffer> {
        val data = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val description = ByteArray(data.getInt(12))
        data.position(20)
        data.get(description)
        data.position(data.position() + 8)
        return JSONObject(description.toString(Charsets.UTF_8).trim()) to data.slice()
    }
}

private fun writeDenseModel(file: File, format: ModelFormat, width: Int, height: Int) {
    val triangles = width * height * 2
    val glb = format == ModelFormat.GLB
    val header = if (glb) {
        val bytes = triangles * 72
        val vertices = triangles * 3
        val json = """
            {"asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0}],
            "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"material":0}]}],
            "materials":[{"doubleSided":true}],"buffers":[{"byteLength":$bytes}],
            "bufferViews":[{"buffer":0,"byteLength":$bytes,"byteStride":24,"target":34962}],
            "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":$vertices,
            "min":[0,0,0],"max":[$width,$height,0]},
            {"bufferView":0,"byteOffset":12,"componentType":5126,"type":"VEC3","count":$vertices}]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val padding = (4 - json.size % 4) % 4
        ByteBuffer.allocate(28 + json.size + padding).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67).putInt(2).putInt(capacity() + bytes).putInt(json.size + padding).putInt(0x4E4F534A)
            put(json)
            repeat(padding) { put(0x20) }
            putInt(bytes).putInt(0x004E4942)
        }
    } else {
        ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN).apply { position(80); putInt(triangles) }
    }
    val chunk = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    fun normal() { chunk.putFloat(0f).putFloat(0f).putFloat(1f) }
    fun vertex(x: Int, y: Int) {
        chunk.putFloat(x.toFloat()).putFloat(y.toFloat()).putFloat(0f)
        if (glb) normal()
    }
    file.outputStream().buffered().use { output ->
        output.write(header.array())
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (chunk.remaining() < 144) {
                    output.write(chunk.array(), 0, chunk.position())
                    chunk.clear()
                }
                if (!glb) normal()
                vertex(x, y)
                vertex(x + 1, y)
                vertex(x + 1, y + 1)
                if (!glb) chunk.putShort(0)
                if (!glb) normal()
                vertex(x, y)
                vertex(x + 1, y + 1)
                vertex(x, y + 1)
                if (!glb) chunk.putShort(0)
            }
        }
        output.write(chunk.array(), 0, chunk.position())
    }
}

internal fun writeTexturedModelFixture(
    file: File,
    material: String = """{"doubleSided":true,"alphaMode":"BLEND","pbrMetallicRoughness":{
        "baseColorTexture":{"index":0},"metallicFactor":0,"roughnessFactor":0.8}}""",
    requiredExtension: String? = null,
    textureWidth: Int = 2050,
) {
    val image = ByteArrayOutputStream()
    val bitmap = Bitmap.createBitmap(textureWidth, 8, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.argb(190, 255, 90, 35))
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, image)
    bitmap.recycle()

    val geometry = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN)
    floatArrayOf(0f, 0f, 0f, 2f, 0f, 0f, 1f, 1f, 0f,
        0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f,
        0f, 0f, 1f, 0f, 0.5f, 1f).forEach { geometry.putFloat(it) }
    val binary = 96 + image.size()
    val extensions = requiredExtension?.let {
        """"extensionsUsed":["$it"],"extensionsRequired":["$it"],"""
    }.orEmpty()
    val json = """
        {"asset":{"version":"2.0"},${extensions}"scene":0,"scenes":[{"nodes":[0]}],
        "nodes":[{"translation":[20,5,0],"children":[1]},{"scale":[-2,3,1],"mesh":0}],
        "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"TEXCOORD_0":2},"material":0}]}],
        "materials":[$material],
        "textures":[{"source":0}],"images":[{"bufferView":3,"mimeType":"image/png"}],
        "buffers":[{"byteLength":$binary}],
        "bufferViews":[{"buffer":0,"byteLength":36,"target":34962},
        {"buffer":0,"byteOffset":36,"byteLength":36,"target":34962},
        {"buffer":0,"byteOffset":72,"byteLength":24,"target":34962},
        {"buffer":0,"byteOffset":96,"byteLength":${image.size()}}],
        "accessors":[{"bufferView":0,"componentType":5126,"type":"VEC3","count":3,"min":[0,0,0],"max":[2,1,0]},
        {"bufferView":1,"componentType":5126,"type":"VEC3","count":3},
        {"bufferView":2,"componentType":5126,"type":"VEC2","count":3}]}
    """.trimIndent().toByteArray(Charsets.UTF_8)
    writeFixtureGlb(file, json, geometry.array() + image.toByteArray())
}

private fun writeFixtureGlb(file: File, json: ByteArray, binary: ByteArray) {
    val textPadding = (4 - json.size % 4) % 4
    val binPadding = (4 - binary.size % 4) % 4
    val size = 28 + json.size + textPadding + binary.size + binPadding
    val glb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x46546C67).putInt(2).putInt(size).putInt(json.size + textPadding).putInt(0x4E4F534A).put(json)
    repeat(textPadding) { glb.put(0x20) }
    glb.putInt(binary.size + binPadding).putInt(0x004E4942).put(binary)
    file.writeBytes(glb.array())
}
