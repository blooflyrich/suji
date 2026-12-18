package com.suji.notes.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.toBitmap
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.NoteSearchHitV2
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.design.sujiPressScale
import com.suji.notes.ui.state.EditorAnchorOrigin
import com.suji.notes.ui.state.HomeFilterEngine
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.OrientalTagPill
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 1:1 精修双列图文瀑布流卡片墙：
 * - Coil3 内存缓存 + `CoverMetaCache` 首帧锁高 + 仅首部含图笔记呈现顶部封面；
 * - 创意视觉级垂直韵律：`includeFontPadding = false`、Bold 700 墨韵标题、单行扁平 16.5dp 微标签、16dp 激光对齐底栏。
 */
@Composable
fun WaterfallNoteWall(
    notes: List<NoteMetadata>,
    gridState: LazyStaggeredGridState,
    bgHaze: HazeState? = null,
    searchQuery: String,
    searchHits: Map<String, NoteSearchHitV2>,
    selectedTags: Set<String>,
    inVaultView: Boolean,
    hasActiveFilter: Boolean,
    resolveCoverFile: (String) -> File,
    onSelectNote: (String, EditorAnchorOrigin) -> Unit,
    onLongPressNote: (NoteMetadata) -> Unit,
    onTogglePin: (String) -> Unit,
    onTagClick: (String) -> Unit,
    onClearFilters: () -> Unit,
    onCreateNote: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeTagsLower = remember(selectedTags) { selectedTags.map { it.lowercase() }.toSet() }

    Box(modifier = modifier.fillMaxSize()) {
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(2),
            state = gridState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 92.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalItemSpacing = 10.dp
        ) {
            items(
                items = notes,
                key = { it.id },
                contentType = { note ->
                    when {
                        note.isMasked -> "masked"
                        CoverMetaCache.isCoverAtLeadingPosition(note) -> "cover"
                        else -> "text"
                    }
                }
            ) { note ->
                val (snippetOverride, ocrMatched) = HomeFilterEngine.resolveCardSearchPresentation(
                    note,
                    searchHits[note.id]
                )
                WaterfallNoteCard(
                    note = note,
                    bgHaze = bgHaze,
                    searchQuery = searchQuery,
                    snippetOverride = snippetOverride,
                    ocrMatched = ocrMatched,
                    activeTagsLower = activeTagsLower,
                    resolveCoverFile = resolveCoverFile,
                    onClick = { anchor -> onSelectNote(note.id, anchor) },
                    onLongPress = { onLongPressNote(note) },
                    onTogglePin = { onTogglePin(note.id) },
                    onTagClick = onTagClick,
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(240, easing = SujiTokens.EaseOut),
                        placementSpec = spring(dampingRatio = 0.80f, stiffness = 400f),
                        fadeOutSpec = tween(170, easing = SujiTokens.EaseOut)
                    )
                )
            }
        }

        AnimatedVisibility(
            visible = notes.isEmpty(),
            enter = fadeIn(tween(240, easing = SujiTokens.EaseOut)) +
                scaleIn(spring(dampingRatio = 0.84f, stiffness = 380f), initialScale = 0.94f),
            exit = fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.96f)
        ) {
            HomeEmptyState(
                inVaultView = inVaultView,
                hasActiveFilter = hasActiveFilter,
                onClearFilters = onClearFilters,
                onCreateNote = onCreateNote
            )
        }
    }
}

@Composable
private fun WaterfallNoteCard(
    note: NoteMetadata,
    bgHaze: HazeState?,
    searchQuery: String,
    snippetOverride: String?,
    ocrMatched: Boolean,
    activeTagsLower: Set<String>,
    resolveCoverFile: (String) -> File,
    onClick: (EditorAnchorOrigin) -> Unit,
    onLongPress: () -> Unit,
    onTogglePin: () -> Unit,
    onTagClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // 按正文真实顺序判定：仅当首图出现在正文前部时才展示顶部封面预览
    val coverRef = remember(note.id, note.updatedAt, note.coverImage, note.coverIsLeading, note.privacy) {
        if (CoverMetaCache.isCoverAtLeadingPosition(note)) note.coverImage else null
    }
    var imgFailed by remember(coverRef) { mutableStateOf(false) }
    var coverAspect by remember(coverRef) {
        mutableFloatStateOf(
            if (coverRef != null) CoverMetaCache.getAspect(coverRef) ?: CoverMetaCache.DEFAULT_ASPECT
            else CoverMetaCache.DEFAULT_ASPECT
        )
    }
    var isTallCover by remember(coverRef) {
        mutableStateOf(coverRef != null && CoverMetaCache.isTallPortrait(coverRef))
    }
    var coverRawRgb by remember(coverRef) {
        mutableStateOf(if (coverRef != null) CoverMetaCache.getRawRgb(coverRef) else null)
    }

    val coverModel = remember(coverRef) {
        if (coverRef == null) null
        else if (coverRef.startsWith("http://", true) || coverRef.startsWith("https://", true)) coverRef
        else resolveCoverFile(coverRef)
    }
    val showCover = coverModel != null && !imgFailed

    val prismColor = remember(note.id, note.isMasked, note.tags, coverRawRgb, colors.accentHex, colors.isDark) {
        CoverMetaCache.resolveCardPrismTint(note, coverRawRgb, colors.accentHex, colors.isDark)
    }

    val interaction = remember { MutableInteractionSource() }
    val cardCoordsRef = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val cardModifier = modifier
        .fillMaxWidth()
        .onGloballyPositioned { cardCoordsRef[0] = it }
        .sujiPressScale(interaction, pressedScale = 0.955f)

    val cardInner: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = {
                        val anchor = cardCoordsRef[0]?.takeIf { it.isAttached }?.let { coords ->
                            val pos = coords.positionInRoot()
                            val rootSize = coords.findRootCoordinates().size
                            EditorAnchorOrigin.fromCardCenter(
                                centerX = pos.x + coords.size.width * 0.5f,
                                centerY = pos.y + coords.size.height * 0.5f,
                                viewportWidth = rootSize.width.toFloat(),
                                viewportHeight = rootSize.height.toFloat()
                            )
                        } ?: EditorAnchorOrigin.Center
                        onClick(anchor)
                    },
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPress()
                    }
                )
        ) {
            if (showCover && coverRef != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 76.dp, max = 132.dp)
                        .aspectRatio(coverAspect.coerceIn(1.25f, 1.90f))
                        .background(colors.paperDeep.copy(alpha = 0.22f))
                ) {
                    val req = remember(context, coverRef, coverModel) {
                        ImageRequest.Builder(context).data(coverModel).memoryCacheKey("wf_$coverRef").build()
                    }
                    AsyncImage(
                        model = req,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        alignment = CoverMetaCache.coverCropAlignment(isTallCover),
                        modifier = Modifier.fillMaxSize(),
                        onError = { imgFailed = true },
                        onSuccess = { result ->
                            val image = result.result.image
                            val lockedRatio = CoverMetaCache.putAspect(coverRef, image.width, image.height)
                            if (lockedRatio != coverAspect) coverAspect = lockedRatio
                            val tall = CoverMetaCache.isTallPortraitRatio(image.width, image.height)
                            if (tall != isTallCover) isTallCover = tall
                            if (coverRawRgb == null) {
                                scope.launch {
                                    val sampled = withContext(Dispatchers.IO) {
                                        if (coverModel is File) {
                                            CoverMetaCache.sampleFileDominantRgb(coverModel, coverRef)
                                        } else {
                                            runCatching { CoverMetaCache.sampleBitmapDominantRgb(image.toBitmap(), coverRef) }.getOrNull()
                                        }
                                    }
                                    if (sampled != null) coverRawRgb = sampled
                                }
                            }
                        }
                    )
                }
                HorizontalDivider(
                    color = if (colors.liquidGlass) Color.White.copy(alpha = if (colors.isDark) 0.12f else 0.55f)
                    else colors.paperDeep.copy(alpha = 0.30f),
                    thickness = 0.5.dp
                )
            }

            WaterfallCardBody(
                note = note,
                showCover = showCover,
                searchQuery = searchQuery,
                snippetOverride = snippetOverride,
                ocrMatched = ocrMatched,
                activeTagsLower = activeTagsLower,
                onTogglePin = onTogglePin,
                onTagClick = onTagClick
            )
        }
    }

    if (colors.liquidGlass) {
        SujiGlassSurface(
            hazeState = bgHaze,
            shape = RoundedCornerShape(SujiTokens.CardRadiusGlass),
            prismTint = prismColor,
            enablePrism = true,
            elevation = 6.dp,
            blurRadius = 0.dp,
            modifier = cardModifier
        ) { cardInner() }
    } else {
        val shape = RoundedCornerShape(SujiTokens.CardRadiusNormal)
        Box(
            modifier = cardModifier
                .shadow(
                    elevation = if (colors.isDark) 3.dp else 2.dp,
                    shape = shape,
                    spotColor = colors.ink.copy(alpha = if (colors.isDark) 0.34f else 0.07f)
                )
                .clip(shape)
                .background(colors.cardSurface)
                .border(0.65.dp, colors.paperDeep.copy(alpha = 0.62f), shape)
        ) { cardInner() }
    }
}

@Composable
private fun WaterfallCardBody(
    note: NoteMetadata,
    showCover: Boolean,
    searchQuery: String,
    snippetOverride: String?,
    ocrMatched: Boolean,
    activeTagsLower: Set<String>,
    onTogglePin: () -> Unit,
    onTagClick: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val haptics = rememberSujiHaptics()
    val untitled = sujiString(R.string.tr_common_untitled_note)
    val blankLabel = sujiString(R.string.tr_common_blank_note)
    val titleText = remember(note.title, note.preview, note.privacy, untitled) {
        NoteDisplayUtils.getDisplayTitle(note, untitledLabel = untitled)
    }
    val rawCleanPreview = remember(note.preview, snippetOverride) {
        NoteDisplayUtils.displayPreview(snippetOverride ?: note.preview)
    }
    val isVoiceOnly = !note.isMasked && note.hasAudio && !showCover && rawCleanPreview.isEmpty()
    val previewText = rawCleanPreview.ifEmpty { if (note.hasAudio) "语音记录" else blankLabel }
    val visibleTags = remember(note.tags) { note.tags.take(2) }
    val extraTagCount = (note.tags.size - visibleTags.size).coerceAtLeast(0)
    val highlightBg = colors.accent.copy(alpha = 0.18f)

    val titleStyle = sujiTightTextStyle(fontFamily, 13.5.sp, 18.sp, colors.ink, FontWeight.Bold, (-0.15).sp)
    val bodyStyle = sujiTightTextStyle(fontFamily, 11.sp, 16.5.sp, colors.inkFaint)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.5.dp, end = 12.5.dp, top = if (showCover) 9.5.dp else 10.5.dp, bottom = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = NoteDisplayUtils.buildHighlightedText(titleText, searchQuery, highlightBg, colors.accent),
                style = titleStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (note.pinned) {
                Box(
                    modifier = Modifier.size(18.dp).clip(RoundedCornerShape(5.dp)).clickable {
                        haptics.confirm()
                        onTogglePin()
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.PushPin, "取消置顶", tint = colors.accent, modifier = Modifier.size(11.dp).rotate(25f))
                }
            }
        }

        Spacer(Modifier.height(5.dp))

        when {
            note.isMasked -> MaskedCardSeal()
            isVoiceOnly -> VoiceOnlyWavePreview()
            else -> Text(
                text = NoteDisplayUtils.buildHighlightedText(previewText, searchQuery, highlightBg, colors.accent),
                style = bodyStyle,
                maxLines = if (showCover) 2 else 4,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (visibleTags.isNotEmpty()) {
            Spacer(Modifier.height(7.dp))
            Row(
                modifier = Modifier.fillMaxWidth().height(17.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                visibleTags.forEach { tag ->
                    val lower = tag.lowercase()
                    val matched = activeTagsLower.contains(lower) || activeTagsLower.any { lower.startsWith("$it/") }
                    OrientalTagPill(
                        tag = tag,
                        active = matched,
                        compact = true,
                        onClick = { haptics.tick(); onTagClick(tag) },
                        modifier = Modifier.widthIn(max = 72.dp)
                    )
                }
                if (extraTagCount > 0) {
                    Text(
                        text = "+$extraTagCount",
                        style = sujiTightTextStyle(FontFamily.Monospace, 8.5.sp, 10.sp, colors.inkGhost),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        WaterfallCardFooter(note = note, ocrMatched = ocrMatched)
    }
}
