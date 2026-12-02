package com.example.plugin.clipper

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.media3.exoplayer.SeekParameters
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.plugins.PluginHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private val Accent = Color(0xFFFF7A59)

private sealed class SaveState {
    data object Idle : SaveState()
    data class Saving(val percent: Int) : SaveState()
    data object Done : SaveState()
    data class Failed(val message: String) : SaveState()
}

/**
 * The clip editor: a panel over the bottom of the player with a timeline that has two draggable
 * handles (start / end), fine-tune buttons, a looping preview, and the save actions.
 */
@Composable
fun ClipEditor(host: PluginHost, store: ClipStore, scope: CoroutineScope) {
    val player = host.currentPlayer()
    val video = host.currentVideo()
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.97f),
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
    ) {
        if (player == null || video == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(20.dp)
            ) {
                Text(
                    tr("Open a video first", "افتح فيديو أولًا"),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                RoundButton(Icons.Filled.Close, tr("Close", "إغلاق")) { host.hideOverlay() }
            }
        } else {
            EditorContent(host, store, scope, player, video)
        }
    }
}

@Composable
private fun EditorContent(
    host: PluginHost,
    store: ClipStore,
    scope: CoroutineScope,
    player: androidx.media3.exoplayer.ExoPlayer,
    video: com.example.data.Video
) {
    var duration by remember { mutableLongStateOf(maxOf(player.duration, video.durationMs, 1L)) }
    var position by remember { mutableLongStateOf(player.currentPosition) }
    var playing by remember { mutableStateOf(player.isPlaying) }
    // 0 = panel fully open, 1 = lowered so only the header shows. It follows the finger while dragging.
    val collapse = remember { Animatable(0f) }
    var bodyHeightPx by remember { mutableFloatStateOf(1f) }
    val uiScope = rememberCoroutineScope()
    val defaultLengthMs = host.settings.getInt("defaultLength") * 1000L
    val totalMs = maxOf(player.duration, video.durationMs, 1L)
    var start by remember {
        val naturalEnd = (player.currentPosition + defaultLengthMs).coerceAtMost(totalMs)
        // Opened right at the end of the video: start earlier so the clip is not empty.
        mutableLongStateOf(if (naturalEnd - player.currentPosition < 1000L) (naturalEnd - defaultLengthMs).coerceAtLeast(0L) else player.currentPosition)
    }
    var end by remember { mutableLongStateOf((player.currentPosition + defaultLengthMs).coerceAtMost(totalMs)) }
    var saveState by remember { mutableStateOf<SaveState>(SaveState.Idle) }
    var handleDragging by remember { mutableStateOf(false) }
    val startNow by rememberUpdatedState(start)
    val endNow by rememberUpdatedState(end)

    DisposableEffect(player) {
        onDispose { player.setSeekParameters(SeekParameters.DEFAULT) }
    }

    LaunchedEffect(player) {
        while (true) {
            if (host.currentVideo()?.id != video.id) {
                host.hideOverlay()
                break
            }
            position = player.currentPosition
            if (player.duration > 0L) duration = player.duration
            playing = player.isPlaying
            delay(100)
        }
    }

    fun seek(ms: Long) = player.seekTo(ms.coerceIn(0L, duration))
    fun setStart(ms: Long) { start = ms.coerceIn(0L, (end - 500L).coerceAtLeast(0L)) }
    fun setEnd(ms: Long) { end = ms.coerceIn(start + 500L, duration) }

    // While a handle is dragged the picture follows it (key frames only, so it stays smooth); on release it
    // jumps to the exact moment.
    fun beginHandleDrag() {
        if (!handleDragging) {
            handleDragging = true
            player.pause()
            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        }
    }
    fun endHandleDrag(exactMs: Long?) {
        if (handleDragging) {
            handleDragging = false
            player.setSeekParameters(SeekParameters.EXACT)
            if (exactMs != null) seek(exactMs)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp)
    ) {
        // The handle and the header are one drag area: the panel follows the finger, then settles open or lowered.
        Column(
            modifier = Modifier.pointerInput(Unit) {
                val tracker = VelocityTracker()
                var travelled = 0f
                detectVerticalDragGestures(
                    onDragStart = {
                        tracker.resetTracking()
                        travelled = 0f
                        uiScope.launch { collapse.stop() }
                    },
                    onDragEnd = {
                        val velocity = tracker.calculateVelocity().y
                        val target = when {
                            velocity > 700f -> 1f
                            velocity < -700f -> 0f
                            collapse.value > 0.5f -> 1f
                            else -> 0f
                        }
                        uiScope.launch { collapse.animateTo(target, tween(durationMillis = 200)) }
                    },
                    onDragCancel = {
                        uiScope.launch { collapse.animateTo(if (collapse.value > 0.5f) 1f else 0f, tween(durationMillis = 200)) }
                    },
                    onVerticalDrag = { change, dy ->
                        change.consume()
                        travelled += dy
                        tracker.addPosition(change.uptimeMillis, Offset(0f, travelled))
                        uiScope.launch { collapse.snapTo((collapse.value + dy / bodyHeightPx).coerceIn(0f, 1f)) }
                    }
                )
            }
        ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp)
                .pointerInput(Unit) {
                    detectTapGestures {
                        uiScope.launch { collapse.animateTo(if (collapse.value > 0.5f) 0f else 1f, tween(durationMillis = 220)) }
                    }
                }
        ) {
            Box(
                modifier = Modifier
                    .width(44.dp)
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.30f))
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Accent.copy(alpha = 0.18f))
            ) {
                Icon(Icons.Filled.ContentCut, contentDescription = null, tint = Accent, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(10.dp))
            Text(
                tr("Clip", "قص مقطع"),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Chip("${formatTime(end - start)}", highlighted = true)
            Spacer(Modifier.width(8.dp))
            RoundButton(Icons.Filled.Close, tr("Close", "إغلاق")) {
                player.pause()
                host.hideOverlay()
            }
        }

        }

        // The body shrinks continuously with the drag (its height is cut, never jumped).
        Box(
            modifier = Modifier
                .clipToBounds()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                    val h = (placeable.height * (1f - collapse.value)).roundToInt()
                    layout(placeable.width, h) { placeable.place(0, 0) }
                }
        ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .padding(top = 10.dp)
                .onSizeChanged { bodyHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                .graphicsLayer { alpha = (1f - collapse.value * 1.3f).coerceIn(0f, 1f) }
        ) {
        ClipTimeline(
            durationMs = duration,
            positionMs = position,
            startMs = start,
            endMs = end,
            onStart = { beginHandleDrag(); setStart(it); seek(start) },
            onEnd = { beginHandleDrag(); setEnd(it); seek(end) },
            onSeek = { beginHandleDrag(); seek(it) },
            onTapSeek = { seek(it) },
            onDragEnd = { which ->
                when (which) {
                    1 -> endHandleDrag(start)
                    2 -> endHandleDrag(end)
                    else -> endHandleDrag(null)
                }
            }
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            TimeAdjust(tr("Start", "البداية"), start, onMinus = { setStart(start - 1000L); seek(start) }, onPlus = { setStart(start + 1000L); seek(start) }, onHere = { setStart(position) })
            Spacer(Modifier.weight(1f))
            Text(formatTime(position), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            TimeAdjust(tr("End", "النهاية"), end, onMinus = { setEnd(end - 1000L); seek(end - 1500L) }, onPlus = { setEnd(end + 1000L); seek(end - 1500L) }, onHere = { setEnd(position) })
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        ) {
            RoundButton(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, tr("Play / pause", "تشغيل / إيقاف")) {
                if (player.isPlaying) player.pause() else player.play()
            }
            val savingNow = saveState is SaveState.Saving
            Pill(
                text = when (val st = saveState) {
                    is SaveState.Idle, is SaveState.Failed -> tr("Save as video", "حفظ كفيديو")
                    is SaveState.Saving -> tr("Saving… ${st.percent}%", "جارٍ الحفظ… ${st.percent}%")
                    is SaveState.Done -> tr("Saved", "تم الحفظ")
                },
                icon = if (saveState is SaveState.Done) Icons.Filled.Check else Icons.Filled.ContentCut,
                primary = true,
                enabled = !savingNow
            ) {
                // Show "Saving…" right away, before anything else happens.
                saveState = SaveState.Saving(0)
                val video2 = host.currentVideo()
                if (video2 == null) {
                    saveState = SaveState.Idle
                    return@Pill
                }
                val clip = makeClip(host, video2, start, end, duration)
                store.add(clip)
                val folder = host.settings.getString("exportFolder")
                scope.launch {
                    val result = ClipExporter.export(host.appContext, clip, folder) { fraction ->
                        val percent = (fraction * 100f).toInt().coerceIn(0, 100)
                        val current = saveState
                        if (current !is SaveState.Saving || current.percent != percent) {
                            saveState = SaveState.Saving(percent)
                        }
                    }
                    result.fold(
                        onSuccess = { outcome ->
                            saveState = SaveState.Done
                            host.toast(tr("Saved to ${outcome.path}", "تم الحفظ في ${outcome.path}"))
                            outcome.note?.let { host.toast(it) }
                            delay(2500)
                            saveState = SaveState.Idle
                        },
                        onFailure = { e ->
                            val details = (e.message ?: e.javaClass.simpleName)
                            host.log("Export failed: $details")
                            saveState = SaveState.Failed(details)
                        }
                    )
                }
            }
            Pill(text = tr("Save clip", "حفظ Clip"), icon = Icons.Filled.Save, primary = false) {
                val video2 = host.currentVideo() ?: return@Pill
                store.add(makeClip(host, video2, start, end, duration))
                host.toast(tr("Clip saved", "تم حفظ Clip"))
            }
        }

        val failed = saveState as? SaveState.Failed
        if (failed != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    tr("Could not save the video", "تعذّر حفظ الفيديو"),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    failed.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 6
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill(text = tr("Copy details", "نسخ التفاصيل"), icon = Icons.Filled.ContentCopy, primary = false) {
                        val clipboard = host.appContext.getSystemService(android.content.ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Clipper error", failed.message))
                        host.toast(tr("Copied", "تم النسخ"))
                    }
                    Pill(text = tr("Dismiss", "إخفاء"), icon = Icons.Filled.Close, primary = false) {
                        saveState = SaveState.Idle
                    }
                }
            }
        }
        }
        }
    }
}

@Composable
private fun ClipTimeline(
    durationMs: Long,
    positionMs: Long,
    startMs: Long,
    endMs: Long,
    onStart: (Long) -> Unit,
    onEnd: (Long) -> Unit,
    onSeek: (Long) -> Unit,
    onTapSeek: (Long) -> Unit,
    onDragEnd: (Int) -> Unit
) {
    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val durationNow by rememberUpdatedState(durationMs)
    val startNow by rememberUpdatedState(startMs)
    val endNow by rememberUpdatedState(endMs)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .pointerInput(Unit) {
                var active = 0 // 1 = start handle, 2 = end handle, 3 = move the playhead
                detectDragGestures(
                    onDragStart = { offset ->
                        val w = size.width.toFloat()
                        val d = durationNow.coerceAtLeast(1L).toFloat()
                        val ds = abs(offset.x - startNow / d * w)
                        val de = abs(offset.x - endNow / d * w)
                        active = if (minOf(ds, de) < 44.dp.toPx()) (if (ds <= de) 1 else 2) else 3
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val w = size.width.toFloat()
                        val ms = ((change.position.x / w).coerceIn(0f, 1f) * durationNow).toLong()
                        when (active) {
                            1 -> onStart(ms)
                            2 -> onEnd(ms)
                            3 -> onSeek(ms)
                        }
                    },
                    onDragEnd = { onDragEnd(active) },
                    onDragCancel = { onDragEnd(active) }
                )
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onTapSeek(((offset.x / size.width.toFloat()).coerceIn(0f, 1f) * durationNow).toLong())
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(64.dp)) {
            val w = size.width
            val h = size.height
            val d = durationMs.coerceAtLeast(1L).toFloat()
            val trackTop = h * 0.36f
            val trackH = h * 0.28f
            drawRoundRect(trackColor, Offset(0f, trackTop), Size(w, trackH), CornerRadius(trackH / 2f))
            val sx = startMs / d * w
            val ex = endMs / d * w
            drawRoundRect(
                Accent.copy(alpha = 0.40f), Offset(sx, trackTop),
                Size((ex - sx).coerceAtLeast(0f), trackH), CornerRadius(trackH / 2f)
            )
            val hw = 14.dp.toPx()
            val top = 2.dp.toPx()
            drawRoundRect(Accent, Offset(sx - hw / 2f, top), Size(hw, h - 2 * top), CornerRadius(hw / 2f))
            drawRoundRect(Accent, Offset(ex - hw / 2f, top), Size(hw, h - 2 * top), CornerRadius(hw / 2f))
            val px = positionMs / d * w
            drawRect(Color.White, Offset(px - 1.5.dp.toPx(), 0f), Size(3.dp.toPx(), h))
        }
    }
}

@Composable
private fun TimeAdjust(label: String, valueMs: Long, onMinus: () -> Unit, onPlus: () -> Unit, onHere: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MiniButton(Icons.Filled.Remove, "-1s", onMinus)
            Text(
                formatTime(valueMs),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = Accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onHere)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
            MiniButton(Icons.Filled.Add, "+1s", onPlus)
        }
        Text(
            tr("tap = here", "اضغط = هنا"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun MiniButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
            Icon(icon, contentDescription = description, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription = description, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun Chip(text: String, highlighted: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        color = if (highlighted) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (highlighted) Accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

@Composable
private fun Pill(text: String, icon: ImageVector, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val container = if (primary) Accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val content = if (primary) Color(0xFF0C0E13) else MaterialTheme.colorScheme.onSurface
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(if (enabled) container else container.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp)
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = content, maxLines = 1)
    }
}
