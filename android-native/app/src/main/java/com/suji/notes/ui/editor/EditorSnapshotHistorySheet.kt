package com.suji.notes.ui.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.LocalSujiResources
import com.suji.notes.core.NoteSnapshot
import com.suji.notes.core.NoteSnapshotMeta
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiTokens
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch

@Composable
internal fun EditorSnapshotHistorySheet(
    visible: Boolean,
    noteId: String,
    currentContent: String,
    currentKind: String,
    renderHtmlMarkdown: Boolean,
    dockHaze: HazeState,
    repo: SujiRepository,
    controller: EditorSessionController,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val res = LocalSujiResources.current ?: LocalContext.current.resources
    val scope = rememberCoroutineScope()
    var snapshots by remember(visible, noteId) { mutableStateOf<List<NoteSnapshotMeta>>(emptyList()) }
    var selectedDetail by remember(visible, noteId) { mutableStateOf<NoteSnapshot?>(null) }
    var loadingList by remember(visible, noteId) { mutableStateOf(false) }
    var loadingDetail by remember(visible, noteId) { mutableStateOf(false) }
    var restoring by remember(visible, noteId) { mutableStateOf(false) }
    var confirmRestore by remember(visible, noteId) { mutableStateOf(false) }

    fun reloadList() {
        if (noteId.isBlank()) return
        scope.launch {
            loadingList = true
            repo.listSnapshots(noteId)
                .onSuccess { snapshots = it }
                .onFailure { onToast(it.message ?: "读取快照失败") }
            loadingList = false
        }
    }

    LaunchedEffect(visible, noteId) {
        if (!visible || noteId.isBlank()) return@LaunchedEffect
        selectedDetail = null; confirmRestore = false; reloadList()
    }

    AnimatedVisibility(visible = visible, enter = fadeIn(tween(150)), exit = fadeOut(tween(130))) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.28f))
                .clickable(remember { MutableInteractionSource() }, null) { onDismiss() },
            contentAlignment = Alignment.BottomCenter
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = slideInVertically(tween(220, easing = SujiTokens.EaseOut)) { it / 2 },
                exit = slideOutVertically(tween(170)) { it / 2 }
            ) {
                SnapshotHistorySheetCard(
                    dockHaze = dockHaze,
                    snapshots = snapshots,
                    selectedDetail = selectedDetail,
                    currentContent = currentContent,
                    currentKind = currentKind,
                    loadingList = loadingList,
                    loadingDetail = loadingDetail,
                    restoring = restoring,
                    confirmRestore = confirmRestore,
                    onRefresh = ::reloadList,
                    onBackToList = { selectedDetail = null; confirmRestore = false },
                    onDismiss = onDismiss,
                    onSelectMeta = { meta ->
                        confirmRestore = false
                        scope.launch {
                            loadingDetail = true
                            repo.getSnapshot(noteId, meta.snapshotId)
                                .onSuccess { selectedDetail = it }
                                .onFailure { onToast(it.message ?: "读取快照内容失败") }
                            loadingDetail = false
                        }
                    },
                    onRequestConfirm = { confirmRestore = true },
                    onCancelConfirm = { confirmRestore = false },
                    onConfirmRestore = { snap ->
                        if (restoring) return@SnapshotHistorySheetCard
                        scope.launch {
                            restoring = true
                            controller.restoreSnapshot(snap.snapshotId, renderHtmlMarkdown)
                                .onSuccess {
                                    onToast(res.getString(R.string.tr_snapshots_restored_toast))
                                    confirmRestore = false; selectedDetail = null; reloadList()
                                }
                                .onFailure { onToast(res.getString(R.string.tr_snapshots_restore_failed, it.message.orEmpty())) }
                            restoring = false
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun SnapshotHistorySheetCard(
    dockHaze: HazeState,
    snapshots: List<NoteSnapshotMeta>,
    selectedDetail: NoteSnapshot?,
    currentContent: String,
    currentKind: String,
    loadingList: Boolean,
    loadingDetail: Boolean,
    restoring: Boolean,
    confirmRestore: Boolean,
    onRefresh: () -> Unit,
    onBackToList: () -> Unit,
    onDismiss: () -> Unit,
    onSelectMeta: (NoteSnapshotMeta) -> Unit,
    onRequestConfirm: () -> Unit,
    onCancelConfirm: () -> Unit,
    onConfirmRestore: (NoteSnapshot) -> Unit
) {
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    SujiGlassSurface(
        hazeState = dockHaze,
        shape = shape,
        enablePrism = false,
        elevation = 12.dp,
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.76f)
            .clickable(remember { MutableInteractionSource() }, null) {}
    ) {
        Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            SnapshotSheetHeader(
                selectedDetail = selectedDetail,
                count = snapshots.size,
                loading = loadingList || loadingDetail || restoring,
                onBackToList = onBackToList,
                onRefresh = onRefresh,
                onDismiss = onDismiss
            )
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.25f), thickness = 0.6.dp)
            when {
                loadingDetail -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(sujiString(R.string.tr_snapshots_loading_detail), fontSize = 13.sp, color = colors.inkGhost)
                }
                selectedDetail != null -> SnapshotDetailBody(
                    snapshot = selectedDetail,
                    currentContent = currentContent,
                    currentKind = currentKind,
                    restoring = restoring,
                    confirmRestore = confirmRestore,
                    onRequestConfirm = onRequestConfirm,
                    onCancelConfirm = onCancelConfirm,
                    onConfirmRestore = { onConfirmRestore(selectedDetail) },
                    modifier = Modifier.weight(1f)
                )
                loadingList -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(sujiString(R.string.tr_snapshots_loading), fontSize = 13.sp, color = colors.inkGhost)
                }
                snapshots.isEmpty() -> SnapshotEmptyState(modifier = Modifier.weight(1f))
                else -> SnapshotMetaList(snapshots = snapshots, onSelect = onSelectMeta, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SnapshotSheetHeader(
    selectedDetail: NoteSnapshot?,
    count: Int,
    loading: Boolean,
    onBackToList: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (selectedDetail != null) {
            SujiIconSlot(
                icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                contentDescription = sujiString(R.string.tr_common_back),
                onClick = onBackToList,
                slotWidth = 30.dp, slotHeight = 30.dp, iconSize = 18.dp
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = sujiString(R.string.tr_snapshots_title),
                style = sujiTightTextStyle(fontFamily, 15.sp, 19.sp, colors.ink, FontWeight.SemiBold),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (selectedDetail != null) {
                    "${selectedDetail.actor} · ${formatSnapshotTime(selectedDetail.createdAtMs)}"
                } else {
                    sujiString(R.string.tr_snapshots_count, count.toString())
                },
                style = sujiTightTextStyle(fontFamily, 11.sp, 14.sp, colors.inkGhost),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (selectedDetail == null) {
            SujiIconSlot(
                icon = Icons.Rounded.Refresh,
                contentDescription = sujiString(R.string.tr_snapshots_refresh),
                onClick = { if (!loading) onRefresh() },
                enabled = !loading,
                slotWidth = 30.dp, slotHeight = 30.dp, iconSize = 17.dp
            )
        }
        SujiIconSlot(
            icon = Icons.Rounded.Close,
            contentDescription = sujiString(R.string.tr_common_back),
            onClick = onDismiss,
            slotWidth = 30.dp, slotHeight = 30.dp, iconSize = 17.dp
        )
    }
}
