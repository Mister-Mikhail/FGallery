package com.mistermikhail.fgallery.data.models

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.mistermikhail.fgallery.data.MediaItem
import com.mistermikhail.fgallery.data.ModelFormat
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class ModelLoadPhase { READING, PREPARING, CACHE }

internal object ModelPreviewCache {
    private const val STL_VERSION = 3
    private const val GLB_VERSION = 4
    private const val DISK_QUOTA = 384_000_000L
    private val preparation = Mutex()

    suspend fun load(
        context: Context,
        item: MediaItem,
        format: ModelFormat,
        onPhase: suspend (ModelLoadPhase) -> Unit = {},
    ): ByteBuffer = withContext(Dispatchers.IO) {
        preparation.withLock {
            val job = currentCoroutineContext()
            val directory = File(context.cacheDir, "model-previews")
            check(directory.isDirectory || directory.mkdirs()) { "Кэш моделей недоступен" }
            directory.listFiles()?.filter { it.extension == "tmp" }?.forEach(File::delete)
            val manager = context.getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(memory)
            val limits = if (manager?.isLowRamDevice == true || memory.totalMem in 1L..3_000_000_000L)
                ModelLimits.lowMemory else ModelLimits.standard
            val cacheVersion = if (format == ModelFormat.GLB) GLB_VERSION else STL_VERSION
            val key = "$cacheVersion|${format.extension}|${limits.textureEdge}|${item.uriKey}"
            val started = SystemClock.elapsedRealtime()
            onPhase(ModelLoadPhase.READING)
            // Resolve a new descriptor even on a cache hit to honor the current URI grant.
            val source = context.contentResolver.openAssetFileDescriptor(item.uri, "r")
                ?: error("Нет доступа к файлу модели")
            source.use { asset ->
                val version = fileVersion(asset)
                val sourceSize = version?.length ?: asset.length.takeIf { it >= 0 } ?: item.sizeBytes
                limits.checkSource(sourceSize)
                val versionedEntry = version?.let { cacheFile(directory, "$key|$it".toByteArray()) }
                if (versionedEntry?.isFile == true) {
                    onPhase(ModelLoadPhase.CACHE)
                    report(format, sourceSize, started, cache = true)
                    return@withLock useEntry(versionedEntry, limits)
                }

                asset.createInputStream().use { input ->
                    if (format == ModelFormat.STL && version != null && versionedEntry != null) {
                        onPhase(ModelLoadPhase.PREPARING)
                        val staged = File.createTempFile("model-", ".tmp", directory)
                        try {
                            GlbPreview.writeStl(input, version.length, staged, limits, job::ensureActive)
                            checkUnchanged(asset, version)
                            job.ensureActive()
                            install(staged, versionedEntry)
                        } finally {
                            staged.delete()
                        }
                        report(format, sourceSize, started, cache = false)
                        return@withLock useEntry(versionedEntry, limits)
                    }

                    val stagedSource = File.createTempFile("source-", ".tmp", directory)
                    try {
                        val digest = MessageDigest.getInstance("SHA-256").apply { update(key.toByteArray()) }
                        val fingerprinted = if (version == null) DigestInputStream(input, digest) else input
                        stage(fingerprinted, stagedSource, limits, job::ensureActive)
                        if (version != null) checkUnchanged(asset, version)
                        val entry = versionedEntry ?: File(directory, "${digest.digest().hex()}.glb")
                        val cacheHit = entry.isFile
                        if (cacheHit) {
                            onPhase(ModelLoadPhase.CACHE)
                        } else {
                            onPhase(ModelLoadPhase.PREPARING)
                            val readingMs = SystemClock.elapsedRealtime() - started
                            prepareEntry(stagedSource, entry, format, limits, job::ensureActive)
                            Log.i("FGallery3D", "format=$format source_read_ms=$readingMs")
                        }
                        report(format, sourceSize, started, cache = cacheHit)
                        useEntry(entry, limits)
                    } finally {
                        stagedSource.delete()
                    }
                }
            }
        }
    }

    private data class FileVersion(
        val device: Long,
        val inode: Long,
        val offset: Long,
        val length: Long,
        val modificationSeconds: Long,
        val modificationNanos: Long,
        val changeSeconds: Long,
        val changeNanos: Long,
    )

    private fun fileVersion(asset: AssetFileDescriptor): FileVersion? {
        val stat = try {
            Os.fstat(asset.fileDescriptor)
        } catch (_: ErrnoException) {
            return null
        }
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_ino <= 0 || stat.st_mtim.tv_sec <= 0) return null
        val offset = asset.startOffset
        val length = asset.declaredLength.takeIf { it >= 0 } ?: stat.st_size - offset
        if (offset < 0 || length <= 0 || offset > stat.st_size || length > stat.st_size - offset) return null
        return FileVersion(stat.st_dev, stat.st_ino, offset, length,
            stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
    }

    private fun checkUnchanged(asset: AssetFileDescriptor, version: FileVersion) {
        require(fileVersion(asset) == version) { "Файл модели изменился во время чтения" }
    }

    private fun prepareEntry(source: File, entry: File, format: ModelFormat, limits: ModelLimits, checkActive: () -> Unit) {
        val staged = File.createTempFile("model-", ".tmp", checkNotNull(entry.parentFile))
        try {
            val rewritten = when (format) {
                ModelFormat.GLB -> GlbPreview.prepare(source.mapModel(limits.sourceBytes), staged, limits, checkActive)
                ModelFormat.STL -> {
                    source.inputStream().use { GlbPreview.writeStl(it, source.length(), staged, limits, checkActive) }
                    true
                }
            }
            checkActive()
            install(if (rewritten) staged else source, entry)
        } finally {
            staged.delete()
        }
    }

    private fun install(staged: File, entry: File) {
        trim(checkNotNull(entry.parentFile), DISK_QUOTA - staged.length())
        check(staged.renameTo(entry)) { "Не удалось записать кэш модели" }
    }

    private fun useEntry(entry: File, limits: ModelLimits): ByteBuffer {
        entry.setLastModified(System.currentTimeMillis())
        return entry.mapModel(limits.preparedBytes)
    }

    private fun stage(input: InputStream, file: File, limits: ModelLimits, checkActive: () -> Unit) {
        file.outputStream().buffered().use { output ->
            val bytes = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                checkActive()
                val count = input.read(bytes)
                if (count < 0) break
                size += count
                limits.checkSource(size)
                output.write(bytes, 0, count)
            }
        }
    }

    private fun trim(directory: File, targetBytes: Long) {
        val entries = directory.listFiles { file -> file.extension == "glb" }.orEmpty().sortedBy(File::lastModified)
        var total = entries.sumOf(File::length)
        for (entry in entries) {
            if (total <= targetBytes) break
            val size = entry.length()
            if (entry.delete()) total -= size
        }
    }

    private fun report(format: ModelFormat, size: Long, started: Long, cache: Boolean) {
        Log.i("FGallery3D", "format=$format source_bytes=$size cache_hit=$cache prepare_ms=${SystemClock.elapsedRealtime() - started}")
    }

    private fun cacheFile(directory: File, bytes: ByteArray) =
        File(directory, "${MessageDigest.getInstance("SHA-256").digest(bytes).hex()}.glb")

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
