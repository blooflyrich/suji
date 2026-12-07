package com.suji.notes.ui.media

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.CropSquare
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.FormatListNumbered
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Title
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiCompactSwitch
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlin.math.roundToInt

internal val StudioBarBg = Color(0xFF161918)

@Composable
internal fun AnnotatorTopBar(
    canUndo: Boolean, canRedo: Boolean, canDelete: Boolean, cropActive: Boolean,
    hasBackup: Boolean, busy: Boolean, hasChanges: Boolean,
    onCancel: () -> Unit, onUndo: () -> Unit, onRedo: () -> Unit, onDeleteSelected: () -> Unit,
    onRotate: () -> Unit, onToggleCrop: () -> Unit, onRestoreOriginal: () -> Unit, onSave: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier.fillMaxWidth().background(StudioBarBg).statusBarsPadding().height(50.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(Modifier.height(34.dp).clip(RoundedCornerShape(50)).clickable { if (!busy) onCancel() }.padding(horizontal = 8.dp), Alignment.Center) {
            Text(sujiString(R.string.tr_annotator_cancel), style = sujiTightTextStyle(fontFamily, 12.5.sp, 15.sp, Color.White.copy(alpha = 0.88f), FontWeight.Medium), maxLines = 1, softWrap = false)
        }
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StudioIconPill(Icons.AutoMirrored.Rounded.Undo, sujiString(R.string.tr_annotator_undo), canUndo, onClick = onUndo)
            StudioIconPill(Icons.AutoMirrored.Rounded.Redo, sujiString(R.string.tr_annotator_redo), canRedo, onClick = onRedo)
            if (canDelete) {
                StudioIconPill(Icons.Rounded.DeleteOutline, sujiString(R.string.tr_annotator_delete_selected), true, tint = Color(0xFFFF8A80), onClick = onDeleteSelected)
            }
            StudioIconPill(Icons.AutoMirrored.Rounded.RotateRight, sujiString(R.string.tr_annotator_tool_rotate), !busy, onClick = onRotate)
            StudioIconPill(Icons.Rounded.Crop, sujiString(R.string.tr_annotator_tool_crop), !busy, activeBg = if (cropActive) colors.accent else null, onClick = onToggleCrop)
            if (hasBackup) {
                Row(
                    modifier = Modifier.height(31.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))
                        .clickable { if (!busy) onRestoreOriginal() }.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(Icons.Rounded.Restore, null, tint = Color(0xFFEBC176), modifier = Modifier.size(13.5.dp))
                    Text(sujiString(R.string.tr_annotator_restore_original), style = sujiTightTextStyle(fontFamily, 11.sp, 13.sp, Color(0xFFEBC176), FontWeight.Medium), maxLines = 1, softWrap = false)
                }
            }
        }
        Row(
            modifier = Modifier.height(34.dp).clip(RoundedCornerShape(50))
                .background(if (hasChanges) colors.accent else Color.White.copy(alpha = 0.20f))
                .clickable { if (!busy) onSave() }.padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (busy) CircularProgressIndicator(color = Color.White, strokeWidth = 1.8.dp, modifier = Modifier.size(13.dp))
            Text(sujiString(if (busy) R.string.tr_annotator_saving else R.string.tr_annotator_save), style = sujiTightTextStyle(fontFamily, 12.5.sp, 15.sp, Color.White, FontWeight.SemiBold), maxLines = 1, softWrap = false)
        }
    }
}

/** 始终消费点击事件（即使 `enabled == false`），杜绝连点撤销穿透到底层界面。 */
@Composable
internal fun StudioIconPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    tint: Color = Color.White,
    activeBg: Color? = null,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier.size(32.dp).clip(CircleShape).alpha(if (enabled) 1f else 0.34f)
            .background(activeBg ?: Color.White.copy(alpha = 0.11f))
            .clickable(remember { MutableInteractionSource() }, null) { if (enabled) onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(16.5.dp))
    }
}

@Composable
internal fun AnnotatorHintStrip(
    tool: AnnotatorTool, keepLocked: Boolean, cropActive: Boolean,
    readZoomScale: () -> Float, onResetZoom: () -> Unit, onExitCrop: () -> Unit
) {
    val fontFamily = LocalSujiFontFamily.current
    val zoomScale = readZoomScale()
    val hint = when {
        cropActive -> sujiString(R.string.tr_annotator_hint_crop)
        tool == AnnotatorTool.SELECT -> sujiString(R.string.tr_annotator_hint_select)
        tool == AnnotatorTool.STEP -> sujiString(R.string.tr_annotator_hint_step)
        tool == AnnotatorTool.TEXT -> sujiString(R.string.tr_annotator_hint_text)
        tool == AnnotatorTool.MOSAIC -> sujiString(R.string.tr_annotator_hint_mosaic)
        keepLocked -> sujiString(R.string.tr_annotator_hint_draw_locked)
        else -> sujiString(R.string.tr_annotator_hint_draw)
    }
    Row(
        modifier = Modifier.fillMaxWidth().background(Color(0xFF121413)).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(hint, style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, Color.White.copy(alpha = 0.56f)), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (cropActive) {
            Text(
                sujiString(R.string.tr_annotator_exit_crop),
                style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, Color(0xFFEBC176), FontWeight.Medium),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f)).clickable(onClick = onExitCrop).padding(horizontal = 8.dp, vertical = 2.dp)
            )
        } else if (zoomScale > 1.03f) {
            Text(
                "${(zoomScale * 100).roundToInt()}%",
                style = sujiTightTextStyle(FontFamily.Monospace, 10.5.sp, 13.sp, Color.White.copy(alpha = 0.85f)),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.14f)).clickable(onClick = onResetZoom).padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
internal fun AnnotatorBottomToolbar(
    activeTool: AnnotatorTool,
    activeColorArgb: Int,
    widthIndex: Int,
    keepLocked: Boolean,
    orderedTools: List<AnnotatorTool> = AnnotatorToolOrder.DEFAULT_ORDER,
    onSelectTool: (AnnotatorTool) -> Unit,
    onSelectColor: (Int) -> Unit,
    onSelectWidthIndex: (Int) -> Unit,
    onToggleLock: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Column(
        modifier = Modifier.fillMaxWidth().background(StudioBarBg).navigationBarsPadding().padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for (argb in AnnotatorSpec.PALETTE_ARGB) {
                val sel = argb == activeColorArgb
                Box(
                    modifier = Modifier.size(25.dp).clip(CircleShape)
                        .border(if (sel) 2.2.dp else 1.dp, if (sel) Color.White else Color.White.copy(alpha = 0.28f), CircleShape)
                        .padding(if (sel) 3.dp else 1.5.dp).clip(CircleShape).background(Color(argb)).clickable { onSelectColor(argb) }
                )
            }
            Spacer(Modifier.size(2.dp))
            Row(Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.09f)).padding(horizontal = 5.dp, vertical = 3.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                listOf(5.5.dp, 9.dp, 13.dp).forEachIndexed { idx, sz ->
                    val sel = idx == widthIndex
                    Box(Modifier.size(23.dp).clip(CircleShape).background(if (sel) Color.White.copy(alpha = 0.24f) else Color.Transparent).clickable { onSelectWidthIndex(idx) }, Alignment.Center) {
                        Box(Modifier.size(sz).clip(CircleShape).background(if (sel) Color.White else Color.White.copy(alpha = 0.55f)))
                    }
                }
            }
            Row(
                modifier = Modifier.height(29.dp).clip(RoundedCornerShape(50))
                    .background(if (keepLocked) colors.accent else Color.White.copy(alpha = 0.10f))
                    .clickable(onClick = onToggleLock).padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(if (keepLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen, null, tint = Color.White, modifier = Modifier.size(12.5.dp))
                Text(sujiString(R.string.tr_annotator_continuous_lock), style = sujiTightTextStyle(fontFamily, 11.sp, 13.sp, Color.White, if (keepLocked) FontWeight.SemiBold else FontWeight.Normal), maxLines = 1, softWrap = false)
            }
        }
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(orderedTools, key = { it.name }) { tool ->
                val (icon, labelRes) = annotatorToolUiSpec(tool)
                val sel = tool == activeTool
                Row(
                    modifier = Modifier
                        .animateItem()
                        .height(33.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (sel) colors.accent else Color.White.copy(alpha = 0.09f))
                        .clickable { onSelectTool(tool) }
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(icon, null, tint = Color.White, modifier = Modifier.size(14.5.dp))
                    Text(
                        text = sujiString(labelRes),
                        style = sujiTightTextStyle(
                            fontFamily,
                            11.5.sp,
                            14.sp,
                            if (sel) Color.White else Color.White.copy(alpha = 0.82f),
                            if (sel) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

private fun annotatorToolUiSpec(tool: AnnotatorTool): Pair<ImageVector, Int> = when (tool) {
    AnnotatorTool.SELECT -> Icons.Rounded.NearMe to R.string.tr_annotator_tool_select
    AnnotatorTool.BRUSH -> Icons.Rounded.Brush to R.string.tr_annotator_tool_brush
    AnnotatorTool.HIGHLIGHTER -> Icons.Rounded.Draw to R.string.tr_annotator_tool_highlighter
    AnnotatorTool.ARROW -> Icons.Rounded.NorthEast to R.string.tr_annotator_tool_arrow
    AnnotatorTool.RECT -> Icons.Rounded.CropSquare to R.string.tr_annotator_tool_rect
    AnnotatorTool.ELLIPSE -> Icons.Rounded.RadioButtonUnchecked to R.string.tr_annotator_tool_ellipse
    AnnotatorTool.TEXT -> Icons.Rounded.Title to R.string.tr_annotator_tool_text
    AnnotatorTool.STEP -> Icons.Rounded.FormatListNumbered to R.string.tr_annotator_tool_step
    AnnotatorTool.MOSAIC -> Icons.Rounded.GridOn to R.string.tr_annotator_tool_mosaic
}

/** 1:1 v3.2.2 多行文字批注弹窗（内置「底色卡片」开关，默认开启）。 */
@Composable
internal fun AnnotatorTextLabelDialog(
    request: TextEditRequest?,
    onDismiss: () -> Unit,
    onConfirm: (text: String, textBg: Boolean) -> Unit
) {
    if (request == null) return
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    var draft by remember(request) { mutableStateOf(request.initialText) }
    var textBg by remember(request) { mutableStateOf(request.initialTextBg) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.paper).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = sujiString(if (request.editingObjectId != null) R.string.tr_annotator_text_edit_title else R.string.tr_annotator_text_dialog_title),
                style = sujiTightTextStyle(fontFamily, 15.sp, 20.sp, colors.ink, FontWeight.SemiBold)
            )
            Box(
                modifier = Modifier.fillMaxWidth().heightIn(min = 68.dp, max = 140.dp).clip(RoundedCornerShape(12.dp))
                    .background(colors.paperWarm.copy(alpha = 0.72f)).border(0.85.dp, colors.paperDeep, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (draft.isEmpty()) Text(sujiString(R.string.tr_annotator_text_dialog_hint), style = sujiTightTextStyle(fontFamily, 13.5.sp, 19.sp, colors.inkGhost))
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it.take(120) },
                    textStyle = TextStyle(fontFamily = fontFamily, fontSize = 13.5.sp, lineHeight = 19.sp, color = colors.ink),
                    cursorBrush = SolidColor(colors.accent),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SujiCompactSwitch(checked = textBg, onCheckedChange = { textBg = it })
                    Text(sujiString(R.string.tr_annotator_text_bg_card), style = sujiTightTextStyle(fontFamily, 12.5.sp, 16.sp, colors.inkSoft, FontWeight.Medium))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.height(34.dp).clip(RoundedCornerShape(50)).clickable(onClick = onDismiss).padding(horizontal = 12.dp), Alignment.Center) {
                        Text(sujiString(R.string.tr_annotator_cancel), style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, colors.inkFaint, FontWeight.Medium))
                    }
                    Box(Modifier.height(34.dp).clip(RoundedCornerShape(50)).background(colors.accent).clickable { onConfirm(draft.trim(), textBg) }.padding(horizontal = 16.dp), Alignment.Center) {
                        Text(sujiString(R.string.tr_annotator_text_dialog_confirm), style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, colors.onAccent, FontWeight.SemiBold))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AnnotatorDiscardDialog(onCancel: () -> Unit, onConfirmDiscard: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Dialog(onDismissRequest = onCancel) {
        Column(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.paper).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(sujiString(R.string.tr_annotator_discard_title), style = sujiTightTextStyle(fontFamily, 15.5.sp, 20.sp, colors.ink, FontWeight.SemiBold))
            Text(sujiString(R.string.tr_annotator_discard_message), style = sujiTightTextStyle(fontFamily, 13.sp, 19.sp, colors.inkSoft))
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                Box(Modifier.height(34.dp).clip(RoundedCornerShape(50)).clickable(onClick = onCancel).padding(horizontal = 14.dp), Alignment.Center) {
                    Text(sujiString(R.string.tr_annotator_cancel), style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, colors.inkFaint, FontWeight.Medium))
                }
                Box(Modifier.height(34.dp).clip(RoundedCornerShape(50)).background(colors.danger).clickable(onClick = onConfirmDiscard).padding(horizontal = 16.dp), Alignment.Center) {
                    Text(sujiString(R.string.tr_annotator_discard_confirm), style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, Color.White, FontWeight.SemiBold))
                }
            }
        }
    }
}
