package com.mistermikhail.fgallery.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.mistermikhail.fgallery.MainActivity
import com.mistermikhail.fgallery.data.MediaItem
import com.mistermikhail.fgallery.data.ModelFormat
import com.mistermikhail.fgallery.data.models.GlbPreview
import com.mistermikhail.fgallery.data.models.ModelLoadPhase
import com.mistermikhail.fgallery.data.models.ModelPreviewCache
import java.io.File
import java.nio.ByteBuffer
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun ModelViewer(
    item: MediaItem,
    toggleChrome: () -> Unit,
    previous: (() -> Unit)? = null,
    next: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val format = ModelFormat.from(item.name, item.mimeType) ?: return
    var attempt by remember(item) { mutableIntStateOf(0) }
    var model by remember(item, attempt) { mutableStateOf<ByteBuffer?>(null) }
    var reducedStl by remember(item, attempt) { mutableStateOf(false) }
    var bounds by remember(item, attempt) { mutableStateOf<ModelDimensions?>(null) }
    var error by remember(item, attempt) { mutableStateOf<String?>(null) }
    var phase by remember(item, attempt) { mutableStateOf(ModelLoadPhase.READING) }
    var renderStarted by remember(item, attempt) { mutableLongStateOf(0L) }
    var unit by rememberSaveable(item.uriKey) { mutableStateOf(DimensionUnit.METERS) }
    var mode by remember(item, attempt) { mutableStateOf(StlDisplayMode.SHADED) }
    var appliedMode by remember(item, attempt) { mutableStateOf(StlDisplayMode.SHADED) }
    var modeFailed by remember(item, attempt) { mutableStateOf(false) }
    var photoSettings by remember { mutableStateOf(StlPhotoSettings()) }
    var photoFrame by remember(item, attempt) { mutableStateOf<StlPhotoUpdate.Frame?>(null) }
    var photoStatus by remember(item, attempt) { mutableStateOf<StlPhotoUpdate>(StlPhotoUpdate.Preparing) }
    var photoDialog by remember(item, attempt) { mutableStateOf(false) }
    var photoOptions by remember(item, attempt, mode) { mutableStateOf(false) }

    LaunchedEffect(item, attempt, error) {
        if (error != null || model != null) return@LaunchedEffect
        try {
            val prepared = ModelPreviewCache.load(context.applicationContext, item, format) { progress ->
                withContext(Dispatchers.Main.immediate) { phase = progress }
            }
            if (format == ModelFormat.STL) {
                reducedStl = withContext(Dispatchers.IO) { GlbPreview.isReducedStlPreview(prepared) }
            }
            renderStarted = SystemClock.elapsedRealtime()
            model = prepared
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w("FGallery3D", "format=$format phase=$phase model preparation failed", failure)
            error = when (failure) {
                is SecurityException -> "Нет доступа к файлу модели"
                is IllegalArgumentException -> failure.message?.take(140) ?: "Некорректная модель"
                else -> "Не удалось прочитать модель"
            }
        }
    }
    LaunchedEffect(item, attempt, model == null, bounds) {
        if (bounds == null) {
            delay(if (model == null) 120_000 else 60_000)
            if (error == null) error = "Подготовка модели заняла слишком много времени"
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xff15171c))) {
        val data = model
        val failure = error
        if (failure != null) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(failure, color = Color.White, modifier = Modifier.testTag("model-error"))
                TextButton(onClick = { attempt++ }) { Text("Повторить") }
                TextButton(onClick = { openModelElsewhere(context, item, format) }) {
                    Text("Открыть в другом приложении")
                }
            }
        } else if (data != null) {
            var surface by remember(item, attempt) { mutableStateOf<ModelSurface?>(null) }
            key(item, attempt) {
                AndroidView(
                    factory = { viewContext ->
                        ModelSurface(
                            viewContext, data, onFrame = {
                                bounds = it
                                if (renderStarted > 0L) {
                                    Log.i("FGallery3D", "format=$format first_frame_ms=${SystemClock.elapsedRealtime() - renderStarted}")
                                    renderStarted = 0L
                                }
                            },
                            isStl = format == ModelFormat.STL,
                            onMode = { changed, applied ->
                                if (changed == mode && applied) appliedMode = changed
                                if (changed == mode) modeFailed = !applied
                            },
                            onPhoto = { update ->
                                if (mode == StlDisplayMode.PHOTO && photoDialog) {
                                    photoStatus = update
                                    when (update) {
                                        is StlPhotoUpdate.Frame -> photoFrame = update
                                        StlPhotoUpdate.Preparing -> photoFrame = null
                                        is StlPhotoUpdate.Done -> Unit
                                    }
                                }
                            },
                            onError = { error = "Не удалось отобразить модель" },
                        ).also { surface = it }
                    },
                    modifier = Modifier.fillMaxSize(),
                    onRelease = ModelSurface::release,
                    update = {},
                )
            }
            val rendered = surface
            if (rendered != null) {
                LaunchedEffect(rendered, mode, photoSettings.floor) {
                    rendered.setStlMode(mode, photoSettings.floor)
                }
                LifecycleResumeEffect(rendered) {
                    rendered.setRenderingActive(true)
                    onPauseOrDispose { rendered.setRenderingActive(false) }
                }
                Box(Modifier.fillMaxSize().testTag("model-gestures").pointerInput(rendered) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        var motion = Offset.Zero
                        var dragged = false
                        var multitouch = false
                        var event: PointerEvent
                        do {
                            event = awaitPointerEvent()
                            val pointers = event.changes.count { it.pressed }
                            if (pointers > 1) multitouch = true
                            val pan = event.calculatePan()
                            val zoom = event.calculateZoom()
                            motion += pan
                            if (multitouch || motion.getDistance() > viewConfiguration.touchSlop) dragged = true
                            if (dragged && pointers > 0) {
                                rendered.changeCamera(pan.x, pan.y, zoom, pointers > 1)
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                        if (!dragged && event.changes.any { it.id == first.id && !it.isConsumed }) toggleChrome()
                    }
                })
            }
            bounds?.let { dimensions ->
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.78f)).navigationBarsPadding().padding(horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White,
                        modifier = Modifier.padding(top = 8.dp))
                    Text(formatDimensions(dimensions, unit.takeIf { format == ModelFormat.GLB }),
                        color = Color.White, style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("model-ready"))
                    if (reducedStl) {
                        Text(
                            "Облегчённое превью STL · часть граней скрыта",
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (mode != appliedMode || modeFailed) {
                        Text(
                            if (modeFailed) "Режим не удалось включить" else "Подготовка режима…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White,
                        )
                    }
                    if (mode == StlDisplayMode.PHOTO && appliedMode == mode && rendered != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = {
                                    photoStatus = StlPhotoUpdate.Preparing
                                    photoFrame = null
                                    photoDialog = true
                                    rendered.renderStlPhotoFrame(photoSettings)
                                },
                                modifier = Modifier.testTag("stl-photo-capture"),
                            ) { Text("Рендер кадра") }
                            IconButton(onClick = { photoOptions = true }) {
                                Icon(Icons.Outlined.Settings, "Настройки фотореалистичного рендера", tint = Color.White)
                            }
                        }
                        if (photoOptions) {
                            StlPhotoOptions(photoSettings, {
                                photoSettings = it
                                photoOptions = false
                            }, { photoOptions = false })
                        }
                        if (photoDialog) {
                            StlPhotoDialog(
                                frame = photoFrame,
                                status = photoStatus,
                                stop = rendered::stopStlPhoto,
                                close = {
                                    photoDialog = false
                                    photoFrame = null
                                    rendered.stopStlPhoto()
                                },
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        previous?.let {
                            IconButton(onClick = it) {
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Предыдущий файл", tint = Color.White)
                            }
                        }
                        TextButton(onClick = { rendered?.fit(resetAngles = false) }) { Text("Вписать") }
                        TextButton(onClick = { rendered?.fit(resetAngles = true) }) { Text("Сбросить") }
                        if (format == ModelFormat.STL) {
                            StlModeMenu(mode, appliedMode) { nextMode ->
                                modeFailed = false
                                if (nextMode == mode && nextMode != appliedMode) {
                                    rendered?.setStlMode(nextMode, photoSettings.floor)
                                }
                                if (mode != nextMode) {
                                    photoDialog = false
                                    photoFrame = null
                                    photoStatus = StlPhotoUpdate.Preparing
                                }
                                mode = nextMode
                            }
                        }
                        if (format == ModelFormat.GLB) {
                            TextButton(onClick = { unit = DimensionUnit.entries[(unit.ordinal + 1) % DimensionUnit.entries.size] }) {
                                Text(unit.label)
                            }
                        }
                        next?.let {
                            IconButton(onClick = it) {
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Следующий файл", tint = Color.White)
                            }
                        }
                    }
                }
            }
        }
        if (bounds == null && failure == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator()
                Text(
                    if (data != null) "Отрисовка модели…" else when (phase) {
                        ModelLoadPhase.READING -> "Чтение файла…"
                        ModelLoadPhase.PREPARING -> "Подготовка модели…"
                        ModelLoadPhase.CACHE -> "Открытие из кэша…"
                    },
                    color = Color.White,
                )
            }
        }
        if (failure != null) {
            Row(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                previous?.let { TextButton(onClick = it) { Text("Предыдущий файл") } }
                next?.let { TextButton(onClick = it) { Text("Следующий файл") } }
            }
        }
    }
}

@Composable
private fun StlModeMenu(
    mode: StlDisplayMode,
    applied: StlDisplayMode,
    onSelect: (StlDisplayMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("stl-display-mode").semantics { stateDescription = applied.label },
        ) {
            Icon(Icons.Outlined.Layers, "Режим отображения", tint = Color.White)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            StlDisplayMode.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    leadingIcon = if (option == mode) {
                        { Icon(Icons.Outlined.Check, contentDescription = null) }
                    } else null,
                    modifier = Modifier.testTag("stl-mode-${option.name}").semantics { selected = option == mode },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun StlPhotoDialog(
    frame: StlPhotoUpdate.Frame?,
    status: StlPhotoUpdate,
    stop: () -> Unit,
    close: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Рендер кадра") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (frame != null) {
                    Image(
                        bitmap = remember(frame.bitmap) { frame.bitmap.asImageBitmap() },
                        contentDescription = "Фотореалистичный кадр",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("stl-photo-frame"),
                        contentScale = ContentScale.Fit,
                    )
                }
                Text(
                    when (status) {
                        StlPhotoUpdate.Preparing -> "Подготовка рендера…"
                        is StlPhotoUpdate.Frame -> if (status.samples == 0) "Предпросмотр" else "Проходов: ${status.samples}"
                        is StlPhotoUpdate.Done -> when {
                            status.failed -> "Кадр не готов. Увеличьте лимит времени."
                            frame == null -> "Рендер остановлен"
                            else -> "Рендер завершён"
                        }
                    },
                    modifier = Modifier.testTag("stl-photo-status"),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = close, modifier = Modifier.testTag("stl-photo-close")) { Text("Закрыть") }
        },
        dismissButton = if (status !is StlPhotoUpdate.Done) {
            { TextButton(onClick = stop, modifier = Modifier.testTag("stl-photo-stop")) { Text("Стоп") } }
        } else null,
    )
}

@Composable
private fun StlPhotoOptions(
    settings: StlPhotoSettings,
    onApply: (StlPhotoSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    var editing by remember(settings) { mutableStateOf(settings) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройки рендера") },
        text = {
            Column {
                StlOption("Пол", editing.floor, StlPhotoFloor.entries, { it.label }) { editing = editing.copy(floor = it) }
                StlOption("Длинная сторона", editing.resolution, listOf(320, 480, 720, 1080), { "$it px" }) {
                    editing = editing.copy(resolution = it)
                }
                StlOption("Лимит времени", editing.seconds, listOf(5, 8, 15, 30, 60), { "$it с" }) {
                    editing = editing.copy(seconds = it)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(editing) }) { Text("Применить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun <T> StlOption(
    title: String, current: T, values: List<T>, label: (T) -> String, onChange: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Box {
            TextButton(onClick = { expanded = true }) { Text(label(current)) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                values.forEach { value ->
                    DropdownMenuItem(text = { Text(label(value)) }, onClick = {
                        expanded = false
                        onChange(value)
                    })
                }
            }
        }
    }
}

private enum class DimensionUnit(val label: String, val multiplier: Double) {
    METERS("м", 1.0),
    CENTIMETERS("см", 100.0),
    MILLIMETERS("мм", 1000.0),
}

private fun formatDimensions(value: ModelDimensions, unit: DimensionUnit?): String {
    val formatter = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 4 }
    val multiplier = unit?.multiplier ?: 1.0
    val dimensions = listOf(value.width, value.height, value.depth).joinToString(" × ") {
        val scaled = it * multiplier
        if (scaled in 0.0..<0.00005 && scaled > 0) "%1.3g".format(scaled)
        else formatter.format(scaled)
    }
    return "$dimensions ${unit?.label ?: "ед. модели"}"
}

private fun openModelElsewhere(context: Context, item: MediaItem, format: ModelFormat) {
    runCatching {
        val uri = if (item.uri.scheme == "file") {
            FileProvider.getUriForFile(context, "${context.packageName}.files", File(requireNotNull(item.uri.path)))
        } else item.uri
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, format.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(view, "Открыть в другом приложении")
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        context.startActivity(chooser)
    }.onFailure {
        Toast.makeText(context, "Не удалось открыть файл в другом приложении", Toast.LENGTH_SHORT).show()
    }
}
