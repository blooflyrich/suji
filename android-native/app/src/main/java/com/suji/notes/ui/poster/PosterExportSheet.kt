package com.suji.notes.ui.poster

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.media.SujiMediaExporter
import com.suji.notes.ui.state.PosterNoteData
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private data class PosterSheetStrings(
    val defaultFooter: String,
    val defaultSeal: String,
    val labels: PosterLabels,
    val savedMsg: String,
    val fallbackMsg: String,
    val saveFailedMsg: String,
    val shareFailedMsg: String,
    val renderFailedMsg: String,
    val shareTitle: String
)

/**
 * 通栏宣纸「素记长图」预览与导出弹窗（1:1 对齐 v3.2.2）：
 * - 6 套东方纸色（含实时莫奈色块）打开与切换时自动平滑滚入视野；
 * - 可折叠水印/落款/印章样式面板严守 Rule 28（零 `spacedBy` 突变）；
 * - 底部双主操作：`保存到相册`（API 29+ 零权限直存 `Pictures/素记/`）+ `分享`（`FileProvider`）。
 */
@Composable
fun PosterExportSheet(
    note: PosterNoteData?,
    initialPaperThemeId: String,
    accentMode: String = "paper",
    monetTintPaper: Boolean = false,
    monetSeedHex: String,
    monetDark: Boolean,
    resolveMediaFile: (String) -> File,
    onRefreshWallpaperMonet: () -> Unit = {},
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    var cached by remember { mutableStateOf<PosterNoteData?>(null) }
    if (note != null) cached = note

    AnimatedVisibility(visible = note != null, enter = fadeIn(tween(180)), exit = fadeOut(tween(150))) {
        val active = cached ?: return@AnimatedVisibility
        PosterExportDialogContent(active, initialPaperThemeId, accentMode, monetTintPaper, monetSeedHex, monetDark, resolveMediaFile, onRefreshWallpaperMonet, onDismiss, onToast)
    }
}

@Composable
private fun rememberPosterSheetStrings(): PosterSheetStrings = PosterSheetStrings(
    defaultFooter = sujiString(R.string.tr_poster_default_footer),
    defaultSeal = sujiString(R.string.tr_poster_default_seal),
    labels = PosterLabels(
        untitled = sujiString(R.string.tr_poster_untitled),
        emptyBody = sujiString(R.string.tr_poster_empty_body),
        wordCountSuffix = sujiString(R.string.tr_poster_word_count_suffix),
        voiceBadge = sujiString(R.string.tr_voice_voice_badge)
    ),
    savedMsg = sujiString(R.string.tr_poster_saved_to_gallery),
    fallbackMsg = sujiString(R.string.tr_poster_save_fallback_share),
    saveFailedMsg = sujiString(R.string.tr_poster_save_failed),
    shareFailedMsg = sujiString(R.string.tr_poster_share_failed),
    renderFailedMsg = sujiString(R.string.tr_poster_render_failed),
    shareTitle = sujiString(R.string.tr_poster_title)
)

@Composable
private fun PosterExportDialogContent(
    note: PosterNoteData,
    initialPaperThemeId: String,
    accentMode: String,
    monetTintPaper: Boolean,
    monetSeedHex: String,
    monetDark: Boolean,
    resolveMediaFile: (String) -> File,
    onRefreshWallpaperMonet: () -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()
    val strings = rememberPosterSheetStrings()

    var paperThemeId by remember(note) { mutableStateOf(PosterPaletteResolver.normalizeThemeId(initialPaperThemeId)) }
    var options by remember { mutableStateOf(PosterOptionsStore.load(context, strings.defaultFooter, strings.defaultSeal)) }
    var customizeOpen by remember { mutableStateOf(false) }
    var renderedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var rendering by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }

    LaunchedEffect(note) { onRefreshWallpaperMonet() }

    fun updateOptions(next: PosterOptions) {
        val norm = next.normalized(); options = norm; PosterOptionsStore.save(context, norm)
    }

    LaunchedEffect(note, paperThemeId, options, monetSeedHex, monetDark, accentMode, monetTintPaper, strings.labels) {
        rendering = true
        delay(120L)
        val palette = PosterPaletteResolver.resolve(paperThemeId, monetSeedHex, monetDark, accentMode, monetTintPaper)
        runCatching {
            PosterBitmapRenderer.render(context, note, palette, options, strings.labels, resolveMediaFile)
        }.onSuccess { bmp ->
            val old = renderedBitmap
            renderedBitmap = bmp
            if (old != null && old !== bmp && !old.isRecycled) { delay(40L); old.recycle() }
        }.onFailure { err ->
            onToast("${strings.renderFailedMsg}：${err.message.orEmpty()}")
        }
        rendering = false
    }

    DisposableEffect(Unit) {
        onDispose { renderedBitmap?.let { if (!it.isRecycled) it.recycle() }; renderedBitmap = null }
    }
    BackHandler(onBack = onDismiss)

    val exportBaseName = remember(note.title) { note.title.trim().ifBlank { "suji_poster" } }
    val cardShape = RoundedCornerShape(22.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.56f))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onDismiss)
            .statusBarsPadding().navigationBarsPadding().imePadding()
            .padding(horizontal = 12.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(0.94f)
                .clip(cardShape).background(colors.paper).border(0.75.dp, colors.paperDeep.copy(alpha = 0.72f), cardShape)
                .clickable(remember { MutableInteractionSource() }, null) {}
        ) {
            PosterSheetHeader(
                bitmap = renderedBitmap,
                customizeActive = customizeOpen || (options.watermarkEnabled && options.watermarkText.isNotBlank()),
                onToggleCustomize = { customizeOpen = !customizeOpen },
                onClose = onDismiss
            )
            PosterThemeStrip(paperThemeId, monetSeedHex, monetDark, accentMode, monetTintPaper) { paperThemeId = it }
            // 零 spacedBy 父列包裹折叠样式区，杜绝收起时边框跳变（Rule 28）
            AnimatedVisibility(
                visible = customizeOpen,
                enter = expandVertically(tween(220, easing = SujiTokens.EaseSilky)) + fadeIn(tween(160)),
                exit = shrinkVertically(tween(190, easing = SujiTokens.EaseSilky)) + fadeOut(tween(130))
            ) {
                PosterCustomizePanel(options, ::updateOptions) {
                    updateOptions(PosterOptions(footerText = strings.defaultFooter, sealText = strings.defaultSeal))
                }
            }
            PosterPreviewViewport(renderedBitmap, rendering, Modifier.weight(1f).fillMaxWidth())
            PosterActionFooter(
                enabled = renderedBitmap != null && !rendering,
                saving = saving,
                sharing = sharing,
                onSaveToGallery = {
                    val bmp = renderedBitmap ?: return@PosterActionFooter
                    if (!saving) { saving = true; launchSavePoster(scope, context, bmp, exportBaseName, strings, onToast) { saving = false } }
                },
                onShare = {
                    val bmp = renderedBitmap ?: return@PosterActionFooter
                    if (!sharing) { sharing = true; launchSharePoster(scope, context, bmp, exportBaseName, strings, onToast) { sharing = false } }
                }
            )
        }
    }
}

private fun launchSavePoster(
    scope: CoroutineScope,
    context: Context,
    bmp: Bitmap,
    baseName: String,
    strings: PosterSheetStrings,
    onToast: (String) -> Unit,
    onDone: () -> Unit
) {
    scope.launch {
        val saved = SujiMediaExporter.savePngBitmapToGallery(context, bmp, baseName)
        if (saved) onToast(strings.savedMsg)
        else SujiMediaExporter.sharePngBitmap(context, bmp, baseName, strings.shareTitle)
            .onSuccess { onToast(strings.fallbackMsg) }
            .onFailure { onToast("${strings.saveFailedMsg}：${it.message.orEmpty()}") }
        onDone()
    }
}

private fun launchSharePoster(
    scope: CoroutineScope,
    context: Context,
    bmp: Bitmap,
    baseName: String,
    strings: PosterSheetStrings,
    onToast: (String) -> Unit,
    onDone: () -> Unit
) {
    scope.launch {
        SujiMediaExporter.sharePngBitmap(context, bmp, baseName, strings.shareTitle)
            .onFailure { onToast("${strings.shareFailedMsg}：${it.message.orEmpty()}") }
        onDone()
    }
}
