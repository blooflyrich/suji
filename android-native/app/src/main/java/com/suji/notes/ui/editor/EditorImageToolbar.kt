package com.suji.notes.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

/** 高对比度反色编辑悬浮条（浅色宣纸配墨玉深底，暗夜纸配暖白瓷底，一眼可辨绝不融于背景）。 */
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

    Row(
        modifier = Modifier
            .shadow(10.dp, pillShape, spotColor = Color.Black.copy(alpha = if (colors.isDark) 0.45f else 0.30f))
            .clip(pillShape)
            .background(pillBg)
            .border(0.9.dp, pillRim, pillShape)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        EditorTinyIconChip(Icons.Rounded.Remove, "缩小 10%", enabled = activePct > 20, tint = pillFg) { onStep(-10) }
        Text(
            text = "$activePct%",
            style = sujiTightTextStyle(FontFamily.Monospace, 11.5.sp, 12.5.sp, pillFg, FontWeight.SemiBold),
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        EditorTinyIconChip(Icons.Rounded.Add, "放大 10%", enabled = activePct < 100, tint = pillFg) { onStep(10) }
        Text(
            text = "适应",
            style = sujiTightTextStyle(
                fontFamily, 11.5.sp, 12.5.sp,
                if (isAdaptive) pillFg.copy(alpha = 0.40f) else pillAccent,
                FontWeight.SemiBold
            ),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable(enabled = !isAdaptive, onClick = onReset)
                .padding(horizontal = 7.dp, vertical = 4.dp)
        )
        Box(Modifier.padding(horizontal = 3.dp).width(0.8.dp).height(14.dp).background(pillFg.copy(alpha = 0.22f)))
        Row(
            modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onPreview).padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.5.dp)
        ) {
            Icon(Icons.Rounded.ZoomIn, null, tint = pillFg, modifier = Modifier.size(13.5.dp))
            Text("大图", style = sujiTightTextStyle(fontFamily, 11.5.sp, 12.5.sp, pillFg, FontWeight.Medium))
        }
        if (onAnnotate != null) {
            Row(
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onAnnotate).padding(horizontal = 7.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.5.dp)
            ) {
                Icon(Icons.Rounded.Edit, null, tint = pillFg, modifier = Modifier.size(12.5.dp))
                Text("标注", style = sujiTightTextStyle(fontFamily, 11.5.sp, 12.5.sp, pillFg, FontWeight.Medium))
            }
        }
        if (onDelete != null) {
            EditorTinyIconChip(
                icon = Icons.Rounded.DeleteOutline,
                desc = "删除图片",
                tint = if (colors.isDark) Color(0xFFC0392B) else Color(0xFFFF8A80),
                onClick = onDelete
            )
        }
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
    Box(
        modifier = Modifier.size(28.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (enabled) tint else tint.copy(alpha = 0.34f), modifier = Modifier.size(15.dp))
    }
}
