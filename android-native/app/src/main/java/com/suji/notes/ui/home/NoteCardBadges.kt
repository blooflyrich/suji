package com.suji.notes.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

internal val SujiTightLineHeight = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.Both
)

internal fun sujiTightTextStyle(
    fontFamily: FontFamily,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    color: Color,
    fontWeight: FontWeight = FontWeight.Normal,
    letterSpacing: TextUnit = TextUnit.Unspecified
): TextStyle = TextStyle(
    fontFamily = fontFamily,
    fontSize = fontSize,
    lineHeight = lineHeight,
    fontWeight = fontWeight,
    letterSpacing = letterSpacing,
    color = color,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = SujiTightLineHeight
)

private val VOICE_WAVE_BARS = floatArrayOf(
    0.38f, 0.72f, 0.50f, 0.95f, 0.62f, 0.85f, 0.42f, 0.76f, 0.52f, 0.68f, 0.35f
)

@Composable
fun MaskedCardSeal(compact: Boolean = false) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    if (compact) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(colors.accentMist.copy(alpha = if (colors.isDark) 0.45f else 0.58f))
                .border(0.6.dp, colors.accent.copy(alpha = 0.22f), RoundedCornerShape(10.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(Icons.Rounded.Lock, null, tint = colors.accent, modifier = Modifier.size(11.dp))
            Spacer(Modifier.size(4.dp))
            Text("私密内容已隐藏", style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, colors.accent, FontWeight.Medium), maxLines = 1, softWrap = false)
        }
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.accentMist.copy(alpha = if (colors.isDark) 0.45f else 0.58f))
            .border(0.6.dp, colors.accent.copy(alpha = 0.22f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(colors.accentMist),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Lock, null, tint = colors.accent, modifier = Modifier.size(11.dp))
        }
        Text("私密内容已隐藏", style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, colors.accent, FontWeight.Medium), maxLines = 1, softWrap = false)
        Text("点开查看完整笔记", style = sujiTightTextStyle(fontFamily, 9.5.sp, 12.sp, colors.inkGhost), maxLines = 1, softWrap = false)
    }
}

@Composable
fun VoiceOnlyWavePreview() {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.accentMist.copy(alpha = 0.60f))
            .border(0.6.dp, colors.accent.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier.size(22.dp).clip(CircleShape).background(colors.accent),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.PlayArrow, null, tint = colors.onAccent, modifier = Modifier.size(13.dp))
        }
        Row(
            modifier = Modifier.weight(1f).height(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            VOICE_WAVE_BARS.forEach { h ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height((14f * h).dp)
                        .clip(CircleShape)
                        .background(colors.accent.copy(alpha = 0.55f))
                )
            }
        }
    }
}

@Composable
fun NoteMiniBadge(
    text: String,
    icon: ImageVector? = null
) {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier
            .height(15.dp)
            .clip(CircleShape)
            .background(colors.accentMist.copy(alpha = 0.88f))
            .padding(horizontal = 4.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (icon != null) {
            Icon(icon, null, tint = colors.accent, modifier = Modifier.size(8.dp))
        }
        Text(
            text = text,
            style = sujiTightTextStyle(LocalSujiFontFamily.current, 8.5.sp, 10.sp, colors.accent, FontWeight.Medium),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
fun OcrMatchedBadge() {
    NoteMiniBadge(
        text = sujiString(R.string.tr_search_ocr_match_badge),
        icon = Icons.Rounded.DocumentScanner
    )
}

@Composable
fun WaterfallCardFooter(note: NoteMetadata, ocrMatched: Boolean = false) {
    val colors = LocalSujiColors.current
    val metaStyle = sujiTightTextStyle(FontFamily.Monospace, 9.sp, 11.sp, colors.inkGhost)

    Row(
        modifier = Modifier.fillMaxWidth().height(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text(text = NoteDisplayUtils.formatShortDate(note.updatedAt), style = metaStyle, maxLines = 1, softWrap = false)
            if (note.isMasked || note.isVault) {
                NoteMiniBadge(text = if (note.isVault) "暗匣" else "防窥", icon = Icons.Rounded.Lock)
            }
            if (note.hasAudio && !note.isMasked) {
                NoteMiniBadge(text = "语音", icon = Icons.Rounded.Mic)
            }
            if (ocrMatched && !note.isMasked) {
                OcrMatchedBadge()
            }
        }
        if (note.category.isNotBlank()) {
            Box(
                modifier = Modifier
                    .height(15.dp)
                    .widthIn(max = 72.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colors.paperDeep.copy(alpha = 0.42f))
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = note.category.substringAfterLast('/'),
                    style = sujiTightTextStyle(LocalSujiFontFamily.current, 8.5.sp, 10.sp, colors.accent.copy(alpha = 0.88f)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            Text(
                text = sujiString(R.string.tr_common_word_count, note.wordCount),
                style = metaStyle,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun HomeEmptyState(
    inVaultView: Boolean,
    hasActiveFilter: Boolean,
    onClearFilters: () -> Unit,
    onCreateNote: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp)
            .padding(bottom = 90.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(colors.accentMist.copy(alpha = 0.80f))
                .border(0.75.dp, colors.accent.copy(alpha = 0.25f), RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = when {
                inVaultView -> "私密暗匣暂无笔记"
                hasActiveFilter -> sujiString(R.string.tr_main_search_no_results)
                else -> sujiString(R.string.tr_main_search_empty)
            },
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.ink
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                inVaultView -> "长按任意卡片即可「移入私密暗匣」，也可点右下角 + 直接在暗匣内新建"
                hasActiveFilter -> "试试更换关键词、取消印签或切换其他分类"
                else -> "轻点右下角 + 开始写下第一篇素纸笔记"
            },
            fontSize = 12.sp,
            color = colors.inkFaint,
            textAlign = TextAlign.Center,
            lineHeight = 18.sp
        )
        Spacer(Modifier.height(14.dp))
        if (hasActiveFilter) {
            SujiPill(text = "清空筛选", tinted = true, onClick = onClearFilters)
        } else {
            SujiPill(
                text = if (inVaultView) "在暗匣新建笔记" else sujiString(R.string.tr_main_sidebar_new_note),
                filled = true,
                onClick = onCreateNote
            )
        }
    }
}
