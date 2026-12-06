package com.suji.notes.ui.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * 1:1 v3.2.2 代码块卡片：移动端右上角常驻清晰「复制」按钮，点击秒切「已复制 ✓」。
 */
@Composable
fun CodeBlockCard(
    language: String,
    code: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val context = LocalContext.current
    var copied by remember(code) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600L)
            copied = false
        }
    }

    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(shape)
            .background(colors.paperWarm.copy(alpha = if (colors.isDark) 0.92f else 0.85f))
            .border(0.65.dp, colors.paperDeep.copy(alpha = 0.70f), shape)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.paperDeep.copy(alpha = if (colors.isDark) 0.35f else 0.32f))
                .padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val fontFamily = LocalSujiFontFamily.current
            Text(
                text = language.ifBlank { "code" },
                style = sujiTightTextStyle(FontFamily.Monospace, 10.5.sp, 12.sp, colors.inkFaint),
                maxLines = 1,
                softWrap = false
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (copied) colors.accentMist else colors.paper.copy(alpha = 0.65f))
                    .clickable {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("suji-code", code))
                        copied = true
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.5.dp)
            ) {
                Icon(
                    imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = sujiString(R.string.tr_markdown_copy),
                    tint = if (copied) colors.accent else colors.inkSoft,
                    modifier = Modifier.size(11.dp)
                )
                Text(
                    text = if (copied) sujiString(R.string.tr_markdown_copied) else sujiString(R.string.tr_markdown_copy),
                    style = sujiTightTextStyle(fontFamily, 10.5.sp, 12.sp, if (copied) colors.accent else colors.inkSoft),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Text(
                text = code,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = colors.ink
            )
        }
    }
}

internal object AudioDurationCache {
    private const val MAX_ENTRIES = 128
    private val lock = Any()
    private val map = object : LinkedHashMap<String, Int>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > MAX_ENTRIES
    }

    fun get(path: String): Int? = synchronized(lock) { map[path] }
    fun put(path: String, durationMs: Int) {
        if (durationMs > 0) synchronized(lock) { map[path] = durationMs }
    }
}

private val audioReleaseIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private fun releasePlayerAsync(mp: MediaPlayer?) {
    if (mp == null) return
    audioReleaseIoScope.launch {
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.release() }
    }
}

internal object EditorAudioCoordinator {
    var activeStop: (() -> Unit)? = null
    fun claim(stopCurrent: () -> Unit) {
        if (activeStop !== stopCurrent) activeStop?.invoke()
        activeStop = stopCurrent
    }
    fun release(stopCurrent: () -> Unit) {
        if (activeStop === stopCurrent) activeStop = null
    }
    fun stopAny() {
        activeStop?.invoke()
        activeStop = null
    }
}

/**
 * 极简清透宣纸语音条（支持后台预读与 LRU 缓存时长、`prepareAsync` 异步准备、IO 线程释放防主线程卡顿）。
 */
@Composable
fun InlineAudioCard(
    src: String,
    resolveMediaFile: (String) -> File,
    onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()
    val file = remember(src) { resolveMediaFile(src) }
    val path = file.absolutePath
    var playing by remember(src) { mutableStateOf(false) }
    var preparing by remember(src) { mutableStateOf(false) }
    var durationMs by remember(src) { mutableIntStateOf(AudioDurationCache.get(path) ?: 0) }
    var positionMs by remember(src) { mutableIntStateOf(0) }
    val playerHolder = remember(src) { arrayOfNulls<MediaPlayer>(1) }
    val disposedFlag = remember(src) { BooleanArray(1) }

    fun stopAndRelease() {
        playing = false
        preparing = false
        val old = playerHolder[0]
        playerHolder[0] = null
        releasePlayerAsync(old)
        positionMs = 0
    }

    val stopCallback = remember(src) { { stopAndRelease() } }
    DisposableEffect(src) {
        disposedFlag[0] = false
        onDispose {
            disposedFlag[0] = true
            EditorAudioCoordinator.release(stopCallback)
            stopAndRelease()
        }
    }

    LaunchedEffect(path) {
        if (durationMs > 0) return@LaunchedEffect
        AudioDurationCache.get(path)?.let { cached ->
            durationMs = cached
            return@LaunchedEffect
        }
        val probed = probeAudioDurationMs(file)
        if (probed > 0) {
            AudioDurationCache.put(path, probed)
            if (durationMs <= 0) durationMs = probed
        }
    }

    LaunchedEffect(playing) {
        while (playing) {
            val mp = playerHolder[0]
            if (mp != null && runCatching { mp.isPlaying }.getOrDefault(false)) {
                positionMs = runCatching { mp.currentPosition }.getOrDefault(positionMs)
                if (durationMs <= 0) {
                    val d = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
                    if (d > 0) { durationMs = d; AudioDurationCache.put(path, d) }
                }
            }
            delay(180L)
        }
    }

    fun togglePlay() {
        if (preparing) {
            stopAndRelease()
            return
        }
        val current = playerHolder[0]
        if (playing && current != null) {
            runCatching { current.pause() }
            playing = false
            return
        }
        if (current != null) {
            EditorAudioCoordinator.claim(stopCallback)
            runCatching { current.start(); playing = true }
            return
        }
        preparing = true
        EditorAudioCoordinator.claim(stopCallback)
        scope.launch {
            val exists = withContext(Dispatchers.IO) { file.isFile }
            if (!exists || disposedFlag[0] || !preparing) {
                preparing = false
                return@launch
            }
            val created = runCatching {
                MediaPlayer().also { mp ->
                    playerHolder[0] = mp
                    mp.setDataSource(path)
                    mp.setOnPreparedListener { ready ->
                        if (disposedFlag[0] || playerHolder[0] !== ready) {
                            releasePlayerAsync(ready)
                            return@setOnPreparedListener
                        }
                        preparing = false
                        val d = runCatching { ready.duration }.getOrDefault(0).coerceAtLeast(0)
                        if (d > 0) { durationMs = d; AudioDurationCache.put(path, d) }
                        runCatching { ready.start(); playing = true }.onFailure { stopAndRelease() }
                    }
                    mp.setOnCompletionListener {
                        playing = false
                        positionMs = 0
                        runCatching { it.seekTo(0) }
                    }
                    mp.setOnErrorListener { failed, _, _ ->
                        if (playerHolder[0] === failed) stopAndRelease() else releasePlayerAsync(failed)
                        true
                    }
                    mp.prepareAsync()
                }
            }.getOrNull()
            if (created == null) stopAndRelease()
        }
    }

    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(shape)
            .background(colors.accentMist.copy(alpha = if (colors.isDark) 0.45f else 0.58f))
            .border(0.65.dp, colors.accent.copy(alpha = 0.22f), shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier.size(32.dp).clip(CircleShape).background(colors.accent).clickable(onClick = ::togglePlay),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (playing) sujiString(R.string.tr_voice_pause) else sujiString(R.string.tr_voice_play),
                tint = colors.onAccent,
                modifier = Modifier.size(18.dp)
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(28.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            event.changes.forEach { if (it.pressed) it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Slider(
                value = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                onValueChange = { frac ->
                    val target = (frac * durationMs).roundToInt()
                    positionMs = target
                    runCatching { playerHolder[0]?.seekTo(target) }
                },
                colors = SliderDefaults.colors(
                    thumbColor = colors.accent,
                    activeTrackColor = colors.accent,
                    inactiveTrackColor = colors.accent.copy(alpha = 0.22f)
                ),
                modifier = Modifier.fillMaxWidth().height(28.dp)
            )
        }
        Text(
            text = "${formatAudioMs(positionMs)}/${formatAudioMs(durationMs)}",
            style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 11.sp, colors.inkFaint),
            maxLines = 1,
            softWrap = false
        )
        if (onDelete != null) {
            EditorTinyIconChip(Icons.Rounded.DeleteOutline, sujiString(R.string.tr_voice_delete_audio), tint = colors.danger, onClick = onDelete)
        }
    }
}

private suspend fun probeAudioDurationMs(file: File): Int =
    withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext 0
        runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrDefault(0)
    }

private fun formatAudioMs(ms: Int): String {
    val sec = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(sec / 60, sec % 60)
}
