package com.suji.notes.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.BuildConfig
import com.suji.notes.R
import com.suji.notes.core.AndroidOcrWorker
import com.suji.notes.core.LocalSujiResources
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import kotlinx.coroutines.launch

/**
 * 设置页分组六：全量 ZIP 备份、全库清理未使用图片与应用内更新检测。
 */
@Composable
fun StorageAndUpdateSection(
    session: AppSessionState,
    ocrWorker: AndroidOcrWorker,
    onToggleAutoOcr: (Boolean) -> Unit,
    repo: SujiRepository,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onNotesChanged: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val localizedRes = LocalSujiResources.current ?: context.resources
    val colors = LocalSujiColors.current
    val scope = rememberCoroutineScope()

    var backupBusy by remember { mutableStateOf(false) }
    var backupStatus by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var cleanBusy by remember { mutableStateOf(false) }
    var cleanStatus by remember { mutableStateOf<String?>(null) }

    SettingsCollapsibleSection(
        title = sujiString(R.string.tr_settings_storage_title),
        subtitle = sujiString(R.string.tr_settings_storage_subtitle),
        summaryBadge = "v${BuildConfig.VERSION_NAME}",
        expanded = expanded,
        onToggle = onToggleExpand
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            SettingsActionRow(
                title = sujiString(R.string.tr_settings_storage_backup_title),
                subtitle = sujiString(R.string.tr_settings_storage_backup_desc),
                buttonText = if (backupBusy) {
                    sujiString(R.string.tr_settings_storage_exporting)
                } else {
                    sujiString(R.string.tr_settings_storage_export_backup)
                },
                buttonFilled = true,
                enabled = !backupBusy,
                onClick = {
                    backupBusy = true
                    backupStatus = null
                    scope.launch {
                        repo.exportBackupZip("")
                            .onSuccess { res ->
                                val sizeText = SettingsSystemHelper.formatByteSize(res.archiveBytes)
                                val msg = "已打包 ${res.fileCount} 个文件（$sizeText），请在系统分享面板中保存或发送"
                                backupStatus = true to msg
                                SettingsSystemHelper.shareBackupZipFile(context, res.path)
                                    .onFailure { err -> onToast("调起分享失败：${err.message}") }
                            }
                            .onFailure { err ->
                                val msg = "备份导出失败：${err.message ?: "未知错误"}"
                                backupStatus = false to msg
                                onToast(msg)
                            }
                        backupBusy = false
                    }
                }
            )
            backupStatus?.let { (ok, msg) ->
                Text(
                    text = msg,
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = if (ok) colors.accent else colors.danger
                )
            }

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            OcrSettingsBlock(
                autoOcrEnabled = session.config.autoOcrEnabled,
                ocrWorker = ocrWorker,
                onToggleAutoOcr = onToggleAutoOcr,
                onToast = onToast
            )

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            SettingsActionRow(
                title = sujiString(R.string.tr_settings_storage_clean_title),
                subtitle = sujiString(R.string.tr_settings_storage_clean_desc),
                buttonText = if (cleanBusy) {
                    sujiString(R.string.tr_settings_storage_cleaning)
                } else {
                    sujiString(R.string.tr_settings_storage_clean_now)
                },
                buttonTinted = true,
                enabled = !cleanBusy,
                onClick = {
                    cleanBusy = true
                    cleanStatus = null
                    scope.launch {
                        SettingsSystemHelper.cleanAllNotesUnusedImages(repo)
                            .onSuccess { res ->
                                val msg = when {
                                    res.removedOrphanDirs > 0 -> localizedRes.getString(
                                        R.string.tr_settings_storage_clean_result_with_orphans,
                                        res.scannedNotes.toString(),
                                        res.removedCount.toString(),
                                        res.removedOrphanDirs.toString()
                                    )
                                    res.removedCount > 0 -> localizedRes.getString(
                                        R.string.tr_settings_storage_clean_result,
                                        res.scannedNotes.toString(),
                                        res.removedCount.toString()
                                    )
                                    else -> localizedRes.getString(
                                        R.string.tr_settings_storage_clean_none,
                                        res.scannedNotes.toString()
                                    )
                                }
                                cleanStatus = msg
                                onToast(msg)
                                if (res.removedCount > 0 || res.removedOrphanDirs > 0) onNotesChanged()
                            }
                            .onFailure { err ->
                                val msg = localizedRes.getString(
                                    R.string.tr_settings_storage_clean_failed,
                                    err.message ?: "unknown"
                                )
                                cleanStatus = msg
                                onToast(msg)
                            }
                        cleanBusy = false
                    }
                }
            )
            cleanStatus?.let { msg ->
                Text(text = msg, fontSize = 10.5.sp, lineHeight = 15.sp, color = colors.inkFaint)
            }

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            AppUpdateCheckCard(onToast = onToast)
        }
    }
}

/**
 * 可复用的应用内更新检测卡片（设置页与关于页共用，直连 GitHub Releases API 检测新版本与 APK 下载）。
 */
@Composable
fun AppUpdateCheckCard(
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val scope = rememberCoroutineScope()
    val currentVersion = BuildConfig.VERSION_NAME

    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateCheckResult?>(null) }
    val upToDateToast = sujiString(R.string.tr_settings_update_not_available)
    val availableToastTpl = sujiString(R.string.tr_settings_update_available, "__VER__")

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.paper.copy(alpha = 0.65f))
            .border(0.6.dp, colors.paperDeep.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = sujiString(R.string.tr_settings_update_title),
                    style = sujiTightTextStyle(fontFamily, 12.sp, 16.sp, colors.inkSoft, FontWeight.SemiBold)
                )
                Text(
                    text = sujiString(R.string.tr_settings_update_current_version, "v$currentVersion"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = colors.inkGhost
                )
            }
            SujiPill(
                text = if (checking) sujiString(R.string.tr_settings_update_checking) else sujiString(R.string.tr_settings_update_check),
                height = 29.dp,
                tinted = true,
                onClick = if (!checking) {
                    {
                        checking = true
                        scope.launch {
                            val checked = SettingsSystemHelper.checkLatestRelease(currentVersion)
                            result = checked
                            checking = false
                            when (checked) {
                                is UpdateCheckResult.UpToDate -> onToast(upToDateToast)
                                is UpdateCheckResult.UpdateAvailable -> onToast(availableToastTpl.replace("__VER__", "v${checked.latestVersion}"))
                                is UpdateCheckResult.Error -> onToast(checked.message)
                            }
                        }
                    }
                } else null
            )
        }

        when (val r = result) {
            is UpdateCheckResult.UpToDate -> {
                Text(
                    text = "${sujiString(R.string.tr_settings_update_not_available)}（GitHub 最新 v${r.latestVersion}）",
                    fontSize = 11.sp,
                    color = colors.accent
                )
            }
            is UpdateCheckResult.Error -> {
                Text(text = r.message, fontSize = 11.sp, color = colors.danger)
            }
            is UpdateCheckResult.UpdateAvailable -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.accentMist.copy(alpha = 0.72f))
                        .border(0.7.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .padding(9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = sujiString(R.string.tr_settings_update_available, "v${r.latestVersion}"),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.accent
                    )
                    if (r.releaseNotes.isNotBlank()) {
                        Text(
                            text = r.releaseNotes.lines().take(5).joinToString("\n"),
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                            color = colors.inkSoft,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!r.apkDownloadUrl.isNullOrBlank()) {
                            SujiPill(
                                text = sujiString(R.string.tr_settings_update_download),
                                height = 28.dp,
                                filled = true,
                                onClick = { SettingsSystemHelper.openExternalUrl(context, r.apkDownloadUrl, onToast) }
                            )
                        }
                        SujiPill(
                            text = "查看 Release",
                            height = 28.dp,
                            tinted = true,
                            onClick = { SettingsSystemHelper.openExternalUrl(context, r.releaseUrl, onToast) }
                        )
                    }
                }
            }
            null -> Unit
        }
    }
}
