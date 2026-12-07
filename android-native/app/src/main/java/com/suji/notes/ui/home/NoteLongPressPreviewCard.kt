package com.suji.notes.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.OrientalTagPill
import com.suji.notes.ui.theme.SujiTokens
import java.io.File

/**
 * 2A 长按浮卡上方独立聚焦预览卡片（保持与瀑布流卡片一致的排版密度与首部封面判定）。
 */
@Composable
internal fun FocusedMiniNotePreviewCard(
    note: NoteMetadata,
    resolveCoverFile: (String) -> File
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val context = LocalContext.current
    val untitled = sujiString(R.string.tr_common_untitled_note)
    val blankLabel = sujiString(R.string.tr_common_blank_note)
    val uncatLabel = sujiString(R.string.tr_main_category_uncategorized)

    val coverRef = remember(note.id, note.updatedAt, note.coverImage, note.coverIsLeading, note.privacy) {
        if (CoverMetaCache.isCoverAtLeadingPosition(note)) note.coverImage else null
    }
    var imgFailed by remember(coverRef) { mutableStateOf(false) }
    var isTallCover by remember(coverRef) {
        mutableStateOf(coverRef != null && CoverMetaCache.isTallPortrait(coverRef))
    }

    val titleText = remember(note.title, note.preview, note.privacy, untitled) {
        NoteDisplayUtils.getDisplayTitle(note, untitledLabel = untitled)
    }
    val previewText = remember(note.preview, note.hasAudio, blankLabel) {
        NoteDisplayUtils.displayPreview(note.preview).ifEmpty { if (note.hasAudio) "语音记录" else blankLabel }
    }
    val visibleTags = remember(note.tags) { note.tags.take(2) }
    val prismTint = remember(note.id, note.isMasked, note.tags, coverRef, colors.accentHex, colors.isDark) {
        val rawRgb = if (coverRef != null) CoverMetaCache.getRawRgb(coverRef) else null
        CoverMetaCache.resolveCardPrismTint(note, rawRgb, colors.accentHex, colors.isDark)
    }

    SujiGlassSurface(
        hazeState = null,
        shape = RoundedCornerShape(SujiTokens.CardRadiusGlass),
        prismTint = prismTint,
        enablePrism = true,
        elevation = 9.dp,
        blurRadius = 16.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (coverRef != null && !imgFailed) {
                val model = remember(coverRef) {
                    if (coverRef.startsWith("http", true)) coverRef else resolveCoverFile(coverRef)
                }
                val req = remember(context, model, coverRef) {
                    ImageRequest.Builder(context).data(model).memoryCacheKey("lp_$coverRef").build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = CoverMetaCache.coverCropAlignment(isTallCover),
                    onError = { imgFailed = true },
                    onSuccess = { result ->
                        val image = result.result.image
                        CoverMetaCache.putAspect(coverRef, image.width, image.height)
                        val tall = CoverMetaCache.isTallPortraitRatio(image.width, image.height)
                        if (tall != isTallCover) isTallCover = tall
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(max = 104.dp).background(colors.paperDeep.copy(alpha = 0.25f))
                )
                HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.28f), thickness = 0.5.dp)
            }

            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 11.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = titleText,
                        style = sujiTightTextStyle(fontFamily, 13.5.sp, 18.sp, colors.ink, FontWeight.Bold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (note.isMasked || note.isVault) {
                        NoteMiniBadge(if (note.isVault) "暗匣" else "防窥", Icons.Rounded.Lock)
                    }
                }
                Spacer(Modifier.height(5.dp))
                if (note.isMasked) {
                    MaskedCardSeal(compact = true)
                } else {
                    Text(
                        text = previewText,
                        style = sujiTightTextStyle(fontFamily, 11.sp, 16.sp, colors.inkFaint),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (visibleTags.isNotEmpty()) {
                    Spacer(Modifier.height(7.dp))
                    Row(
                        modifier = Modifier.height(17.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        visibleTags.forEach { tag ->
                            OrientalTagPill(tag = tag, compact = true, modifier = Modifier.widthIn(max = 88.dp))
                        }
                    }
                }
                Spacer(Modifier.height(7.dp))
                HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.28f), thickness = 0.5.dp)
                Spacer(Modifier.height(5.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().height(15.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = note.category.ifBlank { uncatLabel },
                        style = sujiTightTextStyle(fontFamily, 9.5.sp, 11.sp, colors.inkGhost),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${NoteDisplayUtils.formatShortDate(note.updatedAt)} · ${sujiString(R.string.tr_common_word_count, note.wordCount)}",
                        style = sujiTightTextStyle(FontFamily.Monospace, 9.sp, 11.sp, colors.inkGhost),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}
