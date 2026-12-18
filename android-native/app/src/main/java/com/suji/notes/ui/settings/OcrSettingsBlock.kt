package com.suji.notes.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.AndroidOcrWorker
import com.suji.notes.core.LocalSujiResources
import com.suji.notes.core.OcrModelStatus
import com.suji.notes.core.OcrWorkerSnapshot
import com.suji.notes.core.sujiString
import com.suji.notes.ui.theme.LocalSujiColors
import kotlinx.coroutines.launch
import java.util.Locale

internal sealed interface OcrSettingsHintState {
    data class RunningPending(val pendingCount: Int) : OcrSettingsHintState
    data class ReprocessingLegacy(val remainingCount: Int) : OcrSettingsHintState
    data object ReprocessingQueueing : OcrSettingsHintState
    data object AutoHint : OcrSettingsHintState
}

internal fun resolveOcrSettingsHintState(status: OcrWorkerSnapshot): OcrSettingsHintState {
    if (status.reprocessingLegacy && status.pendingCount == 0) {
        return if (status.legacyCount > 0) {
            OcrSettingsHintState.ReprocessingLegacy(status.legacyCount)
        } else {
            OcrSettingsHintState.ReprocessingQueueing
        }
    }
    if (status.running && status.pendingCount > 0) {
        return OcrSettingsHintState.RunningPending(status.pendingCount)
    }
    return OcrSettingsHintState.AutoHint
}

@Composable
internal fun OcrSettingsBlock(
    autoOcrEnabled: Boolean,
    ocrWorker: AndroidOcrWorker,
    onToggleAutoOcr: (Boolean) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val localizedRes = LocalSujiResources.current ?: context.resources
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()
    val ocrStatus by ocrWorker.status.collectAsState()
    val modelState = ocrStatus.modelState
    val modelReadyToast = sujiString(R.string.tr_settings_ocr_model_ready_toast)
    val autoHintText = when (val hintState = resolveOcrSettingsHintState(ocrStatus)) {
        is OcrSettingsHintState.RunningPending -> localizedRes.getString(
            R.string.tr_settings_ocr_status_running,
            hintState.pendingCount.toString()
        )
        is OcrSettingsHintState.ReprocessingLegacy -> localizedRes.getString(
            R.string.tr_settings_ocr_status_reprocessing,
            hintState.remainingCount.toString()
        )
        OcrSettingsHintState.ReprocessingQueueing -> sujiString(R.string.tr_settings_ocr_reprocessing_legacy)
        OcrSettingsHintState.AutoHint -> sujiString(R.string.tr_settings_ocr_auto_hint)
    }

    SettingsToggleRow(
        label = sujiString(R.string.tr_settings_ocr_auto_label),
        hint = autoHintText,
        checked = autoOcrEnabled,
        onCheckedChange = onToggleAutoOcr
    )

    HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
    OcrModelDownloadRow(
        status = modelState.status,
        progress = modelState.progress,
        downloadedBytes = modelState.downloadedBytes,
        totalBytes = modelState.totalBytes,
        installedBytes = modelState.installedBytes,
        errorMessage = modelState.errorMessage,
        onDownload = { ocrWorker.downloadModels { scope.launch { onToast(modelReadyToast) } } },
        onCancel = { ocrWorker.cancelModelDownload() },
        onDelete = {
            scope.launch {
                val freed = ocrWorker.deleteModels()
                val mb = formatMb(freed.coerceAtLeast(1L))
                onToast(localizedRes.getString(R.string.tr_settings_ocr_model_deleted_toast, mb))
            }
        }
    )

    if (modelState.status == OcrModelStatus.READY && (ocrStatus.legacyCount > 0 || ocrStatus.reprocessingLegacy)) {
        HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
        SettingsActionRow(
            title = sujiString(R.string.tr_settings_ocr_title),
            subtitle = when {
                ocrStatus.reprocessingLegacy && ocrStatus.legacyCount > 0 -> localizedRes.getString(
                    R.string.tr_settings_ocr_status_reprocessing,
                    ocrStatus.legacyCount.toString()
                )
                ocrStatus.reprocessingLegacy -> sujiString(R.string.tr_settings_ocr_reprocessing_legacy)
                else -> localizedRes.getString(
                    R.string.tr_settings_ocr_reprocess_legacy,
                    ocrStatus.legacyCount.toString()
                )
            },
            buttonText = if (ocrStatus.reprocessingLegacy) {
                sujiString(R.string.tr_settings_ocr_reprocessing_legacy)
            } else {
                localizedRes.getString(
                    R.string.tr_settings_ocr_reprocess_legacy,
                    ocrStatus.legacyCount.toString()
                )
            },
            buttonTinted = true,
            enabled = !ocrStatus.reprocessingLegacy,
            onClick = { ocrWorker.reprocessLegacyImages() }
        )
    }
}

@Composable
private fun OcrModelDownloadRow(
    status: OcrModelStatus,
    progress: Float,
    downloadedBytes: Long,
    totalBytes: Long,
    installedBytes: Long,
    errorMessage: String?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val localizedRes = LocalSujiResources.current ?: context.resources
    val colors = LocalSujiColors.current

    val subtitle = when (status) {
        OcrModelStatus.NOT_INSTALLED -> sujiString(R.string.tr_settings_ocr_model_not_installed_hint)
        OcrModelStatus.READY -> localizedRes.getString(
            R.string.tr_settings_ocr_model_ready_hint,
            formatMb(installedBytes)
        )
        OcrModelStatus.DOWNLOADING -> {
            val pct = (progress * 100f).toInt().coerceIn(0, 100).toString()
            localizedRes.getString(
                R.string.tr_settings_ocr_model_downloading_hint,
                pct,
                formatMb(downloadedBytes),
                formatMb(totalBytes.coerceAtLeast(1L))
            )
        }
        OcrModelStatus.ERROR -> errorMessage?.takeIf { it.isNotBlank() }
            ?: sujiString(R.string.tr_settings_ocr_model_not_installed_hint)
    }

    val buttonText = when (status) {
        OcrModelStatus.READY -> sujiString(R.string.tr_settings_ocr_model_delete)
        OcrModelStatus.DOWNLOADING -> sujiString(R.string.tr_settings_ocr_model_cancel)
        OcrModelStatus.NOT_INSTALLED, OcrModelStatus.ERROR -> sujiString(R.string.tr_settings_ocr_model_download)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsActionRow(
            title = sujiString(R.string.tr_settings_ocr_model_title),
            subtitle = subtitle,
            buttonText = buttonText,
            buttonTinted = status != OcrModelStatus.READY,
            enabled = true,
            onClick = when (status) {
                OcrModelStatus.READY -> onDelete
                OcrModelStatus.DOWNLOADING -> onCancel
                OcrModelStatus.NOT_INSTALLED, OcrModelStatus.ERROR -> onDownload
            }
        )
        if (status == OcrModelStatus.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(50)),
                color = colors.accent,
                trackColor = colors.paperDeep.copy(alpha = 0.45f)
            )
        }
        if (status == OcrModelStatus.ERROR && !errorMessage.isNullOrBlank()) {
            Text(
                text = errorMessage,
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                color = colors.danger
            )
        }
    }
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes.toDouble() / (1024.0 * 1024.0))
