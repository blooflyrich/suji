package com.suji.notes.ui.state

import com.suji.notes.core.DiagEntry
import com.suji.notes.core.ParsedSyncResult
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.SyncSettings
import com.suji.notes.core.TrustedDeviceInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 局域网同步领域状态（独立隔离，同步心跳与日志刷新不会引起主页瀑布流列表重组）。
 */
data class SyncUiState(
    val settings: SyncSettings = SyncSettings(),
    val syncing: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "",
    val trustedDevices: List<TrustedDeviceInfo> = emptyList(),
    val activePairCode: String? = null,
    val lastResult: ParsedSyncResult? = null,
    val lastError: String? = null,
    val lastAtMillis: Long = 0L
)

class SyncStateHolder(
    private val scope: CoroutineScope,
    private val repo: SujiRepository,
    private val onToast: (String) -> Unit
) {
    private val _state = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    /** 独立同步日志流，避免日志更新触发主页或根导航壳重组。 */
    private val _recentLogs = MutableStateFlow<List<DiagEntry>>(emptyList())
    val recentLogs: StateFlow<List<DiagEntry>> = _recentLogs.asStateFlow()

    fun refreshAll() {
        scope.launch {
            val settings = repo.getSyncSettings().getOrNull()
            val devId = runCatching { repo.getSyncDeviceId() }.getOrDefault("")
            val devName = runCatching { repo.getSyncDeviceName() }.getOrDefault("")
            val peers = repo.getTrustedDevices().getOrDefault(emptyList())
            val logs = repo.getSyncRecentLogs(50).getOrDefault(emptyList())
            _state.update {
                it.copy(
                    settings = settings ?: it.settings,
                    deviceId = devId,
                    deviceName = devName,
                    trustedDevices = peers
                )
            }
            _recentLogs.value = logs
        }
    }

    fun onSyncStartedEvent() {
        _state.update { it.copy(syncing = true) }
    }

    fun onSyncProgressEvent(rawPayload: String) {
        val parsed = repo.parseSyncResultJson(rawPayload)
        _state.update {
            it.copy(
                syncing = false,
                lastResult = parsed,
                lastError = if (parsed.isError) parsed.describe() else null,
                lastAtMillis = System.currentTimeMillis()
            )
        }
        refreshLogsOnly()
    }

    fun onPeersChangedEvent() {
        scope.launch {
            val peers = repo.getTrustedDevices().getOrDefault(emptyList())
            _state.update { it.copy(trustedDevices = peers) }
        }
    }

    fun setSyncEnabled(enabled: Boolean) {
        scope.launch {
            repo.setSyncEnabled(enabled)
                .onSuccess {
                    _state.update { it.copy(settings = it.settings.copy(enabled = enabled)) }
                }
                .onFailure { onToast("切换同步开关失败：${it.message}") }
        }
    }

    fun setSyncDebounce(ms: Long) {
        scope.launch {
            val clamped = ms.coerceIn(300L, 15_000L)
            repo.setSyncDebounce(clamped)
                .onSuccess {
                    _state.update { it.copy(settings = it.settings.copy(debounceMs = clamped)) }
                }
                .onFailure { onToast("更新防抖间隔失败：${it.message}") }
        }
    }

    fun setFallbackPollSecs(secs: Long) {
        scope.launch {
            repo.setSyncFallbackPollSecs(secs.coerceAtLeast(0L))
                .onSuccess { normalized ->
                    _state.update { it.copy(settings = it.settings.copy(fallbackPollSecs = normalized)) }
                }
                .onFailure { onToast("更新低频兜底设置失败：${it.message}") }
        }
    }

    fun onForegroundResumed() {
        scope.launch { repo.notifySyncResume("foreground") }
    }

    fun onWifiRecovered() {
        scope.launch { repo.notifySyncResume("wifi_recovered") }
    }

    fun triggerSyncNow() {
        scope.launch {
            _state.update { it.copy(syncing = true) }
            repo.triggerSync()
                .onSuccess { res ->
                    _state.update {
                        it.copy(
                            syncing = false,
                            lastResult = res,
                            lastError = if (res.isError) res.describe() else null,
                            lastAtMillis = System.currentTimeMillis()
                        )
                    }
                    onToast(res.describe())
                    refreshLogsOnly()
                }
                .onFailure { err ->
                    _state.update { it.copy(syncing = false, lastError = err.message) }
                    onToast("同步失败：${err.message}")
                }
        }
    }

    fun generatePairCode() {
        scope.launch {
            repo.generatePairCode()
                .onSuccess { code -> _state.update { it.copy(activePairCode = code) } }
                .onFailure { onToast("生成配对码失败：${it.message}") }
        }
    }

    fun clearActivePairCode() {
        _state.update { it.copy(activePairCode = null) }
    }

    fun pairWithCode(code: String) {
        val clean = code.trim()
        if (clean.isEmpty()) return
        scope.launch {
            repo.pairWithCode(clean)
                .onSuccess {
                    onToast("配对成功")
                    refreshAll()
                }
                .onFailure { onToast("配对失败：${it.message}") }
        }
    }

    fun updateDeviceName(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        scope.launch {
            repo.setSyncDeviceName(clean)
                .onSuccess { saved ->
                    _state.update { it.copy(deviceName = saved) }
                    onToast("设备名称已更新")
                }
                .onFailure { onToast("修改设备名失败：${it.message}") }
        }
    }

    fun renamePeer(peerId: String, alias: String) {
        scope.launch {
            repo.renamePeer(peerId, alias.trim())
                .onSuccess { onPeersChangedEvent() }
                .onFailure { onToast("修改备注失败：${it.message}") }
        }
    }

    fun untrustDevice(peerId: String) {
        scope.launch {
            repo.untrustDevice(peerId)
                .onSuccess {
                    onToast("已移出信任设备")
                    onPeersChangedEvent()
                }
                .onFailure { onToast("移出设备失败：${it.message}") }
        }
    }

    private fun refreshLogsOnly() {
        scope.launch {
            _recentLogs.value = repo.getSyncRecentLogs(50).getOrDefault(emptyList())
        }
    }
}
