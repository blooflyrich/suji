package com.suji.notes.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

interface CoreEventCallback {
    fun onCoreEvent(event: String, payload: String)
}

/**
 * 直接连接 `libsuji_android.so` 的 JNI 原生桥。
 * 所有调用均为进程内微秒级 C-ABI 内存直通，无 WebView / 无 IPC 跳数。
 */
object SujiBridge {
    init {
        System.loadLibrary("suji_android")
    }

    private val _events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<CoreEvent> = _events.asSharedFlow()
    private val suppressNotesChangedOnThread = ThreadLocal<Boolean>()

    /** 仅屏蔽当前 JNI 调用线程同步回抛的 `notes-changed` 回声，绝不影响 Tokio 后台同步线程的远端事件。 */
    internal inline fun <T> withLocalNotesChangedSuppressed(block: () -> T): T {
        val prev = suppressNotesChangedOnThread.get()
        suppressNotesChangedOnThread.set(true)
        return try {
            block()
        } finally {
            if (prev == true) suppressNotesChangedOnThread.set(true)
            else suppressNotesChangedOnThread.remove()
        }
    }

    val eventCallback: CoreEventCallback = object : CoreEventCallback {
        override fun onCoreEvent(event: String, payload: String) {
            val parsed = when (event) {
                "notes-changed" -> {
                    if (suppressNotesChangedOnThread.get() == true) return
                    CoreEvent.NotesChanged
                }
                "sync-started" -> CoreEvent.SyncStarted
                "sync-progress" -> CoreEvent.SyncProgress(payload)
                "sync-peers-changed" -> CoreEvent.SyncPeersChanged
                else -> return
            }
            _events.tryEmit(parsed)
        }
    }

    external fun nativeInit(
        dataDir: String,
        cacheDir: String,
        deviceModel: String,
        callback: CoreEventCallback
    ): String

    external fun nativeStartSync(): String
    external fun nativeDataDir(): String

    external fun nativeNotesList(): String
    external fun nativeNotesGet(id: String): String
    external fun nativeNotesCreate(requestJson: String): String
    external fun nativeNotesUpdate(id: String, requestJson: String): String
    external fun nativeNotesDelete(id: String): String
    external fun nativeNotesTrashList(): String
    external fun nativeNotesRestore(id: String): String
    external fun nativeNotesRestoreBatch(idsJson: String): String
    external fun nativeNotesPurge(id: String): String
    external fun nativeNotesPurgeBatch(idsJson: String): String
    external fun nativeNotesTrashEmpty(): String
    external fun nativeNotesSearch(query: String): String
    external fun nativeSearchNotesV2(queryJson: String): String
    external fun nativeNotesMoveCategory(id: String, category: String): String
    external fun nativeNotesTogglePin(id: String): String
    external fun nativeNotesSetTags(id: String, tagsJson: String): String
    external fun nativeTagsGetPinned(vaultOnly: Boolean): String
    external fun nativeTagsSetPinned(tagsJson: String, vaultOnly: Boolean): String
    external fun nativeTagsRename(oldTag: String, newTag: String, includeChildren: Boolean, vaultOnly: Boolean): String
    external fun nativeTagsDelete(tag: String, includeChildren: Boolean, vaultOnly: Boolean): String
    external fun nativeNotesSetPrivacy(id: String, privacy: String): String
    external fun nativeNotesImportMarkdown(path: String, category: String): String
    external fun nativeNotesExportMarkdown(id: String, path: String): String

    external fun nativeCategoriesList(): String
    external fun nativeCategoriesCreate(name: String): String
    external fun nativeCategoriesRename(oldName: String, newName: String): String
    external fun nativeCategoriesDelete(name: String): String

    external fun nativeImagesSaveBytes(noteId: String, extension: String, data: ByteArray): String
    external fun nativeImagesSaveFromPath(noteId: String, filePath: String): String
    external fun nativeImagesCleanUnused(noteId: String, content: String): String
    external fun nativeImagesCleanAllUnused(): String

    external fun nativeAudioSaveBytes(noteId: String, extension: String, data: ByteArray): String
    external fun nativeAudioSaveFromPath(noteId: String, filePath: String): String

    external fun nativeAttachmentsSaveOriginal(name: String, data: ByteArray): String
    external fun nativeAttachmentsRestoreOriginal(name: String): ByteArray?
    external fun nativeAttachmentsSaveAnnotations(name: String, json: String): String
    external fun nativeAttachmentsLoadAnnotations(name: String): String?
    external fun nativeAttachmentsDeleteAnnotations(name: String): String

    external fun nativeOcrLoad(mediaSha256: String): String?
    external fun nativeOcrSave(sidecarJson: String): String
    external fun nativeOcrListPendingImages(limit: Int): String
    external fun nativeOcrLibrarySummary(): String
    external fun nativeOcrListLegacyImages(targetEngine: String, limit: Int): String
    external fun nativeOcrModelSpecsJson(): String
    external fun nativeOcrPlanSlices(imgW: Int, imgH: Int): String
    external fun nativeOcrDetDims(sliceW: Int, sliceH: Int, limitSideLen: Int): IntArray
    external fun nativeOcrDetPreprocess(sliceRgb: ByteArray, sliceW: Int, sliceH: Int, detW: Int, detH: Int): FloatArray
    external fun nativeOcrExtractBoxes(probMap: FloatArray, mapW: Int, mapH: Int, origW: Int, origH: Int): String
    external fun nativeOcrPrepareRecBatch(sliceRgb: ByteArray, sliceW: Int, sliceH: Int, quadsJson: String, targetH: Int): FloatArray
    external fun nativeOcrMergeLines(rawLinesJson: String, imgW: Int, imgH: Int): String

    external fun nativeSnapshotsList(noteId: String): String
    external fun nativeSnapshotsGet(noteId: String, snapshotId: String): String
    external fun nativeSnapshotsRestore(noteId: String, snapshotId: String): String

    external fun nativeBackupExport(destPath: String): String
    external fun nativeConfigGet(): String
    external fun nativeConfigSave(configJson: String): String

    external fun nativeSyncGetSettings(): String
    external fun nativeSyncSetEnabled(enabled: Boolean): String
    external fun nativeSyncSetDebounce(ms: Long): String
    external fun nativeSyncSetFallbackPoll(secs: Long): String
    external fun nativeSyncNotifyResume(reason: String): String
    external fun nativeSyncTrigger(): String
    external fun nativeSyncGeneratePairCode(): String
    external fun nativeSyncPair(code: String): String
    external fun nativeSyncIsPaired(): Boolean
    external fun nativeSyncDeviceId(): String
    external fun nativeSyncDeviceName(): String
    external fun nativeSyncSetDeviceName(name: String): String
    external fun nativeSyncTrustedDeviceInfos(): String
    external fun nativeSyncRenamePeer(peerId: String, alias: String): String
    external fun nativeSyncUntrustDevice(peerId: String): String
    external fun nativeSyncRecentLogs(limit: Int): String

    external fun nativeLog(level: String, message: String)
    external fun nativeDiagnosticsReport(): String
}
