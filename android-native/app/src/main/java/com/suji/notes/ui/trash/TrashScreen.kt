package com.suji.notes.ui.trash

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.CoreEvent
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.SujiBridge
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.PaperBackgroundLayer
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiTopBar
import com.suji.notes.ui.design.rememberSujiHaptics
import com.suji.notes.ui.home.NoteDisplayUtils
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 回收站隐私边界与格式化纯逻辑（供 JVM 单测锁死未解锁暗匣防泄露及安全清空契约）。
 */
object TrashPrivacyFilter {

    /** 未解锁暗匣时彻底隐藏已删除的暗匣笔记，杜绝标题、计数与标签泄露。 */
    fun filterVisibleTrash(raw: List<NoteMetadata>, vaultOpen: Boolean): List<NoteMetadata> =
        if (vaultOpen) raw else raw.filterNot { it.isVault }

    fun safeDisplayTitle(note: NoteMetadata): String = NoteDisplayUtils.getDisplayTitle(note)

    fun safeDisplayPreview(note: NoteMetadata, maskedLabel: String, blankLabel: String): String {
        if (note.isMasked) return maskedLabel
        return NoteDisplayUtils.displayPreview(note.preview).ifBlank { blankLabel }
    }

    /** 未解锁暗匣且底层存在隐藏暗匣回收笔记时，清空操作只能清除可见项，绝不静默误删未解锁的暗匣笔记。 */
    fun shouldPurgeOnlyVisible(rawCount: Int, visibleCount: Int, vaultOpen: Boolean): Boolean =
        !vaultOpen && rawCount > visibleCount

    fun formatDeletedAt(epochMs: Long?): String {
        if (epochMs == null || epochMs <= 0L) return "--"
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
        }.getOrDefault("--")
    }
}

/**
 * 素记 v4 正式回收站页（单条恢复/彻删 + 批量多选恢复/彻删 + 一键清空 + 严格防暗匣泄露）。
 */
@Composable
fun TrashScreen(
    vaultOpen: Boolean,
    repo: SujiRepository,
    onNotesChanged: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = LocalSujiColors.current
    val haptics = rememberSujiHaptics()
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<NoteMetadata>>(emptyList()) }
    var rawCount by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var batchBusy by remember { mutableStateOf(false) }
    var confirmPurgeId by remember { mutableStateOf<String?>(null) }
    var confirmMode by remember { mutableStateOf(TrashConfirmMode.NONE) }
    var selectMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun reload() {
        repo.listTrashNotes()
            .onSuccess { raw ->
                rawCount = raw.size
                val visible = TrashPrivacyFilter.filterVisibleTrash(raw, vaultOpen)
                items = visible
                val validIds = visible.mapTo(HashSet()) { it.id }
                selectedIds = selectedIds.filterTo(HashSet()) { it in validIds }
                if (visible.isEmpty()) {
                    selectMode = false
                    confirmMode = TrashConfirmMode.NONE
                }
            }
            .onFailure { err -> onToast("读取回收站失败：${err.message}") }
        loading = false
    }

    LaunchedEffect(vaultOpen) { reload() }
    LaunchedEffect(vaultOpen) {
        SujiBridge.events.collect { ev -> if (ev is CoreEvent.NotesChanged) reload() }
    }

    fun runSingle(id: String, msg: String, block: suspend () -> Result<*>) {
        if (busyId != null || batchBusy) return
        busyId = id
        scope.launch {
            block()
                .onSuccess { confirmPurgeId = null; reload(); onNotesChanged(); onToast(msg) }
                .onFailure { onToast("操作失败：${it.message}") }
            busyId = null
        }
    }

    fun runBatch(msg: (Int) -> String, block: suspend () -> Result<Int>) {
        if (batchBusy) return
        batchBusy = true
        scope.launch {
            block()
                .onSuccess { n -> selectedIds = emptySet(); confirmMode = TrashConfirmMode.NONE; reload(); onNotesChanged(); onToast(msg(n)) }
                .onFailure { onToast("操作失败：${it.message}") }
            batchBusy = false
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        PaperBackgroundLayer()
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            TrashTopBar(
                count = items.size,
                selectMode = selectMode,
                batchBusy = batchBusy,
                onBack = onBack,
                onToggleSelectMode = {
                    if (selectMode) {
                        selectMode = false; selectedIds = emptySet(); confirmMode = TrashConfirmMode.NONE
                    } else {
                        confirmPurgeId = null; confirmMode = TrashConfirmMode.NONE; selectMode = true
                    }
                },
                onToggleEmptyConfirm = {
                    confirmPurgeId = null
                    confirmMode = if (confirmMode == TrashConfirmMode.EMPTY_ALL) TrashConfirmMode.NONE else TrashConfirmMode.EMPTY_ALL
                }
            )
            TrashActionBanners(
                itemCount = items.size,
                selectMode = selectMode,
                selectedCount = selectedIds.size,
                allSelected = items.isNotEmpty() && selectedIds.size == items.size,
                confirmMode = confirmMode,
                batchBusy = batchBusy,
                onToggleSelectAll = {
                    selectedIds = if (selectedIds.size == items.size) emptySet() else items.mapTo(HashSet()) { it.id }
                },
                onDismissConfirm = { confirmMode = TrashConfirmMode.NONE },
                onConfirmEmptyAll = {
                    haptics.destructive()
                    val onlyVisible = TrashPrivacyFilter.shouldPurgeOnlyVisible(rawCount, items.size, vaultOpen)
                    val targetIds = items.map { it.id }
                    runBatch({ "已彻底清空 $it 篇笔记" }) { if (onlyVisible) repo.purgeNotesBatch(targetIds) else repo.emptyTrash() }
                },
                onBatchRestore = {
                    haptics.confirm()
                    val ids = selectedIds.toList()
                    runBatch({ "已恢复 $it 篇笔记" }) { repo.restoreNotesBatch(ids) }
                },
                onRequestBatchPurge = {
                    confirmMode = if (confirmMode == TrashConfirmMode.BATCH_PURGE) TrashConfirmMode.NONE else TrashConfirmMode.BATCH_PURGE
                },
                onConfirmBatchPurge = {
                    haptics.destructive()
                    val ids = selectedIds.toList()
                    runBatch({ "已彻底删除 $it 篇笔记" }) { repo.purgeNotesBatch(ids) }
                }
            )
            Text(
                text = sujiString(R.string.tr_main_trash_hint),
                fontSize = 11.sp,
                color = colors.inkGhost,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SujiTokens.PageHorizontalPadding, vertical = 7.dp)
            )
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            TrashListViewport(
                items = items,
                loading = loading,
                selectMode = selectMode,
                selectedIds = selectedIds,
                confirmPurgeId = confirmPurgeId,
                busyId = busyId,
                batchBusy = batchBusy,
                onToggleSelect = { id -> selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id },
                onRestore = { id -> haptics.confirm(); runSingle(id, "已恢复笔记") { repo.restoreNote(id) } },
                onRequestPurge = { id -> confirmPurgeId = id },
                onCancelPurge = { confirmPurgeId = null },
                onConfirmPurge = { id -> haptics.destructive(); runSingle(id, "已彻底删除") { repo.purgeNote(id) } },
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        }
    }
}

@Composable
private fun TrashTopBar(
    count: Int,
    selectMode: Boolean,
    batchBusy: Boolean,
    onBack: () -> Unit,
    onToggleSelectMode: () -> Unit,
    onToggleEmptyConfirm: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    SujiTopBar(
        left = {
            SujiIconSlot(Icons.AutoMirrored.Rounded.ArrowBack, sujiString(R.string.tr_common_back), onClick = onBack)
            Text(
                text = sujiString(R.string.tr_main_trash_title),
                style = sujiTightTextStyle(fontFamily, 15.sp, 20.sp, colors.ink, FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "$count",
                style = sujiTightTextStyle(FontFamily.Monospace, 11.5.sp, 14.sp, colors.inkGhost),
                maxLines = 1,
                softWrap = false
            )
        },
        right = {
            if (count > 0) {
                SujiPill(
                    text = if (selectMode) sujiString(R.string.tr_common_done) else sujiString(R.string.tr_main_trash_batch_manage),
                    height = 27.dp,
                    tinted = selectMode,
                    onClick = if (!batchBusy) onToggleSelectMode else null
                )
                if (!selectMode) {
                    SujiPill(
                        text = sujiString(R.string.tr_main_trash_empty_all),
                        height = 27.dp,
                        borderColor = colors.danger.copy(alpha = 0.45f),
                        onClick = if (!batchBusy) onToggleEmptyConfirm else null
                    )
                }
            }
        }
    )
}

@Composable
private fun TrashListViewport(
    items: List<NoteMetadata>,
    loading: Boolean,
    selectMode: Boolean,
    selectedIds: Set<String>,
    confirmPurgeId: String?,
    busyId: String?,
    batchBusy: Boolean,
    onToggleSelect: (String) -> Unit,
    onRestore: (String) -> Unit,
    onRequestPurge: (String) -> Unit,
    onCancelPurge: () -> Unit,
    onConfirmPurge: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    Box(modifier = modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = SujiTokens.PageHorizontalPadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(items, key = { it.id }) { note ->
                TrashNoteCard(
                    note = note,
                    selectMode = selectMode,
                    checked = note.id in selectedIds,
                    confirmPurge = confirmPurgeId == note.id,
                    busy = busyId == note.id || batchBusy,
                    onToggleSelect = { onToggleSelect(note.id) },
                    onRestore = { onRestore(note.id) },
                    onRequestPurge = { onRequestPurge(note.id) },
                    onCancelPurge = onCancelPurge,
                    onConfirmPurge = { onConfirmPurge(note.id) },
                    modifier = Modifier.animateItem()
                )
            }
        }
        AnimatedVisibility(
            visible = !loading && items.isEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(140)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.DeleteOutline, null, tint = colors.inkGhost.copy(alpha = 0.5f), modifier = Modifier.size(34.dp))
                Text(sujiString(R.string.tr_main_trash_empty), fontSize = 13.sp, color = colors.inkGhost)
            }
        }
    }
}
