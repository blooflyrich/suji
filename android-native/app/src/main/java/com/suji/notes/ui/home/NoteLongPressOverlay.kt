package com.suji.notes.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.ExperimentalHazeApi
import dev.chrisbanes.haze.HazeInputScale
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import java.io.File

@Stable
private class LongPressMotionStates(
    val backdropProgress: State<Float>,
    val cardScale: State<Float>,
    val cardAlpha: State<Float>,
    val cardLiftDp: State<Float>,
    val menuScale: State<Float>,
    val menuAlpha: State<Float>,
    val menuDropDp: State<Float>,
    val breathPhase: State<Float>
)

@Composable
private fun rememberLongPressMotion(
    transition: Transition<Boolean>
): LongPressMotionStates {
    val backdropProgress = transition.animateFloat(
        transitionSpec = {
            if (targetState) tween(260, easing = SujiTokens.EaseOut) else tween(210, easing = SujiTokens.EaseOut)
        },
        label = "bgFade"
    ) { if (it) 1f else 0f }

    val cardScale = transition.animateFloat(
        transitionSpec = {
            if (targetState) spring(dampingRatio = 0.74f, stiffness = 420f) else tween(185, easing = SujiTokens.EaseOut)
        },
        label = "cardScale"
    ) { if (it) 1f else 0.88f }

    val cardAlpha = transition.animateFloat(
        transitionSpec = {
            if (targetState) tween(200, easing = SujiTokens.EaseOut) else tween(165, easing = SujiTokens.EaseOut)
        },
        label = "cardAlpha"
    ) { if (it) 1f else 0f }

    val cardLiftDp = transition.animateFloat(
        transitionSpec = {
            if (targetState) spring(dampingRatio = 0.78f, stiffness = 400f) else tween(180, easing = SujiTokens.EaseOut)
        },
        label = "cardLift"
    ) { if (it) 0f else 14f }

    val menuScale = transition.animateFloat(
        transitionSpec = {
            if (targetState) spring(dampingRatio = 0.78f, stiffness = 340f) else tween(160, easing = SujiTokens.EaseOut)
        },
        label = "menuScale"
    ) { if (it) 1f else 0.88f }

    val menuAlpha = transition.animateFloat(
        transitionSpec = {
            if (targetState) tween(230, delayMillis = 45, easing = SujiTokens.EaseOut)
            else tween(145, easing = SujiTokens.EaseOut)
        },
        label = "menuAlpha"
    ) { if (it) 1f else 0f }

    val menuDropDp = transition.animateFloat(
        transitionSpec = {
            if (targetState) spring(dampingRatio = 0.80f, stiffness = 350f) else tween(160, easing = SujiTokens.EaseOut)
        },
        label = "menuDrop"
    ) { if (it) 0f else -10f }

    // 悬停期极克制的轻盈悬浮呼吸感（0.7% 缩放 + 2dp 微浮），State 仅在 graphicsLayer 阶段消费实现 0 重组
    val breathTransition = rememberInfiniteTransition(label = "cardBreath")
    val breathPhase = breathTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathPhase"
    )

    return remember(transition) {
        LongPressMotionStates(
            backdropProgress = backdropProgress,
            cardScale = cardScale,
            cardAlpha = cardAlpha,
            cardLiftDp = cardLiftDp,
            menuScale = menuScale,
            menuAlpha = menuAlpha,
            menuDropDp = menuDropDp,
            breathPhase = breathPhase
        )
    }
}

/**
 * 1:1 Apple iOS 悬浮聚焦液态玻璃长按浮卡（方案 2A · 分层弹簧与呼吸感编舞）：
 * 1. 全屏背景独立渐融高斯虚化（0dp ↔ 22dp，绝不整体缩放），退场保留缓存节点完整播完回弹淡出；
 * 2. 上方 252dp 预览卡采用轻弹性弹簧浮起，悬停时带微不可察的 2.6s 轻盈悬浮呼吸感；
 * 3. 下方 224dp 阶梯菜单错峰 45ms 自卡片下缘柔和绽开，左右 44dp+ 充裕虚化留白一触即退。
 */
@OptIn(ExperimentalHazeApi::class)
@Composable
fun NoteLongPressOverlay(
    note: NoteMetadata?,
    dockHaze: HazeState,
    resolveCoverFile: (String) -> File,
    onDismiss: () -> Unit,
    onSetPrivacy: (String, String) -> Unit,
    onTogglePin: (String) -> Unit,
    onOpenTags: (NoteMetadata) -> Unit,
    onOpenMoveCategory: (NoteMetadata) -> Unit,
    onOpenPoster: (NoteMetadata) -> Unit,
    onExportMarkdown: (NoteMetadata) -> Unit,
    onDeleteNote: (String) -> Unit
) {
    var cachedNote by remember { mutableStateOf<NoteMetadata?>(null) }
    if (note != null) {
        cachedNote = note
        BackHandler(onBack = onDismiss)
    }

    val isVisible = note != null
    val transition = updateTransition(targetState = isVisible, label = "longPress2A")

    LaunchedEffect(transition.currentState, transition.targetState) {
        if (!transition.currentState && !transition.targetState) {
            cachedNote = null
        }
    }

    val activeNote = cachedNote ?: return
    val colors = LocalSujiColors.current
    val density = LocalDensity.current
    val motion = rememberLongPressMotion(transition)
    val isVisibleState = rememberUpdatedState(isVisible)
    val scrimMaxAlpha = if (colors.isDark) 0.46f else 0.24f
    val backdropHazeStyle = remember(colors.paper, colors.ink, scrimMaxAlpha) {
        HazeStyle(
            backgroundColor = colors.paper,
            tint = HazeTint(colors.ink.copy(alpha = scrimMaxAlpha)),
            blurRadius = 20.dp,
            noiseFactor = 0f
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = isVisible,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = motion.backdropProgress.value }
                .hazeEffect(state = dockHaze) {
                    style = backdropHazeStyle
                    inputScale = HazeInputScale.Fixed(0.30f)
                }
        )
        Column(
            modifier = Modifier
                .padding(horizontal = 44.dp, vertical = 36.dp)
                .widthIn(max = 252.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            Box(
                modifier = Modifier.graphicsLayer {
                    val breath = if (isVisibleState.value) motion.breathPhase.value else 0f
                    val finalScale = motion.cardScale.value * (1f + 0.007f * breath)
                    scaleX = finalScale
                    scaleY = finalScale
                    alpha = motion.cardAlpha.value
                    translationY = with(density) { (motion.cardLiftDp.value - 2f * breath).dp.toPx() }
                }
            ) {
                FocusedMiniNotePreviewCard(activeNote, resolveCoverFile)
            }

            Box(
                modifier = Modifier.graphicsLayer {
                    transformOrigin = TransformOrigin(0.5f, 0.08f)
                    val s = motion.menuScale.value
                    scaleX = s
                    scaleY = s
                    alpha = motion.menuAlpha.value
                    translationY = with(density) { motion.menuDropDp.value.dp.toPx() }
                }
            ) {
                FocusedGlassActionMenu(
                    note = activeNote,
                    onDismiss = onDismiss,
                    onSetPrivacy = onSetPrivacy,
                    onTogglePin = onTogglePin,
                    onOpenTags = onOpenTags,
                    onOpenMoveCategory = onOpenMoveCategory,
                    onOpenPoster = onOpenPoster,
                    onExportMarkdown = onExportMarkdown,
                    onDeleteNote = onDeleteNote
                )
            }
        }
    }
}

@Composable
private fun FocusedGlassActionMenu(
    note: NoteMetadata,
    onDismiss: () -> Unit,
    onSetPrivacy: (String, String) -> Unit,
    onTogglePin: (String) -> Unit,
    onOpenTags: (NoteMetadata) -> Unit,
    onOpenMoveCategory: (NoteMetadata) -> Unit,
    onOpenPoster: (NoteMetadata) -> Unit,
    onExportMarkdown: (NoteMetadata) -> Unit,
    onDeleteNote: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val dividerColor = colors.paperDeep.copy(alpha = 0.28f)
    val bandColor = colors.paperDeep.copy(alpha = if (colors.isDark) 0.30f else 0.22f)

    SujiGlassSurface(
        hazeState = null,
        shape = RoundedCornerShape(SujiTokens.CardRadiusGlass),
        enablePrism = false,
        elevation = 12.dp,
        modifier = Modifier
            .width(224.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(vertical = 3.dp)) {
                ContextMenuRow(
                    icon = Icons.Rounded.VisibilityOff,
                    label = if (note.isMasked) "取消防窥隐藏" else "防窥隐藏",
                    active = note.isMasked,
                    activeBadge = if (note.isMasked) "已开启" else null,
                    onClick = { onDismiss(); onSetPrivacy(note.id, if (note.isMasked) "" else "masked") }
                )
                HorizontalDivider(color = dividerColor, thickness = 0.55.dp, modifier = Modifier.padding(horizontal = 15.dp))
                ContextMenuRow(
                    icon = Icons.Rounded.Lock,
                    label = if (note.isVault) "移出私密暗匣" else "移入私密暗匣",
                    active = note.isVault,
                    activeBadge = if (note.isVault) "暗匣中" else null,
                    onClick = { onDismiss(); onSetPrivacy(note.id, if (note.isVault) "" else "vault") }
                )
            }
            Box(Modifier.fillMaxWidth().height(4.5.dp).background(bandColor))
            Column(modifier = Modifier.padding(vertical = 3.dp)) {
                ContextMenuRow(
                    icon = Icons.Rounded.PushPin,
                    label = if (note.pinned) "取消置顶" else "置顶笔记",
                    active = note.pinned,
                    iconRotation = 25f,
                    onClick = { haptics.confirm(); onDismiss(); onTogglePin(note.id) }
                )
                HorizontalDivider(color = dividerColor, thickness = 0.55.dp, modifier = Modifier.padding(horizontal = 15.dp))
                ContextMenuRow(Icons.AutoMirrored.Rounded.Label, "管理印签", onClick = { onDismiss(); onOpenTags(note) })
                HorizontalDivider(color = dividerColor, thickness = 0.55.dp, modifier = Modifier.padding(horizontal = 15.dp))
                ContextMenuRow(Icons.AutoMirrored.Rounded.DriveFileMove, "移动分类", onClick = { onDismiss(); onOpenMoveCategory(note) })
                HorizontalDivider(color = dividerColor, thickness = 0.55.dp, modifier = Modifier.padding(horizontal = 15.dp))
                ContextMenuRow(Icons.Rounded.Image, "生成素记长图", onClick = { onDismiss(); onOpenPoster(note) })
                HorizontalDivider(color = dividerColor, thickness = 0.55.dp, modifier = Modifier.padding(horizontal = 15.dp))
                ContextMenuRow(Icons.Rounded.FileUpload, sujiString(R.string.tr_note_menu_export), onClick = { onDismiss(); onExportMarkdown(note) })
            }
            Box(Modifier.fillMaxWidth().height(4.5.dp).background(bandColor))
            Column(modifier = Modifier.padding(vertical = 3.dp)) {
                ContextMenuRow(
                    icon = Icons.Rounded.DeleteOutline,
                    label = "移入回收站",
                    tintOverride = colors.danger,
                    onClick = { haptics.destructive(); onDismiss(); onDeleteNote(note.id) }
                )
            }
        }
    }
}

@Composable
private fun ContextMenuRow(
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    activeBadge: String? = null,
    tintOverride: Color? = null,
    iconRotation: Float = 0f,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val textColor = tintOverride ?: if (active) colors.accent else colors.ink
    val iconColor = tintOverride ?: if (active) colors.accent else colors.inkFaint

    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 15.dp, vertical = 9.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(icon, null, tint = iconColor, modifier = Modifier.size(15.dp).rotate(iconRotation))
            Text(
                text = label,
                style = sujiTightTextStyle(
                    fontFamily = fontFamily,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    color = textColor,
                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (activeBadge != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = activeBadge,
                    style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, colors.accent, FontWeight.Medium),
                    maxLines = 1,
                    softWrap = false
                )
                Icon(Icons.Rounded.Check, null, tint = colors.accent, modifier = Modifier.size(12.dp))
            }
        }
    }
}
