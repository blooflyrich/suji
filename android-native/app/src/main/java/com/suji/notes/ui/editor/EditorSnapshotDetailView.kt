package com.suji.notes.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.NoteSnapshot
import com.suji.notes.core.NoteSnapshotMeta
import com.suji.notes.core.SnapshotDiffHelper
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val SNAPSHOT_TIME_FMT = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

internal fun formatSnapshotTime(ms: Long): String =
    if (ms <= 0L) "--" else SNAPSHOT_TIME_FMT.format(Date(ms))

private fun formatSnapshotByteSize(bytes: Long): String = when {
    bytes < 1024L -> "${bytes}B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
}

@Composable
internal fun SnapshotEmptyState(modifier: Modifier = Modifier) {
    val colors = LocalSujiColors.current
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            sujiString(R.string.tr_snapshots_empty_title),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = colors.inkSoft
        )
        Text(
            text = sujiString(R.string.tr_snapshots_empty_hint),
            fontSize = 12.sp,
            color = colors.inkGhost,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}

@Composable
internal fun SnapshotMetaList(
    snapshots: List<NoteSnapshotMeta>,
    onSelect: (NoteSnapshotMeta) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    LazyColumn(
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(snapshots, key = { it.snapshotId }) { item ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.paper.copy(alpha = 0.72f))
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .clickable { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = sujiString(SnapshotDiffHelper.sourceLabelRes(item.source)),
                            style = sujiTightTextStyle(fontFamily, 10.sp, 12.sp, colors.accent, FontWeight.Medium),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.accent.copy(alpha = 0.12f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1, softWrap = false
                        )
                        Text(
                            text = item.actor,
                            style = sujiTightTextStyle(fontFamily, 11.sp, 14.sp, colors.inkGhost),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    Text(
                        text = item.title.ifBlank { sujiString(R.string.tr_common_untitled_note) },
                        style = sujiTightTextStyle(fontFamily, 13.sp, 17.sp, colors.inkSoft, FontWeight.Medium),
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = formatSnapshotTime(item.createdAtMs),
                        style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, colors.inkGhost),
                        maxLines = 1, softWrap = false
                    )
                    Text(
                        text = formatSnapshotByteSize(item.byteSize),
                        style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 12.sp, colors.inkGhost),
                        maxLines = 1, softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
internal fun SnapshotDetailBody(
    snapshot: NoteSnapshot,
    currentContent: String,
    currentKind: String,
    restoring: Boolean,
    confirmRestore: Boolean,
    onRequestConfirm: () -> Unit,
    onCancelConfirm: () -> Unit,
    onConfirmRestore: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val displayKind = snapshot.kind.ifBlank { currentKind }
    val normalizedText = remember(snapshot.content, displayKind) {
        SnapshotDiffHelper.normalizeForDisplay(snapshot.content, displayKind)
    }
    val summary = remember(snapshot.content, currentContent, displayKind) {
        SnapshotDiffHelper.summarizeDiff(snapshot.content, currentContent, displayKind)
    }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = snapshot.title.ifBlank { sujiString(R.string.tr_common_untitled_note) },
                style = sujiTightTextStyle(fontFamily, 13.sp, 17.sp, colors.ink, FontWeight.Medium),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Text(
                text = if (summary.identical) {
                    sujiString(R.string.tr_snapshots_diff_identical)
                } else {
                    sujiString(R.string.tr_snapshots_diff_summary, summary.addedLines.toString(), summary.removedLines.toString())
                },
                style = sujiTightTextStyle(FontFamily.Monospace, 10.5.sp, 14.sp, colors.accent),
                maxLines = 1, softWrap = false
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(colors.paper.copy(alpha = 0.72f))
                .border(0.6.dp, colors.paperDeep.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(12.dp)
        ) {
            Text(
                text = normalizedText.ifBlank { " " },
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                color = colors.inkSoft
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = sujiString(R.string.tr_snapshots_restore_hint),
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                color = colors.inkGhost,
                modifier = Modifier.weight(1f)
            )
            if (confirmRestore) {
                SujiPill(
                    text = if (restoring) sujiString(R.string.tr_snapshots_restoring) else sujiString(R.string.tr_snapshots_restore_confirm),
                    height = 30.dp,
                    filled = true,
                    onClick = { if (!restoring) onConfirmRestore() }
                )
                SujiPill(
                    text = sujiString(R.string.tr_common_cancel),
                    height = 30.dp,
                    onClick = { if (!restoring) onCancelConfirm() }
                )
            } else {
                SujiPill(
                    text = sujiString(R.string.tr_snapshots_restore_button),
                    height = 30.dp,
                    tinted = true,
                    onClick = onRequestConfirm
                )
            }
        }
    }
}
