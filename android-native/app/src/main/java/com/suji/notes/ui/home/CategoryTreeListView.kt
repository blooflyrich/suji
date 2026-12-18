package com.suji.notes.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.suji.notes.R
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.NoteSearchHitV2
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.sujiPressScale
import com.suji.notes.ui.state.EditorAnchorOrigin
import com.suji.notes.ui.state.HomeFilterEngine
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import java.io.File

private sealed interface TreeListRow {
    data class SectionTitle(val key: String, val label: String, val count: Int, val pinned: Boolean = false) : TreeListRow
    data class FolderRow(val node: CategoryNode, val expanded: Boolean, val activeFilter: Boolean) : TreeListRow
    data class SubcategoryInput(val parentPath: String, val parentName: String, val depth: Int) : TreeListRow
    data class EmptyFolderHint(val path: String, val depth: Int) : TreeListRow
    data class NoteRow(val note: NoteMetadata, val depth: Int, val showCategoryChip: Boolean) : TreeListRow
}

/**
 * 1:1 复刻 v3.1.2 / v3.2.1 方案 1B 首页多级目录树清单：
 * - 第 0 帧即同步按折叠态初始化，彻底消除冷启全展开再合拢的闪烁残影；
 * - 共用 `CategoryFolderRow1B`（数量角标跟随 + 右侧 3 枚 26×26dp 槽位）。
 */
@Composable
fun CategoryTreeListView(
    notes: List<NoteMetadata>,
    tree: List<CategoryNode>,
    expandedPaths: Set<String>,
    listState: LazyListState,
    bgHaze: HazeState? = null,
    selectedCategory: String,
    searchQuery: String,
    searchHits: Map<String, NoteSearchHitV2>,
    selectedTags: Set<String>,
    inVaultView: Boolean,
    hasActiveFilter: Boolean,
    creatingSubcategoryParent: String?,
    subcategoryDraft: String,
    resolveCoverFile: (String) -> File,
    onToggleFolder: (String) -> Unit,
    onFilterCategory: (String) -> Unit,
    onCreateNoteInCategory: (String) -> Unit,
    onStartCreateSubcategory: (String) -> Unit,
    onSubcategoryDraftChange: (String) -> Unit,
    onCommitSubcategory: (String) -> Unit,
    onCancelSubcategory: () -> Unit,
    onLongPressCategory: (String) -> Unit,
    onSelectNote: (String, EditorAnchorOrigin) -> Unit,
    onLongPressNote: (NoteMetadata) -> Unit,
    onClearFilters: () -> Unit,
    onCreateNote: () -> Unit,
    modifier: Modifier = Modifier
) {
    val flatMode = inVaultView || searchQuery.isNotBlank() || selectedTags.isNotEmpty() || selectedCategory == HomeFilterEngine.UNCATEGORIZED_KEY
    val hasNothing = notes.isEmpty() && (flatMode || tree.isEmpty())
    val uncategorizedLabel = sujiString(R.string.tr_main_category_uncategorized)

    val rows = remember(notes, tree, expandedPaths, selectedCategory, flatMode, creatingSubcategoryParent, uncategorizedLabel) {
        if (hasNothing) emptyList()
        else buildTreeRows(
            notes = notes,
            tree = tree,
            expandedPaths = expandedPaths,
            selectedCategory = selectedCategory,
            flatMode = flatMode,
            creatingSubcategoryParent = creatingSubcategoryParent,
            uncategorizedLabel = uncategorizedLabel
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 92.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(
                items = rows,
                key = { row ->
                    when (row) {
                        is TreeListRow.SectionTitle -> "sec_${row.key}"
                        is TreeListRow.FolderRow -> "dir_${row.node.path}"
                        is TreeListRow.SubcategoryInput -> "subin_${row.parentPath}"
                        is TreeListRow.EmptyFolderHint -> "empty_${row.path}"
                        is TreeListRow.NoteRow -> "note_${row.depth}_${row.note.id}"
                    }
                },
                contentType = { row ->
                    when (row) {
                        is TreeListRow.SectionTitle -> "section"
                        is TreeListRow.FolderRow -> "folder"
                        is TreeListRow.SubcategoryInput -> "subin"
                        is TreeListRow.EmptyFolderHint -> "empty"
                        is TreeListRow.NoteRow -> "note"
                    }
                }
            ) { row ->
                Box(
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(220, easing = SujiTokens.EaseOut),
                        placementSpec = spring(dampingRatio = 0.82f, stiffness = 420f),
                        fadeOutSpec = tween(160, easing = SujiTokens.EaseOut)
                    )
                ) {
                    when (row) {
                        is TreeListRow.SectionTitle -> TreeSectionHeaderRow(row.label, row.count, row.pinned)
                        is TreeListRow.FolderRow -> CategoryFolderRow1B(
                            node = row.node,
                            expanded = row.expanded,
                            activeFilter = row.activeFilter,
                            onClickRow = { onToggleFolder(row.node.path) },
                            onLongPress = { onLongPressCategory(row.node.path) },
                            onCreateNoteHere = { onCreateNoteInCategory(row.node.path) },
                            onCreateSubcategory = { onStartCreateSubcategory(row.node.path) },
                            onToggleFilter = { onFilterCategory(if (row.activeFilter) "" else row.node.path) }
                        )
                        is TreeListRow.SubcategoryInput -> InlineSubcategoryInputRow(
                            parentName = row.parentName,
                            depth = row.depth,
                            value = subcategoryDraft,
                            onValueChange = onSubcategoryDraftChange,
                            onCommit = { onCommitSubcategory(row.parentPath) },
                            onCancel = onCancelSubcategory
                        )
                        is TreeListRow.EmptyFolderHint -> Text(
                            text = sujiString(R.string.tr_main_category_empty_folder),
                            fontSize = 11.sp,
                            color = LocalSujiColors.current.inkGhost,
                            modifier = Modifier.padding(start = (row.depth * 14 + 28).dp, top = 4.dp, bottom = 6.dp)
                        )
                        is TreeListRow.NoteRow -> {
                            val (snippetOverride, ocrMatched) = HomeFilterEngine.resolveCardSearchPresentation(
                                row.note,
                                searchHits[row.note.id]
                            )
                            NoteListRowCard(
                                note = row.note,
                                depth = row.depth,
                                showCategoryChip = row.showCategoryChip,
                                bgHaze = bgHaze,
                                searchQuery = searchQuery,
                                snippetOverride = snippetOverride,
                                ocrMatched = ocrMatched,
                                resolveCoverFile = resolveCoverFile,
                                onClick = { anchor -> onSelectNote(row.note.id, anchor) },
                                onLongPress = { onLongPressNote(row.note) }
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = hasNothing,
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

private fun buildTreeRows(
    notes: List<NoteMetadata>,
    tree: List<CategoryNode>,
    expandedPaths: Set<String>,
    selectedCategory: String,
    flatMode: Boolean,
    creatingSubcategoryParent: String?,
    uncategorizedLabel: String
): List<TreeListRow> {
    val out = mutableListOf<TreeListRow>()
    val pinned = notes.filter { it.pinned }
    val unpinned = notes.filter { !it.pinned }

    if (pinned.isNotEmpty()) {
        out.add(TreeListRow.SectionTitle("pinned", "置顶", pinned.size, pinned = true))
        pinned.forEach { out.add(TreeListRow.NoteRow(it, depth = 0, showCategoryChip = true)) }
    }

    if (flatMode) {
        unpinned.forEach { out.add(TreeListRow.NoteRow(it, depth = 0, showCategoryChip = true)) }
        return out
    }

    val byCat = unpinned.groupBy { it.category.trim().trim('/') }
    val forceExpand = if (selectedCategory.isNotBlank()) {
        NoteDisplayUtils.categoryAncestors(selectedCategory).toSet()
    } else emptySet()

    fun appendNode(node: CategoryNode) {
        val isCreatingHere = creatingSubcategoryParent == node.path
        val isExpanded = isCreatingHere || forceExpand.contains(node.path) || expandedPaths.contains(node.path)
        val isFiltering = selectedCategory == node.path
        out.add(TreeListRow.FolderRow(node, expanded = isExpanded, activeFilter = isFiltering))
        if (isExpanded) {
            if (isCreatingHere) {
                out.add(TreeListRow.SubcategoryInput(node.path, node.name, node.depth + 1))
            }
            node.children.forEach(::appendNode)
            val direct = byCat[node.path].orEmpty()
            direct.forEach { out.add(TreeListRow.NoteRow(it, depth = node.depth + 1, showCategoryChip = false)) }
            if (node.children.isEmpty() && direct.isEmpty() && !isCreatingHere) {
                out.add(TreeListRow.EmptyFolderHint(node.path, node.depth + 1))
            }
        }
    }

    val filteredRoots = if (selectedCategory.isNotBlank()) {
        NoteDisplayUtils.flattenCategoryTree(tree).filter { it.path == selectedCategory }
    } else tree
    filteredRoots.forEach(::appendNode)

    val uncatNotes = byCat[""].orEmpty()
    if (uncatNotes.isNotEmpty() && selectedCategory.isBlank()) {
        out.add(TreeListRow.SectionTitle("uncat", uncategorizedLabel, uncatNotes.size))
        uncatNotes.forEach { out.add(TreeListRow.NoteRow(it, depth = 0, showCategoryChip = false)) }
    }
    return out
}

@Composable
private fun NoteListRowCard(
    note: NoteMetadata,
    depth: Int,
    showCategoryChip: Boolean,
    bgHaze: HazeState?,
    searchQuery: String,
    snippetOverride: String?,
    ocrMatched: Boolean,
    resolveCoverFile: (String) -> File,
    onClick: (EditorAnchorOrigin) -> Unit,
    onLongPress: () -> Unit
) {
    val colors = LocalSujiColors.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val untitled = sujiString(R.string.tr_common_untitled_note)
    val blankLabel = sujiString(R.string.tr_common_blank_note)
    val titleText = remember(note.title, note.preview, note.privacy, untitled) {
        NoteDisplayUtils.getDisplayTitle(note, untitledLabel = untitled)
    }
    val previewText = remember(note.preview, snippetOverride, note.hasAudio, blankLabel) {
        NoteDisplayUtils.displayPreview(snippetOverride ?: note.preview).ifEmpty {
            if (note.hasAudio) "语音记录" else blankLabel
        }
    }
    val coverRef = remember(note.id, note.updatedAt, note.coverImage, note.coverIsLeading, note.privacy) {
        if (CoverMetaCache.isCoverAtLeadingPosition(note)) note.coverImage else null
    }
    var thumbFailed by remember(coverRef) { mutableStateOf(false) }
    var isTallThumb by remember(coverRef) {
        mutableStateOf(coverRef != null && CoverMetaCache.isTallPortrait(coverRef))
    }
    val indent = (depth * 14).dp
    val guideColor = colors.accent.copy(alpha = 0.16f)
    val interaction = remember { MutableInteractionSource() }
    val cardCoordsRef = remember { arrayOfNulls<LayoutCoordinates>(1) }

    val inner: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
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
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            NoteListRowTextColumn(
                note = note,
                titleText = titleText,
                previewText = previewText,
                searchQuery = searchQuery,
                ocrMatched = ocrMatched,
                showCategoryChip = showCategoryChip,
                modifier = Modifier.weight(1f)
            )
            if (coverRef != null && !thumbFailed) {
                val model = remember(coverRef) {
                    if (coverRef.startsWith("http", true)) coverRef else resolveCoverFile(coverRef)
                }
                val req = remember(context, model, coverRef) {
                    ImageRequest.Builder(context).data(model).memoryCacheKey("list40_$coverRef").build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = CoverMetaCache.coverCropAlignment(isTallThumb),
                    onError = { thumbFailed = true },
                    onSuccess = { result ->
                        val image = result.result.image
                        CoverMetaCache.putAspect(coverRef, image.width, image.height)
                        val tall = CoverMetaCache.isTallPortraitRatio(image.width, image.height)
                        if (tall != isTallThumb) isTallThumb = tall
                    },
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.paperDeep.copy(alpha = 0.25f))
                )
            }
        }
    }

    val wrapModifier = Modifier
        .fillMaxWidth()
        .onGloballyPositioned { cardCoordsRef[0] = it }
        .sujiPressScale(interaction, pressedScale = 0.968f)
        .drawBehind {
            if (depth > 0) {
                val x = ((depth - 1) * 14 + 13).dp.toPx()
                drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
            }
        }
        .padding(start = indent)

    if (colors.liquidGlass) {
        SujiGlassSurface(
            hazeState = bgHaze,
            shape = RoundedCornerShape(13.dp),
            prismTint = CoverMetaCache.resolveCardPrismTint(note, null, colors.accentHex, colors.isDark),
            elevation = 4.dp,
            blurRadius = 0.dp,
            modifier = wrapModifier
        ) { inner() }
    } else {
        val shape = RoundedCornerShape(12.dp)
        Box(
            modifier = wrapModifier
                .clip(shape)
                .background(colors.cardSurface)
                .border(0.65.dp, colors.paperDeep.copy(alpha = 0.58f), shape)
        ) { inner() }
    }
}
