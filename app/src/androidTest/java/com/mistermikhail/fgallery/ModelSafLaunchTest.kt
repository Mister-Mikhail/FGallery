package com.mistermikhail.fgallery

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.mistermikhail.fgallery.data.DocumentLibrary
import com.mistermikhail.fgallery.data.MediaKind
import com.mistermikhail.fgallery.data.ModelFormat
import com.mistermikhail.fgallery.data.StorageAccess
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ModelSafLaunchTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun systemRegistersMimeOnlyAndOpaqueModelIntents() {
        fun candidates(path: String?, type: String?) = context.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_VIEW).setDataAndType(path?.let(Uri::parse), type),
            PackageManager.MATCH_DEFAULT_ONLY,
        ).filter { it.activityInfo.packageName == context.packageName }.map { it.activityInfo.name }
        val association = "${context.packageName}.ModelFileAssociation"
        val mimeTypes = listOf(
            "model/stl", "application/vnd.ms-pki.stl",
            "model/gltf-binary", "application/x-glb", "application/glb", "model/glb",
        )
        val opaque = "content://com.sec.android.app.myfiles.FileProvider/document/42"
        for (type in mimeTypes) {
            assertEquals(listOf(association), candidates(null, type))
            assertEquals(listOf(association), candidates(opaque, type))
        }
        assertEquals(listOf(association), candidates(null, "application/octet-stream"))
        assertEquals(listOf(association), candidates(opaque, "application/octet-stream"))
        val documents = "content://com.android.externalstorage.documents/document/"
        assertEquals(listOf(association), candidates(documents + "primary%3ADownload%2Fpart.v2.stl", "text/plain"))
        assertEquals(listOf(association), candidates(documents + "primary%3ADownload%2Fscene.glb", null))
        assertEquals(listOf(association),
            candidates(documents + "primary%3ADownload%2Fscene.glb", "model/gltf-binary"))
        assertEquals(listOf(association), candidates(documents + "primary%3ADownload%2Fbike.FBX.glb", "application/x-fbx"))
        assertTrue(candidates(null, "application/x-fbx").isEmpty())
        assertTrue(candidates(opaque, "application/x-fbx").isEmpty())
        assertTrue(candidates(documents + "primary%3ADownload%2Fbike.fbx", "application/x-fbx").isEmpty())
        assertTrue(candidates(documents + "primary%3ADownload%2Farchive.zip", "application/zip").isEmpty())
        val downloads = "file:///storage/emulated/0/Download/"
        assertEquals(listOf(association), candidates(downloads + "Bike%201.FBX.glb", null))
        assertEquals(listOf(association), candidates(downloads + "Bike%201.FBX.glb", "application/x-fbx"))
        assertEquals(listOf(association), candidates(downloads + "bike.GlB", null))
        assertEquals(listOf(association), candidates(documents + "primary%3ADownload%2Fscene.gLb", "application/unknown"))
        assertEquals(listOf(association), candidates(opaque, "application/x-gltf-binary"))
        assertEquals(listOf(association), candidates(downloads + "part.STL", "application/unknown"))
        assertTrue(candidates(downloads + "bike.fbx", "application/x-fbx").isEmpty())
        assertTrue(candidates(downloads + "file.zip", null).isEmpty())
        assertTrue(candidates("https://example.com/scene.glb", "model/gltf-binary").isEmpty())
    }

    @Test fun opaqueOctetStreamOpensGlbAndStlByProviderDisplayName() {
        val glb = File.createTempFile("external-model-", ".bin", context.cacheDir)
        val stl = File.createTempFile("external-model-", ".bin", context.cacheDir)
        val onboarding = context.getSharedPreferences("fgallery_onboarding", 0)
        val onboardingCompleted = onboarding.getBoolean("access_wizard_completed", false)
        try {
            writeTexturedModelFixture(glb)
            val triangle = ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN)
            triangle.position(80)
            triangle.putInt(1)
            floatArrayOf(0f, 0f, 1f, -3f, -2f, 0f, 3f, -2f, 0f, 0f, 2f, 0f).forEach { triangle.putFloat(it) }
            triangle.putShort(0)
            stl.writeBytes(triangle.array())
            onboarding.edit().putBoolean("access_wizard_completed", true).commit()

            for ((file, displayName) in listOf(glb to "Сцена.glb", stl to "Деталь.stl")) {
                val original = file.readBytes()
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, displayName)
                assertTrue(uri.path.orEmpty().endsWith(".bin"))
                val external = Intent(Intent.ACTION_VIEW).setPackage(context.packageName)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (file == stl) {
                    external.type = "application/octet-stream"
                    external.clipData = ClipData.newRawUri(displayName, uri)
                } else {
                    external.setDataAndType(uri, "application/octet-stream")
                }
                ActivityScenario.launch<MainActivity>(external).use {
                    rule.waitUntil(22_000) { rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() }
                    rule.onNodeWithText(displayName).assertIsDisplayed()
                }
                assertArrayEquals(original, file.readBytes())
            }
        } finally {
            onboarding.edit().putBoolean("access_wizard_completed", onboardingCompleted).commit()
            glb.delete()
            stl.delete()
        }
    }

    @Test fun sharedModelWithARecognizedMimeOpensWithoutAViewIntent() {
        val file = File.createTempFile("shared-model-", ".bin", context.cacheDir)
        val name = "Поделились моделью.GlB"
        writeTexturedModelFixture(file)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, name)
        val onboarding = context.getSharedPreferences("fgallery_onboarding", 0)
        val wasCompleted = onboarding.getBoolean("access_wizard_completed", false)
        try {
            onboarding.edit().putBoolean("access_wizard_completed", true).commit()
            val send = Intent(Intent.ACTION_SEND).setPackage(context.packageName).apply {
                type = "model/x-glb"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val candidates = context.packageManager.queryIntentActivities(send, PackageManager.MATCH_DEFAULT_ONLY)
            assertEquals(listOf("${context.packageName}.ModelFileAssociation"), candidates.map { it.activityInfo.name })
            val arbitraryBinary = Intent(send).setType("application/octet-stream")
            assertTrue(context.packageManager.queryIntentActivities(arbitraryBinary, PackageManager.MATCH_DEFAULT_ONLY).isEmpty())
            ActivityScenario.launch<MainActivity>(send).use {
                rule.waitUntil(22_000) { rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithText(name).assertIsDisplayed()
            }
        } finally {
            onboarding.edit().putBoolean("access_wizard_completed", wasCompleted).commit()
            file.delete()
        }
    }

    @Test fun galleryPickerOpensGlbWithOpaqueUriAndGenericProviderType() {
        val file = File.createTempFile("picked-model-", ".bin", context.cacheDir)
        val onboarding = context.getSharedPreferences("fgallery_onboarding", 0)
        val onboardingCompleted = onboarding.getBoolean("access_wizard_completed", false)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val displayName = "Велосипед.FBX.glb"
        writeTexturedModelFixture(file)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, displayName)
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addDataType("*/*")
                addCategory(Intent.CATEGORY_OPENABLE)
            },
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)),
            true,
        )
        try {
            onboarding.edit().putBoolean("access_wizard_completed", true).commit()
            ActivityScenario.launch(MainActivity::class.java).use {
                rule.onNodeWithContentDescription("Меню").performClick()
                rule.onNodeWithText("Открыть 3D-модель").performClick()
                rule.waitUntil(22_000) { rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithText(displayName).assertIsDisplayed()
                assertEquals(1, monitor.hits)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            onboarding.edit().putBoolean("access_wizard_completed", onboardingCompleted).commit()
            file.delete()
        }
    }

    @Test fun safImportAndExternalViewOpenModelOutsideCatalog() {
        val file = File(context.cacheDir, "external-model.glb")
        writeTexturedModelFixture(file)
        val provider = ComponentName(context, TestDriveProvider::class.java)
        val manager = context.packageManager
        val initialState = manager.getComponentEnabledSetting(provider)
        manager.setComponentEnabledSetting(provider, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        val prefs = context.getSharedPreferences("fgallery_documents", 0)
        val imported = prefs.getStringSet("uris", null)?.toSet()
        val tree = DocumentsContract.buildTreeDocumentUri("com.mistermikhail.fgallery.test.drives", "root")
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, "root")
        val name = "test-view-${System.nanoTime()}.glb"
        val source = StorageAccess.create(context, parent.toString(), name, ModelFormat.GLB.mimeType)
        val onboarding = context.getSharedPreferences("fgallery_onboarding", 0)
        val onboardingCompleted = onboarding.getBoolean("access_wizard_completed", false)
        try {
            requireNotNull(context.contentResolver.openOutputStream(source)).use {
                file.inputStream().use { input -> input.copyTo(it) }
            }
            val library = DocumentLibrary(context)
            library.add(listOf(source))
            val saved = runBlocking { library.load().single { it.uri == source } }
            assertEquals(MediaKind.MODEL, saved.kind)
            // Open the external URI without relying on the imported catalogue record.
            prefs.edit().putStringSet("uris", imported).commit()
            onboarding.edit().putBoolean("access_wizard_completed", true).commit()
            val external = Intent(Intent.ACTION_VIEW).setPackage(context.packageName)
                .setDataAndType(source, ModelFormat.GLB.mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ActivityScenario.launch<MainActivity>(external).use {
                rule.waitUntil(22_000) { rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithText(name).assertIsDisplayed()
            }
        } finally {
            prefs.edit().putStringSet("uris", imported).commit()
            onboarding.edit().putBoolean("access_wizard_completed", onboardingCompleted).commit()
            StorageAccess.delete(context, source)
            manager.setComponentEnabledSetting(provider, initialState, PackageManager.DONT_KILL_APP)
            file.delete()
        }
    }
}
