package com.suji.notes.ui.editor

import com.suji.notes.core.Note
import com.suji.notes.core.SaveNoteRequest
import com.suji.notes.core.SujiRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PreparedLoadedNote(
    val note: Note,
    val plainBlocks: List<PlainBlock>?,
    val preparsedMarkdown: PreparsedMarkdownBlocks?,
    val wordCount: Int
)

enum class EditorSaveState { SAVED, DIRTY, SAVING, ERROR }

/** 主线程 O(1) 捕获的不可变草稿快照，HTML 序列化与空草稿判定统一延后至 `Dispatchers.Default`。 */
data class EditorDraftSnapshot(
    val noteId: String,
    val title: String,
    val markdownText: String,
    val plainBlocks: List<PlainBlock>?,
    val category: String,
    val kind: String,
    val tags: List<String>,
    val pinned: Boolean,
    val privacy: String
)

private data class ResolvedDraftContent(
    val content: String,
    val isEmpty: Boolean
)

private data class SavedContentTuple(
    val title: String,
    val content: String,
    val category: String
)

/**
 * 编辑器串行持久化引擎：
 * - 450ms 防抖合批写盘 + `Mutex` 串行队列杜绝并发覆写；
 * - 纯内存草稿延迟落盘（空白草稿零写盘）；
 * - 常规正文保存屏蔽同线程 `notes-changed` 回声并回调 `onLocalSaved` 原地 patch 单条元数据；
 * - 退页经 `NonCancellable` 同步捕获快照后异步冲刷防最后 450ms 丢字，并静默清除未触碰空白草稿。
 */
class EditorDraftPersistence(
    private val sessionKey: Long,
    private val freshDraftNoteId: String?,
    private val repo: SujiRepository,
    private val scope: CoroutineScope,
    private val readSnapshot: () -> EditorDraftSnapshot,
    private val onStateUpdate: (EditorSaveState) -> Unit,
    private val onMaterialized: (created: Note, sessionKey: Long) -> Unit,
    private val onLocalSaved: (updated: Note, plainBlocks: List<PlainBlock>?) -> Unit,
    private val onTagsSynced: (List<String>) -> Unit = {},
    private val onNotesChanged: () -> Unit,
    private val onToast: (String) -> Unit
) {
    private val mutex = Mutex()
    private var debounceJob: Job? = null
    private var externalReloadJob: Job? = null
    private var lastSaved: SavedContentTuple? = null
    private var exitFlushed = false
    private var autoSavePaused = false
    private var pendingSaveWhilePaused = false

    fun seedSavedBaseline(title: String, content: String, category: String) {
        lastSaved = SavedContentTuple(title, content, category)
    }

    fun resetBaselineForRestore(title: String, content: String, category: String) {
        externalReloadJob?.cancel()
        pendingSaveWhilePaused = false
        debounceJob?.cancel()
        lastSaved = SavedContentTuple(title, content, category)
        onStateUpdate(EditorSaveState.SAVED)
    }

    /** 已持有 `withLock` 时先冲刷内存未保存修改，保证回滚前的 `pre_restore` 快照不丢当前输入。 */
    internal suspend fun flushDirtyUnlocked() {
        val snap = readSnapshot()
        if (snap.noteId.isBlank()) return
        val resolved = resolveDraftContent(snap)
        val target = SavedContentTuple(snap.title, resolved.content, snap.category)
        if (lastSaved == target) return
        repo.updateNote(
            snap.noteId,
            SaveNoteRequest(snap.title, resolved.content, snap.category, snap.kind),
            suppressBroadcast = true
        ).onSuccess { updated ->
            lastSaved = target
            onLocalSaved(updated, snap.plainBlocks)
        }
    }

    fun updateSavedCategory(category: String) {
        lastSaved = lastSaved?.copy(category = category)
    }

    fun scheduleDebouncedSave() {
        externalReloadJob?.cancel()
        onStateUpdate(EditorSaveState.DIRTY)
        debounceJob?.cancel()
        if (autoSavePaused) {
            pendingSaveWhilePaused = true
            return
        }
        pendingSaveWhilePaused = false
        debounceJob = scope.launch {
            delay(AUTO_SAVE_DEBOUNCE_MS)
            persistLocked(manual = false)
        }
    }

    /** 滑返跟手动画期暂停待触发的防抖落盘，避免中途更新 `_allNotes` 触发底层主页重排掉帧；取消滑返后立即补存。 */
    fun setAutoSavePaused(paused: Boolean) {
        if (autoSavePaused == paused) return
        autoSavePaused = paused
        if (paused) {
            if (debounceJob?.isActive == true) {
                debounceJob?.cancel()
                pendingSaveWhilePaused = true
            }
        } else if (pendingSaveWhilePaused && !exitFlushed) {
            pendingSaveWhilePaused = false
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(120L)
                persistLocked(manual = false)
            }
        }
    }

    fun saveNow(manual: Boolean) {
        externalReloadJob?.cancel()
        pendingSaveWhilePaused = false
        debounceJob?.cancel()
        scope.launch { persistLocked(manual = manual) }
    }

    /** 后台并行预解析正文与首屏前 6 张本地图 EXIF 宽高比（铁律 #22），其余图片转后台静默预热。 */
    internal suspend fun prepareLoadedNote(loaded: Note, renderHtmlMarkdown: Boolean): PreparedLoadedNote =
        coroutineScope {
            val prewarmDeferred = async(Dispatchers.IO) {
                EditorImageAspectCache.prewarmPriorityAndReturnRemaining(loaded.content, repo::resolveMediaFile)
            }
            val parsedDeferred = async(Dispatchers.Default) {
                if (loaded.isPlain) {
                    val blks = PlainHtmlCodec.parseHtmlToBlocks(loaded.content)
                    Triple(blks, null, MarkdownEditHelpers.countPlainBlockWords(loaded.title, blks))
                } else {
                    val effHtml = shouldRenderHtmlMarkdown(loaded.content, renderHtmlMarkdown)
                    val blks = SujiMarkdownParser.parse(loaded.content, renderHtml = effHtml)
                    val count = MarkdownEditHelpers.countWords(loaded.title, loaded.content, isPlain = false)
                    Triple(null, PreparsedMarkdownBlocks(loaded.content, effHtml, blks), count)
                }
            }
            val (plainBlocks, preparsedMd, wordCount) = parsedDeferred.await()
            val remainingRefs = prewarmDeferred.await()
            if (remainingRefs.isNotEmpty() && !exitFlushed) {
                scope.launch(Dispatchers.IO) {
                    EditorImageAspectCache.prewarmRefs(remainingRefs, repo::resolveMediaFile)
                }
            }
            PreparedLoadedNote(loaded, plainBlocks, preparsedMd, wordCount)
        }

    /** 在无本地未保存修改且串行持锁的前提下热拉取远端同步正文，避免与本地保存竞态或打断用户输入。 */
    internal fun scheduleExternalReload(
        targetNoteId: String,
        renderHtmlMarkdown: Boolean,
        shouldSkip: suspend (Note) -> Boolean,
        onPrepared: (PreparedLoadedNote) -> Unit
    ) {
        if (exitFlushed || targetNoteId.isBlank()) return
        externalReloadJob?.cancel()
        externalReloadJob = scope.launch {
            mutex.withLock {
                if (exitFlushed) return@withLock
                val loaded = repo.getNote(targetNoteId).getOrNull() ?: return@withLock
                if (shouldSkip(loaded)) return@withLock
                val prepared = prepareLoadedNote(loaded, renderHtmlMarkdown)
                if (!exitFlushed) onPrepared(prepared)
            }
        }
    }

    suspend fun ensureMaterialized(): String? = mutex.withLock {
        val snap = readSnapshot()
        if (snap.noteId.isNotBlank()) return@withLock snap.noteId
        val resolved = resolveDraftContent(snap)
        materializeUnlocked(snap, resolved.content)
    }

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }

    /** 删除笔记退出时取消防抖并跳过退页写回，避免已删笔记被二次回写。 */
    fun cancelPendingAndSkipFlush() {
        exitFlushed = true
        pendingSaveWhilePaused = false
        debounceJob?.cancel()
        externalReloadJob?.cancel()
    }

    /**
     * Activity 退入后台（ON_PAUSE）时立即冲刷未落盘的 450ms 防抖草稿，防止之后回盖悬浮窗对同一篇笔记的修改。
     * 注意：绝不置位 `exitFlushed`，以便切回前台时仍可接收悬浮窗写入引发的热同步与后续正常编辑退页保存。
     */
    fun flushOnPause() {
        if (exitFlushed) return
        pendingSaveWhilePaused = false
        debounceJob?.cancel()
        val snap = readSnapshot()
        scope.launch {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (exitFlushed) return@withLock
                    val resolved = resolveDraftContent(snap)
                    if (snap.noteId.isBlank()) {
                        if (!resolved.isEmpty) {
                            materializeUnlocked(snap, resolved.content)
                        } else {
                            onStateUpdate(EditorSaveState.SAVED)
                        }
                        return@withLock
                    }
                    val target = SavedContentTuple(snap.title, resolved.content, snap.category)
                    if (lastSaved == target) {
                        onStateUpdate(EditorSaveState.SAVED)
                        return@withLock
                    }
                    onStateUpdate(EditorSaveState.SAVING)
                    repo.updateNote(
                        snap.noteId,
                        SaveNoteRequest(snap.title, resolved.content, snap.category, snap.kind),
                        suppressBroadcast = true
                    ).onSuccess { updated ->
                        lastSaved = target
                        onLocalSaved(updated, snap.plainBlocks)
                        onStateUpdate(EditorSaveState.SAVED)
                    }.onFailure {
                        onStateUpdate(EditorSaveState.ERROR)
                    }
                }
            }
        }
    }

    /** 退页同步 O(1) 捕获当前快照并经 `NonCancellable` 后台序列化冲刷或静默清理空白草稿。 */
    fun flushBeforeExit() {
        if (exitFlushed) return
        exitFlushed = true
        pendingSaveWhilePaused = false
        debounceJob?.cancel()
        externalReloadJob?.cancel()
        val snap = readSnapshot()
        scope.launch {
            withContext(NonCancellable) {
                mutex.withLock {
                    val resolved = resolveDraftContent(snap)
                    if (snap.noteId.isBlank()) {
                        if (!resolved.isEmpty) materializeUnlocked(snap, resolved.content)
                        return@withLock
                    }
                    if (snap.noteId == freshDraftNoteId && resolved.isEmpty) {
                        repo.softDeleteNote(snap.noteId)
                        repo.purgeNote(snap.noteId)
                        onNotesChanged()
                        return@withLock
                    }
                    val target = SavedContentTuple(snap.title, resolved.content, snap.category)
                    if (lastSaved != target) {
                        repo.updateNote(
                            snap.noteId,
                            SaveNoteRequest(snap.title, resolved.content, snap.category, snap.kind),
                            suppressBroadcast = true
                        ).onSuccess { updated ->
                            lastSaved = target
                            onLocalSaved(updated, snap.plainBlocks)
                        }
                    }
                }
            }
        }
    }

    private suspend fun resolveDraftContent(snap: EditorDraftSnapshot): ResolvedDraftContent =
        withContext(Dispatchers.Default) {
            val plain = snap.plainBlocks
            if (plain != null) {
                val empty = MarkdownEditHelpers.isPlainBlocksEffectivelyEmpty(
                    snap.title, plain, snap.tags, snap.pinned, snap.privacy
                )
                val html = if (empty && snap.noteId.isBlank()) "" else PlainHtmlCodec.blocksToStoredHtml(plain)
                ResolvedDraftContent(html, empty)
            } else {
                val empty = MarkdownEditHelpers.isEffectivelyEmpty(
                    snap.title, snap.markdownText, snap.tags, snap.pinned, snap.privacy
                )
                ResolvedDraftContent(snap.markdownText, empty)
            }
        }

    private suspend fun persistLocked(manual: Boolean) = mutex.withLock {
        val snap = readSnapshot()
        val resolved = resolveDraftContent(snap)
        if (snap.noteId.isBlank()) {
            if (resolved.isEmpty) {
                onStateUpdate(EditorSaveState.SAVED)
                return@withLock
            }
            materializeUnlocked(snap, resolved.content)
            return@withLock
        }
        if (!manual && snap.noteId == freshDraftNoteId && resolved.isEmpty) {
            onStateUpdate(EditorSaveState.SAVED)
            return@withLock
        }
        val target = SavedContentTuple(snap.title, resolved.content, snap.category)
        if (!manual && lastSaved == target) {
            onStateUpdate(EditorSaveState.SAVED)
            return@withLock
        }
        onStateUpdate(EditorSaveState.SAVING)
        repo.updateNote(
            snap.noteId,
            SaveNoteRequest(snap.title, resolved.content, snap.category, snap.kind),
            suppressBroadcast = true
        )
            .onSuccess { updated ->
                lastSaved = target
                onLocalSaved(updated, snap.plainBlocks)
                onStateUpdate(EditorSaveState.SAVED)
            }
            .onFailure { err ->
                onStateUpdate(EditorSaveState.ERROR)
                if (manual) onToast("保存失败：${err.message}")
            }
    }

    private suspend fun materializeUnlocked(snap: EditorDraftSnapshot, content: String): String? {
        val created = repo.createNote(SaveNoteRequest(snap.title, content, snap.category, snap.kind))
            .onFailure { onToast("创建笔记失败：${it.message}") }
            .getOrNull() ?: return null
        if (snap.privacy.isNotBlank()) repo.setPrivacy(created.id, snap.privacy)
        val mergedTags = LinkedHashMap<String, String>().apply {
            snap.tags.forEach { t -> putIfAbsent(t.lowercase(), t) }
            created.tags.forEach { t -> putIfAbsent(t.lowercase(), t) }
        }.values.toList()
        if (mergedTags != created.tags) {
            repo.setTags(created.id, mergedTags)
        }
        onTagsSynced(mergedTags)
        if (snap.pinned) repo.togglePin(created.id)
        lastSaved = SavedContentTuple(snap.title, content, snap.category)
        onMaterialized(created, sessionKey)
        onStateUpdate(EditorSaveState.SAVED)
        onNotesChanged()
        return created.id
    }

    companion object {
        const val AUTO_SAVE_DEBOUNCE_MS = 450L
    }
}
