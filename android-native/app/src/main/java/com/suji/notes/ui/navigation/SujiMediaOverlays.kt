package com.suji.notes.ui.navigation

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.media.ImageAnnotatorOverlay
import com.suji.notes.ui.media.ImageLightboxOverlay
import com.suji.notes.ui.poster.PosterExportSheet
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.AppSessionViewModel
import com.suji.notes.ui.state.MediaOverlayUiState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.voice.QuickVoiceRecordingBar
import dev.chrisbanes.haze.HazeState

/**
 * 根级全局媒体与语音浮层宿主（位于 `hazeSource(overlayHaze)` 外部、Toast 之下）：
 * - 液态玻璃全局录音灵动条（兼容首页/暗匣独立速记与编辑器追加录音）；
 * - 多图高清缩放灯箱（`HorizontalPager` + `telephoto`）；
 * - 3 文件涂鸦标注全屏工作台；
 * - 通栏宣纸「素记长图」预览与导出弹窗。
 */
@Composable
internal fun BoxScope.SujiMediaOverlays(
    vm: AppSessionViewModel,
    session: AppSessionState,
    mediaState: MediaOverlayUiState,
    overlayHaze: HazeState
) {
    val colors = LocalSujiColors.current
    val ocrStatus by vm.ocr.status.collectAsState()
    val titlePrefix = sujiString(R.string.tr_voice_note_title_prefix)
    val savedPublicMsg = sujiString(R.string.tr_voice_saved_note)
    val savedVaultMsg = sujiString(R.string.tr_voice_saved_vault_note)
    val saveFailedMsg = sujiString(R.string.tr_voice_save_failed)

    QuickVoiceRecordingBar(
        visible = mediaState.voiceRecordingOpen,
        mode = mediaState.voiceMode,
        dockHaze = overlayHaze,
        onCommitAudioFile = { tempFile ->
            vm.media.commitVoiceRecording(
                tempFile = tempFile,
                titlePrefix = titlePrefix,
                savedPublicToast = savedPublicMsg,
                savedVaultToast = savedVaultMsg,
                saveFailedToast = saveFailedMsg
            )
        },
        onDismiss = vm.media::dismissVoice,
        onToast = vm::showToast,
        modifier = Modifier.align(Alignment.BottomCenter)
    )

    ImageLightboxOverlay(
        session = mediaState.lightbox,
        resolveMediaFile = vm.repo::resolveMediaFile,
        onLoadOcr = vm.ocr::loadCachedOcr,
        onRunOcr = vm.ocr::recognizeImage,
        ocrModelState = ocrStatus.modelState,
        onDownloadOcrModels = { onReady -> vm.ocr.downloadModels(onReady) },
        onRequestAnnotate = { noteId, imageRef ->
            vm.media.openAnnotator(noteId = noteId, imageRef = imageRef)
        },
        onDismiss = vm.media::dismissLightbox,
        onToast = vm::showToast
    )

    ImageAnnotatorOverlay(
        request = mediaState.annotator,
        repo = vm.repo,
        onImageReplaced = vm.media::notifyImageReplaced,
        onDismiss = vm.media::dismissAnnotator,
        onToast = vm::showToast
    )

    PosterExportSheet(
        note = mediaState.posterNote,
        initialPaperThemeId = session.paperThemeId,
        accentMode = session.accentMode,
        monetTintPaper = session.monetTintPaper,
        monetSeedHex = session.monetSeedHex,
        monetDark = colors.isDark,
        resolveMediaFile = vm.repo::resolveMediaFile,
        onRefreshWallpaperMonet = vm.appearance::refreshMonetWallpaperIfAuto,
        onDismiss = vm.media::dismissPoster,
        onToast = vm::showToast
    )
}
