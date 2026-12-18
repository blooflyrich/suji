package com.suji.notes.ui.media

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.LocalSujiResources
import com.suji.notes.core.OcrModelState
import com.suji.notes.core.OcrModelStatus
import com.suji.notes.core.OcrSidecarV1
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlin.math.roundToInt

private val SheetGlassBg = Color(0xE0181A18)
private val SheetGlassBorder = Color(0x36FFFFFF)
private val SheetGlassInk = Color(0xFFF6F4EE)
private val SheetGlassMuted = Color(0xB8F6F4EE)
private val SheetActionBg = Color(0x22FFFFFF)
private val SheetPrimaryBg = Color(0xFF2D5A3D)
private val TopGlassBg = Color(0xCC161816)
private val TopGlassBorder = Color(0x38FFFFFF)
private val TopGlassDivider = Color(0x2EFFFFFF)

@Composable
internal fun LightboxTopBar(
    currentIndex: Int,
    totalCount: Int,
    zoomScale: Float,
    onResetZoom: () -> Unit,
    showAnnotate: Boolean,
    showSave: Boolean,
    showOcr: Boolean,
    ocrReady: Boolean,
    saving: Boolean,
    onOcr: () -> Unit,
    onAnnotate: () -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit
) {
    val fontFamily = LocalSujiFontFamily.current
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.66f), 0.58f to Color.Black.copy(alpha = 0.28f), 1f to Color.Transparent))
            .statusBarsPadding().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier.height(34.dp).clip(pillShape).background(TopGlassBg).border(0.85.dp, TopGlassBorder, pillShape).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("${currentIndex + 1} / $totalCount", fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = SheetGlassInk, maxLines = 1, softWrap = false)
        }
        if (zoomScale > 1.05f) {
            Box(
                modifier = Modifier.height(34.dp).clip(pillShape).background(TopGlassBg).border(0.85.dp, TopGlassBorder, pillShape).clickable(onClick = onResetZoom).padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("${(zoomScale * 100f).roundToInt()}%", fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = SheetGlassInk, maxLines = 1, softWrap = false)
            }
        }
        Spacer(Modifier.weight(1f))
        if (showAnnotate || showSave || showOcr) {
            Row(
                modifier = Modifier.height(36.dp).clip(pillShape).background(TopGlassBg).border(0.85.dp, TopGlassBorder, pillShape).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showOcr) {
                    Row(
                        modifier = Modifier.height(30.dp).clip(pillShape).clickable(onClick = onOcr).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.DocumentScanner, null, tint = SheetGlassInk, modifier = Modifier.size(14.dp))
                        Text(sujiString(R.string.tr_lightbox_ocr), style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, SheetGlassInk, FontWeight.Medium), maxLines = 1, softWrap = false)
                        if (ocrReady) Box(Modifier.size(5.dp).clip(CircleShape).background(Color(0xFF5FC085)))
                    }
                }
                if (showOcr && (showAnnotate || showSave)) Box(Modifier.width(0.8.dp).height(14.dp).background(TopGlassDivider))
                if (showAnnotate) {
                    Row(
                        modifier = Modifier.height(30.dp).clip(pillShape).clickable(onClick = onAnnotate).padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(Icons.Rounded.Brush, null, tint = SheetGlassInk, modifier = Modifier.size(15.dp))
                        Text(sujiString(R.string.tr_lightbox_annotate), style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, SheetGlassInk, FontWeight.Medium), maxLines = 1, softWrap = false)
                    }
                }
                if (showAnnotate && showSave) Box(Modifier.width(0.8.dp).height(14.dp).background(TopGlassDivider))
                if (showSave) {
                    val ink = SheetGlassInk.copy(alpha = if (saving) 0.45f else 1f)
                    Row(
                        modifier = Modifier.height(30.dp).clip(pillShape).clickable { if (!saving) onSave() }.padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.Download, null, tint = ink, modifier = Modifier.size(15.dp))
                        Text(sujiString(R.string.tr_lightbox_save_to_gallery), style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, ink, FontWeight.Medium), maxLines = 1, softWrap = false)
                    }
                }
            }
        }
        Box(
            modifier = Modifier.size(36.dp).clip(CircleShape).background(TopGlassBg).border(0.85.dp, TopGlassBorder, CircleShape).clickable(onClick = onClose),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, sujiString(R.string.tr_lightbox_close), tint = SheetGlassInk, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun LightboxPageDots(current: Int, total: Int) {
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .navigationBarsPadding()
            .padding(bottom = 22.dp)
            .clip(pillShape)
            .background(Color(0xCC161816))
            .border(0.8.dp, Color(0x38FFFFFF), pillShape)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val maxDots = total.coerceAtMost(12)
        for (i in 0 until maxDots) {
            val active = i == current.coerceAtMost(maxDots - 1)
            Box(
                Modifier
                    .size(if (active) 7.dp else 5.dp)
                    .clip(CircleShape)
                    .background(if (active) SheetGlassInk else SheetGlassInk.copy(alpha = 0.36f))
            )
        }
    }
}

/**
 * 灯箱底部半透明「识字」浮层（严格遵守第 31 条：显式屏蔽点击穿透，支持自由框选与一键复制）。
 */
@Composable
internal fun ImageLightboxOcrSheet(
    visible: Boolean,
    loading: Boolean,
    sidecar: OcrSidecarV1?,
    errorMessage: String?,
    modelMissing: Boolean,
    modelState: OcrModelState,
    onDownloadModels: () -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val copiedToast = sujiString(R.string.tr_lightbox_ocr_copied)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 3 },
        exit = fadeOut() + slideOutVertically { it / 3 },
        modifier = modifier
    ) {
        val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(SheetGlassBg)
                .border(0.8.dp, SheetGlassBorder, shape)
                .clickable(remember { MutableInteractionSource() }, null) {}
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            OcrSheetHeader(
                loading = loading,
                hasText = sidecar?.hasText == true,
                onRescan = onRescan,
                onCopyAll = {
                    val text = sidecar?.text?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("ocr", text))
                        onToast(copiedToast)
                    }
                },
                onDismiss = onDismiss
            )
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = SheetGlassBorder.copy(alpha = 0.55f), thickness = 0.6.dp)
            Spacer(Modifier.height(10.dp))
            OcrSheetBody(
                loading = loading,
                sidecar = sidecar,
                errorMessage = errorMessage,
                modelMissing = modelMissing,
                modelState = modelState,
                onDownloadModels = onDownloadModels
            )
        }
    }
}

@Composable
private fun OcrSheetHeader(
    loading: Boolean,
    hasText: Boolean,
    onRescan: () -> Unit,
    onCopyAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val fontFamily = LocalSujiFontFamily.current
    val pillShape = RoundedCornerShape(50)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = sujiString(R.string.tr_lightbox_ocr_title),
            style = sujiTightTextStyle(fontFamily, 14.sp, 18.sp, SheetGlassInk, FontWeight.SemiBold),
            modifier = Modifier.weight(1f)
        )
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(pillShape)
                .background(SheetActionBg)
                .clickable { if (!loading) onRescan() }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(Icons.Rounded.Refresh, null, tint = SheetGlassInk.copy(alpha = if (loading) 0.45f else 1f), modifier = Modifier.size(14.dp))
            Text(
                text = sujiString(R.string.tr_lightbox_ocr_rerun),
                style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, SheetGlassInk.copy(alpha = if (loading) 0.45f else 1f)),
                maxLines = 1,
                softWrap = false
            )
        }
        if (hasText) {
            Row(
                modifier = Modifier
                    .height(30.dp)
                    .clip(pillShape)
                    .background(SheetPrimaryBg)
                    .clickable(onClick = onCopyAll)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Rounded.ContentCopy, null, tint = SheetGlassInk, modifier = Modifier.size(13.dp))
                Text(
                    text = sujiString(R.string.tr_lightbox_ocr_copy_all),
                    style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, SheetGlassInk, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(SheetActionBg)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, sujiString(R.string.tr_lightbox_close), tint = SheetGlassInk, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun OcrSheetBody(
    loading: Boolean,
    sidecar: OcrSidecarV1?,
    errorMessage: String?,
    modelMissing: Boolean,
    modelState: OcrModelState,
    onDownloadModels: () -> Unit
) {
    val context = LocalContext.current
    val localizedRes = LocalSujiResources.current ?: context.resources
    val fontFamily = LocalSujiFontFamily.current
    val scrollState = rememberScrollState()
    val pillShape = RoundedCornerShape(50)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp, max = 230.dp)
            .verticalScroll(scrollState)
    ) {
        when {
            loading -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 8.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 1.8.dp, color = SheetGlassInk)
                Text(
                    text = sujiString(R.string.tr_lightbox_ocr_loading),
                    fontFamily = fontFamily,
                    fontSize = 13.sp,
                    color = SheetGlassMuted
                )
            }
            modelMissing && sidecar == null -> Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Text(
                    text = sujiString(R.string.tr_lightbox_ocr_model_missing_hint),
                    fontFamily = fontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    color = SheetGlassMuted
                )
                if (modelState.status == OcrModelStatus.DOWNLOADING) {
                    val pct = (modelState.progress * 100f).toInt().coerceIn(0, 100).toString()
                    Text(
                        text = localizedRes.getString(R.string.tr_lightbox_ocr_downloading_model, pct),
                        fontFamily = fontFamily,
                        fontSize = 12.sp,
                        color = SheetGlassInk
                    )
                    LinearProgressIndicator(
                        progress = { modelState.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(pillShape),
                        color = Color(0xFF5FC085),
                        trackColor = SheetActionBg
                    )
                } else {
                    if (modelState.status == OcrModelStatus.ERROR && !modelState.errorMessage.isNullOrBlank()) {
                        Text(
                            text = modelState.errorMessage,
                            fontFamily = fontFamily,
                            fontSize = 11.5.sp,
                            color = Color(0xFFF28B82)
                        )
                    }
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(pillShape)
                            .background(SheetPrimaryBg)
                            .clickable(onClick = onDownloadModels)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = sujiString(R.string.tr_lightbox_ocr_download_model),
                            style = sujiTightTextStyle(fontFamily, 12.sp, 14.sp, SheetGlassInk, FontWeight.Medium),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            !errorMessage.isNullOrBlank() -> Text(
                text = errorMessage,
                fontFamily = fontFamily,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = Color(0xFFF28B82)
            )
            sidecar?.hasText == true -> SelectionContainer {
                Text(
                    text = sidecar.text,
                    fontFamily = fontFamily,
                    fontSize = 13.5.sp,
                    lineHeight = 21.sp,
                    color = SheetGlassInk,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                )
            }
            else -> Text(
                text = sujiString(R.string.tr_lightbox_ocr_empty),
                fontFamily = fontFamily,
                fontSize = 13.sp,
                color = SheetGlassMuted,
                modifier = Modifier.padding(vertical = 6.dp)
            )
        }
    }
}
