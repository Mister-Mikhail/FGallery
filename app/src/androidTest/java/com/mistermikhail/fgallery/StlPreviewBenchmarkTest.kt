package com.mistermikhail.fgallery

import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import com.mistermikhail.fgallery.data.MediaItem
import com.mistermikhail.fgallery.data.MediaKind
import com.mistermikhail.fgallery.ui.ModelViewer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.junit.Rule
import org.junit.Test

/** The same fixtures and timing loop run against QA88 and the candidate. */
class StlPreviewBenchmarkTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun smallColdStl() = open("small", 2, 3)

    @Test fun heavyColdStl() = open("heavy", 800, 625)

    private fun open(label: String, columns: Int, rows: Int) {
        val file = File.createTempFile("stl-benchmark-", ".stl", rule.activity.cacheDir)
        try {
            writeBenchmarkStl(file, columns, rows)
            val item = MediaItem(
                id = 1, uri = Uri.fromFile(file), name = file.name, mimeType = "model/stl",
                kind = MediaKind.MODEL, dateTakenMillis = 0, width = 0, height = 0,
                durationMillis = 0, album = "Tests", relativePath = "", sizeBytes = file.length(),
                dateModifiedMillis = file.lastModified(),
            )
            val before = Debug.getPss()
            val peak = AtomicLong(before)
            val finished = AtomicBoolean(false)
            val sampler = thread(name = "STL PSS sampling") {
                while (!finished.get()) {
                    peak.accumulateAndGet(Debug.getPss(), ::maxOf)
                    SystemClock.sleep(100)
                }
            }
            try {
                val started = SystemClock.elapsedRealtime()
                rule.setContent { ModelViewer(item, {}) }
                rule.waitUntil(60_000) {
                    rule.onAllNodesWithTag("model-ready").fetchSemanticsNodes().isNotEmpty() ||
                        rule.onAllNodesWithTag("model-error").fetchSemanticsNodes().isNotEmpty()
                }
                val time = SystemClock.elapsedRealtime() - started
                rule.onNodeWithTag("model-ready").assertIsDisplayed()
                peak.accumulateAndGet(Debug.getPss(), ::maxOf)
                Log.i("FGallery3DQA", "stl_open,fixture=$label,triangles=${columns * rows * 2}," +
                    "open_ms=$time,baseline_pss_kib=$before,peak_pss_kib=${peak.get()}," +
                    "peak_delta_kib=${peak.get() - before}")
            } finally {
                finished.set(true)
                sampler.join()
            }
        } finally {
            file.delete()
        }
    }
}

internal fun writeBenchmarkStl(file: File, columns: Int, rows: Int) {
    val header = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(80)
        putInt(columns * rows * 2)
    }
    val buffer = ByteBuffer.allocate(48 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    fun vertex(x: Int, y: Int) {
        buffer.putFloat(x.toFloat()).putFloat(y.toFloat()).putFloat(0f)
    }
    fun normal() { buffer.putFloat(0f).putFloat(0f).putFloat(1f) }
    file.outputStream().buffered().use { output ->
        output.write(header.array())
        for (y in 0 until rows) for (x in 0 until columns) {
            if (buffer.remaining() < 100) {
                output.write(buffer.array(), 0, buffer.position())
                buffer.clear()
            }
            normal()
            vertex(x, y); vertex(x + 1, y); vertex(x + 1, y + 1)
            buffer.putShort(0)
            normal()
            vertex(x, y); vertex(x + 1, y + 1); vertex(x, y + 1)
            buffer.putShort(0)
        }
        output.write(buffer.array(), 0, buffer.position())
    }
}
