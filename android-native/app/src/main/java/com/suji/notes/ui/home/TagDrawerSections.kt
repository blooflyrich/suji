package com.suji.notes.ui.home

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSegmentedBar
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.OrientalTagPill

@Composable
internal fun TagDrawerHeader(
    totalTagCount: Int,
    multiSelect: Boolean,
    manageMode: Boolean,
    onToggleMultiSelect: () -> Unit,
    onToggleManageMode: () -> Unit,
    onClose: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(sujiString(R.string.tr_tags_panel_title), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$totalTagCount", style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 13.sp, colors.inkGhost), maxLines = 1, softWrap = false)
        }
        if (totalTagCount >= 2) {
            SujiPill(text = sujiString(R.string.tr_tags_multi_select), icon = Icons.Rounded.DoneAll, height = 26.dp, tinted = multiSelect, onClick = onToggleMultiSelect)
        }
        SujiPill(text = sujiString(if (manageMode) R.string.tr_tags_done else R.string.tr_tags_manage), height = 26.dp, filled = manageMode, onClick = onToggleManageMode)
        SujiIconSlot(Icons.Rounded.Close, "关闭", onClose, slotWidth = 28.dp, slotHeight = 28.dp, iconSize = 16.dp)
    }
}

@Composable
internal fun TagDrawerSelectedBar(selectedCount: Int, matchedNoteCount: Int, onClear: () -> Unit, onDone: () -> Unit) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(colors.accentMist.copy(alpha = 0.58f)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(sujiString(R.string.tr_tags_selected_summary, selectedCount, matchedNoteCount), style = sujiTightTextStyle(FontFamily.Monospace, 11.sp, 13.sp, colors.accent), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (selectedCount > 0) SujiPill(text = sujiString(R.string.tr_tags_clear_filter), height = 24.dp, onClick = onClear)
        SujiPill(text = sujiString(R.string.tr_tags_done), height = 24.dp, filled = true, onClick = onDone)
    }
}

@Composable
internal fun TagDrawerSearchAndSort(
    query: String,
    sortMode: TagSortMode,
    onQueryChange: (String) -> Unit,
    onSortModeChange: (TagSortMode) -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(colors.paperWarm.copy(alpha = 0.88f))
                .border(0.7.dp, colors.paperDeep.copy(alpha = 0.65f), RoundedCornerShape(11.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text("#", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.accent)
            SujiSingleLineInput(
                value = query,
                onValueChange = onQueryChange,
                placeholder = sujiString(R.string.tr_tags_search_placeholder),
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            if (query.isNotEmpty()) {
                SujiIconSlot(Icons.Rounded.Close, sujiString(R.string.tr_tags_clear_filter), { onQueryChange("") }, slotWidth = 24.dp, slotHeight = 24.dp, iconSize = 13.dp)
            }
        }
        SujiSegmentedBar(
            options = listOf(
                TagSortMode.FREQUENCY.id to sujiString(R.string.tr_tags_sort_frequency),
                TagSortMode.HIERARCHY.id to sujiString(R.string.tr_tags_sort_hierarchy),
                TagSortMode.NAME.id to sujiString(R.string.tr_tags_sort_name)
            ),
            selected = sortMode.id,
            onSelect = { onSortModeChange(TagSortMode.fromId(it)) },
            height = 30.dp
        )
    }
}

@Composable
internal fun TagDrawerBodyContent(
    stats: List<Pair<String, Int>>,
    pinnedTags: List<String>,
    selectedTags: Set<String>,
    searchQuery: String,
    sortMode: TagSortMode,
    manageMode: Boolean,
    multiSelect: Boolean,
    scrollState: ScrollState,
    bottomExtraSpace: Dp = 24.dp,
    onToggleTag: (String) -> Unit,
    onDismissAfterSelect: () -> Unit,
    onMovePinned: (String, Int) -> Unit,
    onUnpin: (String) -> Unit,
    onOpenTagActions: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val selectedLower = remember(selectedTags) { selectedTags.map { it.lowercase() }.toSet() }
    val pinnedLower = remember(pinnedTags) { pinnedTags.map { it.lowercase() }.toSet() }
    val scopedPinned = remember(stats, pinnedTags) { TagOrganizerEngine.resolveScopedPinnedStats(stats, pinnedTags) }
    val filteredStats = remember(stats, searchQuery) { TagOrganizerEngine.filterTagStats(stats, searchQuery) }
    val flatSorted = remember(filteredStats, sortMode, pinnedTags) {
        if (sortMode == TagSortMode.HIERARCHY) filteredStats
        else TagOrganizerEngine.sortTagStats(filteredStats, sortMode, pinnedTags)
    }
    val hierarchyGroups = remember(filteredStats, sortMode, pinnedTags) {
        if (sortMode == TagSortMode.HIERARCHY) TagOrganizerEngine.groupTagsByHierarchy(filteredStats, pinnedTags)
        else emptyList()
    }
    val handleTap: (String) -> Unit = { tag ->
        haptics.tick()
        if (manageMode) onOpenTagActions(tag)
        else {
            onToggleTag(tag)
            if (!multiSelect) onDismissAfterSelect()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        if (manageMode) {
            Text(
                text = sujiString(R.string.tr_tags_manage_hint),
                style = sujiTightTextStyle(LocalSujiFontFamily.current, 11.sp, 15.sp, colors.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.accentMist.copy(alpha = 0.65f))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        if (searchQuery.isBlank() && scopedPinned.isNotEmpty()) {
            TagDrawerPinnedSection(
                scopedPinned = scopedPinned,
                selectedLower = selectedLower,
                manageMode = manageMode,
                onTapTag = handleTap,
                onLongPressTag = onOpenTagActions,
                onMovePinned = onMovePinned,
                onUnpin = onUnpin
            )
        }

        if (filteredStats.isEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                Text(sujiString(R.string.tr_tags_no_matches), fontSize = 12.sp, color = colors.inkGhost)
            }
        } else if (sortMode == TagSortMode.HIERARCHY) {
            TagDrawerHierarchyContent(
                groups = hierarchyGroups,
                selectedLower = selectedLower,
                pinnedLower = pinnedLower,
                onTapTag = handleTap,
                onLongPressTag = onOpenTagActions
            )
        } else {
            if (searchQuery.isBlank() && scopedPinned.isNotEmpty()) {
                Text(sujiString(R.string.tr_tags_all_section), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = colors.inkGhost)
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                flatSorted.forEach { (tag, count) ->
                    OrientalTagPill(
                        tag = tag,
                        count = count,
                        active = selectedLower.contains(tag.lowercase()),
                        pinned = pinnedLower.contains(tag.lowercase()),
                        onClick = { handleTap(tag) },
                        onLongClick = { onOpenTagActions(tag) }
                    )
                }
            }
        }
        Spacer(Modifier.height(bottomExtraSpace))
    }
}

@Composable
private fun TagDrawerPinnedSection(
    scopedPinned: List<Pair<String, Int>>,
    selectedLower: Set<String>,
    manageMode: Boolean,
    onTapTag: (String) -> Unit,
    onLongPressTag: (String) -> Unit,
    onMovePinned: (String, Int) -> Unit,
    onUnpin: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${sujiString(R.string.tr_tags_pinned_section)} · ${scopedPinned.size}", fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = colors.inkGhost)
        if (manageMode) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                scopedPinned.forEachIndexed { idx, (tag, count) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.paperWarm.copy(alpha = 0.78f))
                            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            OrientalTagPill(tag = tag, count = count, pinned = true, onClick = { onLongPressTag(tag) })
                        }
                        SujiIconSlot(Icons.Rounded.ArrowUpward, sujiString(R.string.tr_tags_move_earlier), { onMovePinned(tag, -1) }, slotWidth = 26.dp, slotHeight = 26.dp, iconSize = 14.dp, enabled = idx > 0)
                        SujiIconSlot(Icons.Rounded.ArrowDownward, sujiString(R.string.tr_tags_move_later), { onMovePinned(tag, 1) }, slotWidth = 26.dp, slotHeight = 26.dp, iconSize = 14.dp, enabled = idx < scopedPinned.lastIndex)
                        SujiIconSlot(Icons.Rounded.StarOutline, sujiString(R.string.tr_tags_unpin), { onUnpin(tag) }, slotWidth = 26.dp, slotHeight = 26.dp, iconSize = 14.dp, tint = colors.accent)
                        SujiIconSlot(Icons.Rounded.Edit, sujiString(R.string.tr_tags_manage), { onLongPressTag(tag) }, slotWidth = 26.dp, slotHeight = 26.dp, iconSize = 14.dp)
                    }
                }
            }
        } else {
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                scopedPinned.forEach { (tag, count) ->
                    OrientalTagPill(
                        tag = tag,
                        count = count,
                        active = selectedLower.contains(tag.lowercase()),
                        pinned = true,
                        onClick = { onTapTag(tag) },
                        onLongClick = { onLongPressTag(tag) }
                    )
                }
            }
        }
    }
}

@Composable
private fun TagDrawerHierarchyContent(
    groups: List<TagHierarchyGroup>,
    selectedLower: Set<String>,
    pinnedLower: Set<String>,
    onTapTag: (String) -> Unit,
    onLongPressTag: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val familyGroups = remember(groups) { groups.filter { it.children.isNotEmpty() } }
    val standaloneTags = remember(groups) { groups.mapNotNull { g -> if (g.children.isEmpty()) g.rootStat else null } }

    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (familyGroups.isEmpty()) {
            Text(
                text = sujiString(R.string.tr_tags_hierarchy_empty_hint),
                style = sujiTightTextStyle(LocalSujiFontFamily.current, 11.sp, 15.sp, colors.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.accentMist.copy(alpha = 0.60f))
                    .padding(horizontal = 10.dp, vertical = 7.dp)
            )
        }
        familyGroups.forEach { group ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(colors.paperWarm.copy(alpha = 0.60f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.42f), RoundedCornerShape(13.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    OrientalTagPill(
                        tag = group.root,
                        count = group.rootStat?.second ?: group.totalMentions,
                        active = selectedLower.contains(group.root.lowercase()),
                        pinned = pinnedLower.contains(group.root.lowercase()),
                        onClick = { onTapTag(group.root) },
                        onLongClick = { onLongPressTag(group.root) }
                    )
                    Text("+${group.children.size}", style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 12.sp, colors.inkGhost), maxLines = 1, softWrap = false)
                }
                FlowRow(modifier = Modifier.fillMaxWidth().padding(start = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    group.children.forEach { (childTag, count) ->
                        OrientalTagPill(
                            tag = childTag,
                            count = count,
                            active = selectedLower.contains(childTag.lowercase()),
                            pinned = pinnedLower.contains(childTag.lowercase()),
                            displayLabel = childTag.removePrefix("${group.root}/"),
                            onClick = { onTapTag(childTag) },
                            onLongClick = { onLongPressTag(childTag) }
                        )
                    }
                }
            }
        }
        if (standaloneTags.isNotEmpty()) {
            if (familyGroups.isNotEmpty()) {
                Text(sujiString(R.string.tr_tags_other_section), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = colors.inkGhost)
            }
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                standaloneTags.forEach { (tag, count) ->
                    OrientalTagPill(
                        tag = tag,
                        count = count,
                        active = selectedLower.contains(tag.lowercase()),
                        pinned = pinnedLower.contains(tag.lowercase()),
                        onClick = { onTapTag(tag) },
                        onLongClick = { onLongPressTag(tag) }
                    )
                }
            }
        }
    }
}
