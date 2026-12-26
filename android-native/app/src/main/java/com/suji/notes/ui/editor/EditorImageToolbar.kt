package com.suji.notes.ui.editor

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

/** 图片反色悬浮操作条纯 Kotlin 几何与边界规则（供 JVM 单测锁定）。 */
internal object ImageToolbarLayoutSpec {
    const val MIN_ZOOM_PCT = 20
    const val MAX_ZOOM_PCT = 100

    fun canZoomOut(activePct: Int): Boolean = activePct > MIN_ZOOM_PCT
    fun canZoomIn(activePct: Int): Boolean = activePct < MAX_ZOOM_PCT
    fun formatPercent(activePct: Int): String = "${activePct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)}%"
    fun startPaddingDp(): Float = 6f
    fun endPaddingDp(hasDelete: Boolean): Float = if (hasDelete) 8f else 8f
    fun showDeleteDivider(hasDelete: Boolean): Boolean = hasDelete
}

/** 高对比度反色编辑悬浮条（浅色宣纸配墨玉深底，暗夜纸配暖白瓷底，紧凑均衡且防触摸穿透）。 */
@Composable
internal fun ImageResizeToolbar(
    activePct: Int,
    isAdaptive: Boolean,
    onStep: (Int) -> Unit,
    onReset: () -> Unit,
    onPreview: () -> Unit,
    onAnnotate: (() -> Unit)?,
    onDelete: (() -> Unit)?
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val pillBg = if (colors.isDark) Color(0xFFF2EDE4) else Color(0xFF1F2421)
    val pillFg = if (colors.isDark) Color(0xFF191B19) else Color(0xFFF7F4EE)
    val pillAccent = if (colors.isDark) Color(0xFF265C3E) else Color(0xFF7BD19C)
    val pillRim = if (colors.isDark) Color.White else Color.White.copy(alpha = 0.16f)
    val pillShape = RoundedCornerShape(50)
    val hasDelete = onDelete != null
    val canOut = ImageToolbarLayoutSpec.canZoomOut(activePct)
    val canIn = ImageToolbarLayoutSpec.canZoomIn(activePct)
    val fitEnabled = !isAdaptive
    val fitInteraction = remember { MutableInteractionSource() }
    val rootInteraction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .shadow(10.dp, pillShape, spotColor = Color.Black.copy(alpha = if (colors.isDark) 0.45f else 0.30f))
            .clip(pillShape)
            .background(pillBg)
            .border(0.9.dp, pillRim, pillShape)
            .clickable(interactionSource = rootInteraction, indication = null) {}
            .horizontalScroll(rememberScrollState())
            .padding(
                start = ImageToolbarLayoutSpec.startPaddingDp().dp,
                end = ImageToolbarLayoutSpec.endPaddingDp(hasDelete).dp,
                top = 3.5.dp,
                bottom = 3.5.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp)
    ) {
        // 左侧紧凑缩放步进器：收紧 - / 100% / + 为一体化控件组
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            ImageToolbarIconButton(
                icon = Icons.Rounded.Remove,
                desc = sujiString(R.string.tr_image_editor_toolbar_zoom_out),
                enabled = canOut,
                tint = pillFg,
                width = 24.dp,
                iconSize = 14.dp
            ) { onStep(-10) }
            Text(
                text = ImageToolbarLayoutSpec.formatPercent(activePct),
                style = sujiTightTextStyle(fontFamily, 11.5.sp, 11.5.sp, pillFg, FontWeight.SemiBold)
                    .copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 34.dp).padding(horizontal = 1.dp)
            )
            ImageToolbarIconButton(
                icon = Icons.Rounded.Add,
                desc = sujiString(R.string.tr_image_editor_toolbar_zoom_in),
                enabled = canIn,
                tint = pillFg,
                width = 24.dp,
                iconSize = 14.dp
            ) { onStep(10) }
        }
        Box(
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(50))
                .clickable(
                    interactionSource = fitInteraction,
                    indication = if (fitEnabled) LocalIndication.current else null
                ) { if (fitEnabled) onReset() }
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = sujiString(R.string.tr_image_editor_toolbar_fit),
                style = sujiTightTextStyle(
                    fontFamily, 11.5.sp, 11.5.sp,
                    if (isAdaptive) pillFg.copy(alpha = 0.38f) else pillAccent,
                    FontWeight.SemiBold
                ),
                maxLines = 1,
                softWrap = false
            )
        }
        Box(Modifier.padding(horizontal = 3.5.dp).width(0.8.dp).height(13.dp).background(pillFg.copy(alpha = 0.22f)))
        ImageToolbarActionPill(
            icon = Icons.Rounded.ZoomIn,
            iconSize = 13.5.dp,
            label = sujiString(R.string.tr_image_editor_toolbar_preview),
            tint = pillFg,
            onClick = onPreview
        )
        if (onAnnotate != null) {
            ImageToolbarActionPill(
                icon = Icons.Rounded.Edit,
                iconSize = 13.dp,
                label = sujiString(R.string.tr_image_editor_toolbar_annotate),
                tint = pillFg,
                onClick = onAnnotate
            )
        }
        if (ImageToolbarLayoutSpec.showDeleteDivider(hasDelete) && onDelete != null) {
            Box(Modifier.padding(horizontal = 3.dp).width(0.8.dp).height(13.dp).background(pillFg.copy(alpha = 0.18f)))
            ImageToolbarIconButton(
                icon = Icons.Rounded.DeleteOutline,
                desc = sujiString(R.string.tr_image_editor_toolbar_delete),
                enabled = true,
                tint = if (colors.isDark) Color(0xFFC0392B) else Color(0xFFFF8A80),
                width = 28.dp,
                iconSize = 15.dp,
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun ImageToolbarActionPill(
    icon: ImageVector,
    iconSize: Dp,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(iconSize))
        Text(
            text = label,
            style = sujiTightTextStyle(fontFamily, 11.5.sp, 11.5.sp, tint, FontWeight.Medium),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun ImageToolbarIconButton(
    icon: ImageVector,
    desc: String,
    enabled: Boolean,
    tint: Color,
    width: Dp,
    iconSize: Dp,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(width = width, height = 28.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = if (enabled) LocalIndication.current else null
            ) { if (enabled) onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (enabled) tint else tint.copy(alpha = 0.34f), modifier = Modifier.size(iconSize))
    }
}

@Composable
internal fun EditorTinyIconChip(
    icon: ImageVector,
    desc: String,
    enabled: Boolean = true,
    tint: Color = LocalSujiColors.current.inkSoft,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = if (enabled) LocalIndication.current else null
            ) { if (enabled) onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (enabled) tint else tint.copy(alpha = 0.34f), modifier = Modifier.size(15.dp))
    }
}
