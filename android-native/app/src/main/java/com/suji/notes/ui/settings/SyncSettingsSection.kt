package com.suji.notes.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.TrustedDeviceInfo
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiSingleLineInput
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.SyncStateHolder
import com.suji.notes.ui.state.SyncUiState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily

/**
 * 设置页分组五：局域网端到端加密同步（连接状态 / 本机名与 ID / 已配对设备备注与移出 / 配对与防抖诊断）。
 */
@Composable
fun SyncSettingsSection(
    syncState: SyncUiState,
    syncHolder: SyncStateHolder,
    repo: SujiRepository,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onToast: (String) -> Unit
) {
    val online = syncState.trustedDevices.isNotEmpty() &&
        syncState.settings.enabled &&
        syncState.lastResult?.status !in setOf("no_peer", "disabled", "not_trusted")
    val summary = when {
        !syncState.settings.enabled -> sujiString(R.string.tr_sync_disabled)
        online -> "已连接"
        syncState.trustedDevices.isNotEmpty() -> "待上线"
        else -> "未配对"
    }

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_sync_title),
        subtitle = "纯本地局域网 · ChaCha20 加密",
        summaryBadge = summary,
        badgeActive = online,
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsToggleRow(
                label = sujiString(R.string.tr_sync_enable),
                hint = sujiString(R.string.tr_sync_enable_hint),
                checked = syncState.settings.enabled,
                onCheckedChange = syncHolder::setSyncEnabled
            )

            SyncStatusAndIdentityCard(
                syncState = syncState,
                onSaveDeviceName = syncHolder::updateDeviceName,
                onRenamePeer = syncHolder::renamePeer,
                onUntrustPeer = syncHolder::untrustDevice,
                onToast = onToast
            )

            SyncPairingCard(
                syncState = syncState,
                syncHolder = syncHolder,
                onToast = onToast
            )

            SyncTriggerAndDebounceBlock(
                syncState = syncState,
                syncHolder = syncHolder
            )

            SyncDiagnosticsBlock(
                syncHolder = syncHolder,
                repo = repo,
                onToast = onToast
            )
        }
    }
}

@Composable
private fun SyncStatusAndIdentityCard(
    syncState: SyncUiState,
    onSaveDeviceName: (String) -> Unit,
    onRenamePeer: (String, String) -> Unit,
    onUntrustPeer: (String) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    var editingSelfName by remember { mutableStateOf(false) }
    var selfDraft by remember { mutableStateOf("") }
    val online = syncState.trustedDevices.isNotEmpty() &&
        syncState.settings.enabled &&
        syncState.lastResult?.status !in setOf("no_peer", "disabled", "not_trusted")
    val statusText = when {
        !syncState.settings.enabled -> sujiString(R.string.tr_sync_disabled)
        online -> "已连接并自动同步"
        syncState.trustedDevices.isNotEmpty() -> "等待已配对设备上线…"
        else -> "尚未配对设备"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.paper.copy(alpha = 0.65f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "首次添加设备通过 6 位配对码校验一次，配对后同 WiFi 下自动静默同步，不经任何云服务。",
            fontSize = 10.5.sp,
            lineHeight = 15.sp,
            color = colors.inkFaint
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(sujiString(R.string.tr_sync_connection), fontSize = 11.sp, color = colors.inkFaint)
            Text(
                text = statusText,
                style = sujiTightTextStyle(fontFamily, 11.sp, 14.sp, if (online) colors.accent else colors.inkGhost, FontWeight.Medium)
            )
        }

        if (syncState.trustedDevices.isNotEmpty()) {
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            Text("已配对设备（${syncState.trustedDevices.size} 台）", fontSize = 10.5.sp, color = colors.inkFaint)
            syncState.trustedDevices.forEach { peer ->
                TrustedPeerRow(peer = peer, onRename = onRenamePeer, onUntrust = onUntrustPeer)
            }
        }

        HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("本机设备名", fontSize = 11.sp, color = colors.inkFaint, maxLines = 1, softWrap = false)
            if (editingSelfName) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.cardSurface)
                        .border(0.8.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    SujiSingleLineInput(
                        value = selfDraft,
                        onValueChange = { if (it.length <= 48) selfDraft = it },
                        placeholder = "输入设备名称",
                        fontSize = 11.5.sp,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            if (selfDraft.isNotBlank()) onSaveDeviceName(selfDraft)
                            editingSelfName = false
                        })
                    )
                }
                SujiPill(text = sujiString(R.string.tr_common_save), height = 26.dp, filled = true, onClick = {
                    if (selfDraft.isNotBlank()) onSaveDeviceName(selfDraft)
                    editingSelfName = false
                })
                SujiPill(text = sujiString(R.string.tr_common_cancel), height = 26.dp, onClick = { editingSelfName = false })
            } else {
                Text(
                    text = syncState.deviceName.ifBlank { "—" },
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.inkSoft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                SujiPill(text = "改名", height = 24.dp, tinted = true, onClick = {
                    selfDraft = syncState.deviceName
                    editingSelfName = true
                })
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(sujiString(R.string.tr_sync_device_id), fontSize = 11.sp, color = colors.inkFaint, maxLines = 1, softWrap = false)
            Text(
                text = syncState.deviceId.takeIf { it.isNotBlank() }?.let { "${it.take(12)}…" } ?: "—",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = colors.inkSoft,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (syncState.deviceId.isNotBlank()) {
                SujiPill(text = "复制", height = 24.dp, onClick = {
                    if (SettingsSystemHelper.copyToClipboard(context, "Suji Device ID", syncState.deviceId)) {
                        onToast("已复制本机设备 ID")
                    }
                })
            }
        }
    }
}

@Composable
private fun TrustedPeerRow(
    peer: TrustedDeviceInfo,
    onRename: (String, String) -> Unit,
    onUntrust: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    var editing by remember(peer.id) { mutableStateOf(false) }
    var aliasDraft by remember(peer.id) { mutableStateOf(peer.alias.ifBlank { peer.name }) }
    var confirmRemove by remember(peer.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(colors.cardSurface.copy(alpha = 0.85f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.50f), RoundedCornerShape(9.dp))
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (editing) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.paper)
                        .border(0.8.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    SujiSingleLineInput(
                        value = aliasDraft,
                        onValueChange = { if (it.length <= 48) aliasDraft = it },
                        placeholder = peer.name.ifBlank { "输入备注（留空还原）" },
                        fontSize = 11.5.sp
                    )
                }
                SujiPill(text = sujiString(R.string.tr_common_save), height = 26.dp, filled = true, onClick = {
                    onRename(peer.id, aliasDraft)
                    editing = false
                })
                SujiPill(text = sujiString(R.string.tr_common_cancel), height = 26.dp, onClick = { editing = false })
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = peer.displayName,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = peer.id.take(12),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        color = colors.inkGhost,
                        maxLines = 1
                    )
                }
                if (confirmRemove) {
                    SujiPill(text = sujiString(R.string.tr_common_cancel), height = 25.dp, onClick = { confirmRemove = false })
                    SujiPill(
                        text = "确认移出",
                        height = 25.dp,
                        borderColor = colors.danger.copy(alpha = 0.55f),
                        onClick = { confirmRemove = false; onUntrust(peer.id) }
                    )
                } else {
                    SujiPill(text = "备注", height = 25.dp, tinted = true, onClick = {
                        aliasDraft = peer.alias.ifBlank { peer.name }
                        editing = true
                    })
                    SujiPill(
                        text = "移出",
                        height = 25.dp,
                        borderColor = colors.danger.copy(alpha = 0.40f),
                        onClick = { confirmRemove = true }
                    )
                }
            }
        }
    }
}
