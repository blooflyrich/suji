package com.suji.notes.ui.editor

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.suji.notes.core.Note
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.state.LocalSaveStamp
import com.suji.notes.ui.state.SujiRoute
import com.suji.notes.ui.state.shouldTriggerExternalReload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class MarkdownViewMode { EDIT, PREVIEW }

/**
 * 双引擎编辑器会话控制器：
 * - 以 Compose Snapshot 同步态托管 `title` / `markdownValue` / `plainBlocks`，保障 0 帧输入法延迟与完整 IME `composition`；
 * - `canUndo`/`canRedo` 仅布尔翻转时更新，`wordCount` 由 `EditorWordCountTracker` 零正则/长文防抖异步计算；
 * - 记录 `lastLocalSaveStamp` 过滤自身自动保存回流，避免自我热重载同时保留远端热同步（铁律 #37）。
 */
@Stable
class EditorSessionController(
    private val route: SujiRoute.Editor,
    initialMeta: NoteMetadata?,
    private val defaultViewMode: String,
    private val freshDraftNoteId: String?,
    private val repo: SujiRepository,
    private val persistScope: CoroutineScope,
    private val onBindMaterializedId: (String, Long) -> Unit,
    private val onNotesChanged: () -> Unit,
    private val onNotePatched: (Note, List<PlainBlock>?) -> Unit,
    private val onRequestSetPrivacy: (noteId: String, nextPrivacy: String) -> Unit,
    private val onToast: (String) -> Unit
) {
    var isLoading by mutableStateOf(!route.isUnsavedDraft); private set
    var noteId by mutableStateOf(route.noteId); private set
    var isPlain by mutableStateOf(initialMeta?.isPlain ?: (route.draftKind == "plain")); private set
    var title by mutableStateOf(initialMeta?.title.orEmpty()); private set
    var category by mutableStateOf(initialMeta?.category ?: route.draftCategory); private set
    var updatedAt by mutableStateOf(initialMeta?.updatedAt.orEmpty()); private set
    var pinned by mutableStateOf(initialMeta?.pinned ?: false); private set
    var tags by mutableStateOf<List<String>>(initialMeta?.tags ?: emptyList()); private set
    var privacy by mutableStateOf(initialMeta?.privacy ?: if (route.draftInVault) "vault" else ""); private set
    var markdownMode by mutableStateOf(
        if (route.isUnsavedDraft || defaultViewMode == "edit" || route.noteId == freshDraftNoteId) {
            MarkdownViewMode.EDIT
        } else MarkdownViewMode.PREVIEW
    ); private set
    var markdownValue by mutableStateOf(TextFieldValue("")); private set
    var plainBlocks by mutableStateOf<List<PlainBlock>>(listOf(PlainBlock.Text())); private set
    /** 仅在块增删/拆合/加载/撤销重做/外部热刷时自增，纯打字不触发 `retainAll` 同步。 */
    var plainStructureRevision by mutableIntStateOf(0); private set
    var saveState by mutableStateOf(EditorSaveState.SAVED); private set
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set
    var wordCount by mutableIntStateOf(initialMeta?.wordCount ?: 0); private set
    var focusAtEndSignal by mutableIntStateOf(0); private set
    var previewFocusRequest by mutableStateOf<PreviewFocusRequest?>(null); private set
    internal var preparsedPreview by mutableStateOf<PreparsedMarkdownBlocks?>(null); private set
    var focusPlainBlockRequest by mutableStateOf<Pair<String, Int>?>(null); private set
    var activePlainBlockId by mutableStateOf<String?>(plainBlocks.firstOrNull()?.id); private set
    var activePlainSelection by mutableStateOf(TextRange.Zero); private set
    var noteNotFound by mutableStateOf(false); private set

    private val mdHistory = MarkdownTextHistory()
    private val plainHistory = PlainBlockHistory()
    private val wordCounter = EditorWordCountTracker(persistScope) { wordCount = it }
    private var previewFocusSeq = 0
    private var lastSyncedMeta: NoteMetadata? = initialMeta
    private var lastLocalSaveStamp: LocalSaveStamp? = null
    private var activeComposingPlainBlockId: String? = null

    private val persistence = EditorDraftPersistence(
        sessionKey = route.sessionKey, freshDraftNoteId = freshDraftNoteId, repo = repo, scope = persistScope,
        readSnapshot = {
            EditorDraftSnapshot(
                noteId = noteId, title = title,
                markdownText = if (isPlain) "" else markdownValue.text,
                plainBlocks = if (isPlain) plainBlocks else null,
                category = category, kind = if (isPlain) "plain" else "markdown",
                tags = tags, pinned = pinned, privacy = privacy
            )
        },
        onStateUpdate = { saveState = it },
        onMaterialized = { created, key ->
            noteId = created.id; updatedAt = created.updatedAt
            lastLocalSaveStamp = LocalSaveStamp(created.updatedAt, created.wordCount)
            onBindMaterializedId(created.id, key)
        },
        onLocalSaved = { updated, blocks ->
            updatedAt = updated.updatedAt
            if (tags != updated.tags) tags = updated.tags
            lastLocalSaveStamp = LocalSaveStamp(updated.updatedAt, updated.wordCount)
            onNotePatched(updated, blocks)
        },
        onTagsSynced = { nextTags -> if (tags != nextTags) tags = nextTags },
        onNotesChanged = onNotesChanged, onToast = onToast
    )

    val currentContent: String
        get() = if (isPlain) PlainHtmlCodec.blocksToStoredHtml(plainBlocks) else markdownValue.text

    private fun refreshHistoryFlags() {
        val nextUndo = if (isPlain) plainHistory.canUndo else mdHistory.canUndo
        val nextRedo = if (isPlain) plainHistory.canRedo else mdHistory.canRedo
        if (canUndo != nextUndo) canUndo = nextUndo
        if (canRedo != nextRedo) canRedo = nextRedo
    }

    private fun hasActiveComposition(targetIsPlain: Boolean): Boolean =
        if (targetIsPlain) activeComposingPlainBlockId != null
        else markdownMode == MarkdownViewMode.EDIT && markdownValue.composition != null

    private fun scheduleWordCountRefresh() {
        if (isPlain) wordCounter.schedulePlain(title, plainBlocks)
        else wordCounter.scheduleMarkdown(title, markdownValue.text)
    }

    fun loadInitial(renderHtmlMarkdown: Boolean = false) {
        if (route.isUnsavedDraft) {
            isLoading = false; markdownMode = MarkdownViewMode.EDIT; wordCount = 0; focusAtEndSignal++
            return
        }
        persistScope.launch {
            val loaded = repo.getNote(route.noteId).getOrNull()
            if (loaded == null) { isLoading = false; noteNotFound = true; return@launch }
            val prepared = persistence.prepareLoadedNote(loaded, renderHtmlMarkdown)
            applyLoadedState(loaded, prepared, isExternalReload = false)
            if (!loaded.isPlain) {
                val blankNote = loaded.title.isBlank() && loaded.content.isBlank()
                markdownMode = if (blankNote || defaultViewMode == "edit" || loaded.id == freshDraftNoteId) {
                    MarkdownViewMode.EDIT
                } else MarkdownViewMode.PREVIEW
            }
            persistence.seedSavedBaseline(loaded.title, loaded.content, loaded.category)
            saveState = EditorSaveState.SAVED; refreshHistoryFlags(); isLoading = false
        }
    }

    private fun applyLoadedState(loaded: Note, prepared: PreparedLoadedNote, isExternalReload: Boolean) {
        noteId = loaded.id; isPlain = loaded.isPlain; title = loaded.title; category = loaded.category
        updatedAt = loaded.updatedAt; pinned = loaded.pinned; tags = loaded.tags; privacy = loaded.privacy
        wordCount = prepared.wordCount
        if (!isExternalReload) lastLocalSaveStamp = null
        if (prepared.plainBlocks != null) {
            plainBlocks = prepared.plainBlocks; activeComposingPlainBlockId = null; plainStructureRevision++
            if (!isExternalReload) {
                activePlainBlockId = prepared.plainBlocks.firstOrNull { it is PlainBlock.Text }?.id; plainHistory.clear()
            } else if (prepared.plainBlocks.none { it.id == activePlainBlockId }) {
                activePlainBlockId = prepared.plainBlocks.firstOrNull { it is PlainBlock.Text }?.id
            }
        } else {
            preparsedPreview = prepared.preparsedMarkdown
            if (!isExternalReload) {
                markdownValue = TextFieldValue(loaded.content, TextRange(loaded.content.length)); mdHistory.reset()
            } else {
                val s = markdownValue.selection.start.coerceIn(0, loaded.content.length)
                val e = markdownValue.selection.end.coerceIn(0, loaded.content.length)
                markdownValue = TextFieldValue(loaded.content, TextRange(s, e))
            }
        }
    }

    fun syncExternalMetadata(meta: NoteMetadata?, renderHtmlMarkdown: Boolean = false) {
        if (meta == null || meta.id != noteId) return
        val prevMeta = lastSyncedMeta
        lastSyncedMeta = meta
        if (privacy != meta.privacy) privacy = meta.privacy
        if (pinned != meta.pinned) pinned = meta.pinned
        if (saveState == EditorSaveState.SAVED) {
            if (category != meta.category) category = meta.category
            if (tags != meta.tags) tags = meta.tags
        }
        if (isLoading || saveState != EditorSaveState.SAVED) return
        if (!shouldTriggerExternalReload(meta, prevMeta, updatedAt, title, lastLocalSaveStamp)) return
        persistence.scheduleExternalReload(
            targetNoteId = meta.id,
            renderHtmlMarkdown = renderHtmlMarkdown,
            shouldSkip = { loaded ->
                if (loaded.id != noteId || saveState != EditorSaveState.SAVED || hasActiveComposition(loaded.isPlain)) true
                else {
                    val localContent = if (isPlain) {
                        val snapBlocks = plainBlocks
                        withContext(Dispatchers.Default) { PlainHtmlCodec.blocksToStoredHtml(snapBlocks) }
                    } else markdownValue.text
                    if (loaded.title == title && loaded.content == localContent && loaded.isPlain == isPlain) {
                        updatedAt = loaded.updatedAt; tags = loaded.tags; category = loaded.category; true
                    } else false
                }
            },
            onPrepared = { prepared ->
                val loaded = prepared.note
                if (loaded.id != noteId || saveState != EditorSaveState.SAVED || hasActiveComposition(loaded.isPlain)) return@scheduleExternalReload
                lastLocalSaveStamp = null
                applyLoadedState(loaded, prepared, isExternalReload = true)
                persistence.seedSavedBaseline(loaded.title, loaded.content, loaded.category)
            }
        )
    }

    fun onTitleChange(next: String) {
        val cleaned = next.replace("\n", " ")
        if (cleaned == title) return
        title = cleaned; scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
    }

    fun onMarkdownChange(next: TextFieldValue, forceSnapshot: Boolean = false) {
        val prev = markdownValue
        if (prev.text != next.text) {
            mdHistory.recordBeforeChange(prev, next, forceSnapshot = forceSnapshot)
            refreshHistoryFlags(); markdownValue = next
            scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
        } else {
            markdownValue = next
        }
    }

    fun applyMarkdownFormat(action: MarkdownFormatAction) =
        onMarkdownChange(MarkdownEditHelpers.applyFormat(markdownValue, action), forceSnapshot = true)

    fun replaceMarkdownSlash(trigger: SlashTrigger, commandId: String) =
        onMarkdownChange(MarkdownEditHelpers.applyMarkdownSlashSnippet(markdownValue, trigger, commandId), forceSnapshot = true)

    fun stripMarkdownSlash(trigger: SlashTrigger) =
        onMarkdownChange(MarkdownEditHelpers.replaceSlashRange(markdownValue, trigger, ""), forceSnapshot = true)

    fun onPreviewContentMutated(nextMarkdown: String) {
        if (nextMarkdown == markdownValue.text) return
        val next = TextFieldValue(nextMarkdown, TextRange(nextMarkdown.length))
        mdHistory.recordBeforeChange(markdownValue, next, forceSnapshot = true)
        refreshHistoryFlags(); markdownValue = next
        scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
    }

    fun switchMarkdownMode(mode: MarkdownViewMode, focusAtEnd: Boolean = false) {
        if (isPlain) return
        if (mode == MarkdownViewMode.PREVIEW && markdownMode == MarkdownViewMode.EDIT) {
            previewFocusRequest = PreviewFocusRequest(++previewFocusSeq, markdownValue.selection.end.coerceIn(0, markdownValue.text.length))
            persistence.saveNow(manual = false)
        } else if (mode == MarkdownViewMode.EDIT) {
            previewFocusRequest = null
        }
        markdownMode = mode
        if (mode == MarkdownViewMode.EDIT && focusAtEnd) {
            markdownValue = markdownValue.copy(selection = TextRange(markdownValue.text.length), composition = null)
            focusAtEndSignal++
        }
    }

    fun consumePreviewFocusRequest(signal: Int) { if (previewFocusRequest?.signal == signal) previewFocusRequest = null }

    /** 结构性变更（拆块/合并/增删/格式/外链/清斜杠）：递增 `plainStructureRevision` 触发状态池同步。 */
    fun updatePlainBlocks(next: List<PlainBlock>, recordUndo: Boolean = true) {
        val safe = next.ifEmpty { listOf(PlainBlock.Text()) }
        if (safe === plainBlocks || safe == plainBlocks) return
        if (recordUndo) { plainHistory.pushSnapshot(plainBlocks, forceSnapshot = true); refreshHistoryFlags() }
        plainBlocks = safe; plainStructureRevision++
        scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
    }

    /** 单文本块纯打字热路径：不递增 `plainStructureRevision`，支持同块 600ms 撤销合批。 */
    fun updatePlainTextBlock(blockId: String, nextText: String, nextSpans: List<InlineSpan>, recordUndo: Boolean, lengthDelta: Int) {
        val cur = plainBlocks
        val idx = cur.indexOfFirst { it.id == blockId }
        val prev = cur.getOrNull(idx) as? PlainBlock.Text ?: return
        if (prev.text == nextText && prev.spans === nextSpans) return
        if (recordUndo) { plainHistory.pushSnapshot(cur, editedBlockId = blockId, lengthDelta = lengthDelta); refreshHistoryFlags() }
        plainBlocks = ArrayList<PlainBlock>(cur.size).apply { addAll(cur); this[idx] = prev.copy(text = nextText, spans = nextSpans) }
        scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
    }

    fun onPlainCompositionChanged(blockId: String, composing: Boolean) {
        activeComposingPlainBlockId = when {
            composing -> blockId
            activeComposingPlainBlockId == blockId -> null
            else -> activeComposingPlainBlockId
        }
    }

    fun onActivePlainBlockFocus(blockId: String, selection: TextRange) {
        if (activePlainBlockId != blockId) activePlainBlockId = blockId
        if (activePlainSelection != selection) activePlainSelection = selection
    }

    fun clearPlainFocusRequest() { focusPlainBlockRequest = null }

    fun requestPlainFocus(blockId: String, cursor: Int) {
        val safe = cursor.coerceAtLeast(0)
        activePlainBlockId = blockId; activePlainSelection = TextRange(safe); focusPlainBlockRequest = blockId to safe
    }

    fun applyPlainBlockKind(kind: TextBlockKind) {
        val targetId = activePlainBlockId ?: plainBlocks.firstOrNull { it is PlainBlock.Text }?.id ?: return
        val idx = plainBlocks.indexOfFirst { it.id == targetId }
        val cur = plainBlocks.getOrNull(idx) as? PlainBlock.Text ?: return
        val nextKind = if (cur.kind == kind && kind != TextBlockKind.PARAGRAPH) TextBlockKind.PARAGRAPH else kind
        updatePlainBlocks(plainBlocks.toMutableList().apply { this[idx] = cur.copy(kind = nextKind) })
    }

    fun togglePlainInlineFormat(format: InlineFormat) {
        val idx = plainBlocks.indexOfFirst { it.id == activePlainBlockId }
        val cur = plainBlocks.getOrNull(idx) as? PlainBlock.Text ?: return
        val start = activePlainSelection.min.coerceIn(0, cur.text.length)
        val end = activePlainSelection.max.coerceIn(0, cur.text.length)
        if (end <= start) { onToast("请先选中文字再应用样式"); return }
        updatePlainBlocks(plainBlocks.toMutableList().apply { this[idx] = cur.copy(spans = PlainHtmlCodec.toggleSpanFormat(cur.spans, start, end, format)) })
    }

    fun applyPlainLink(rawUrl: String, label: String) {
        val targetId = activePlainBlockId ?: plainBlocks.firstOrNull { it is PlainBlock.Text }?.id ?: return
        val idx = plainBlocks.indexOfFirst { it.id == targetId }
        val cur = plainBlocks.getOrNull(idx) as? PlainBlock.Text ?: return
        val (nextBlock, nextCursor) = PlainBlockOps.applyLinkSpan(cur, activePlainSelection.min, activePlainSelection.max, rawUrl, label)
        if (nextBlock == cur) { onToast("请输入有效的 http(s):// 链接"); return }
        updatePlainBlocks(plainBlocks.toMutableList().apply { this[idx] = nextBlock })
        requestPlainFocus(nextBlock.id, nextCursor)
    }

    fun insertPlainDivider() {
        val (updated, focusId) = PlainBlockOps.insertBlockAfter(plainBlocks, activePlainBlockId, PlainBlock.Divider())
        updatePlainBlocks(updated); requestPlainFocus(focusId, 0)
    }

    fun undo() {
        if (isPlain) plainHistory.undo(plainBlocks)?.let { applyPlainHistoryRestore(it) }
        else mdHistory.undo(markdownValue)?.let { markdownValue = it; refreshHistoryFlags(); scheduleWordCountRefresh(); persistence.scheduleDebouncedSave() }
    }

    fun redo() {
        if (isPlain) plainHistory.redo(plainBlocks)?.let { applyPlainHistoryRestore(it) }
        else mdHistory.redo(markdownValue)?.let { markdownValue = it; refreshHistoryFlags(); scheduleWordCountRefresh(); persistence.scheduleDebouncedSave() }
    }

    private fun applyPlainHistoryRestore(blocks: List<PlainBlock>) {
        plainBlocks = blocks; activeComposingPlainBlockId = null; plainStructureRevision++
        refreshHistoryFlags(); scheduleWordCountRefresh(); persistence.scheduleDebouncedSave()
    }

    fun updateTags(rawTags: List<String>) {
        val next = EditorSessionMetaOps.deduplicateTags(rawTags)
        tags = next
        persistScope.launch {
            val id = persistence.ensureMaterialized() ?: return@launch
            repo.setTags(id, next).onSuccess { onNotesChanged() }.onFailure { onToast("更新印签失败：${it.message}") }
        }
    }

    fun togglePin() {
        val optimistic = !pinned; pinned = optimistic
        persistScope.launch {
            val id = persistence.ensureMaterialized() ?: return@launch
            repo.togglePin(id)
                .onSuccess { pinned = it.pinned; onNotesChanged() }
                .onFailure { pinned = !optimistic; onToast("置顶失败：${it.message}") }
        }
    }

    fun moveCategory(nextCategory: String) {
        val clean = EditorSessionMetaOps.cleanCategoryPath(nextCategory)
        category = clean
        if (noteId.isBlank()) return
        persistScope.launch {
            persistence.withLock {
                repo.moveNoteCategory(noteId, clean)
                    .onSuccess { persistence.updateSavedCategory(clean); onNotesChanged(); onToast(if (clean.isEmpty()) "已移至未分类" else "已移至「$clean」") }
                    .onFailure { onToast("移动分类失败：${it.message}") }
            }
        }
    }

    fun requestPrivacyChange(nextPrivacy: String) {
        persistScope.launch {
            val id = persistence.ensureMaterialized() ?: return@launch
            if (nextPrivacy != "vault") privacy = nextPrivacy
            onRequestSetPrivacy(id, nextPrivacy)
        }
    }

    fun insertImageBytes(extension: String, bytes: ByteArray) {
        persistScope.launch {
            val id = persistence.ensureMaterialized() ?: return@launch
            repo.saveImageBytes(id, extension, bytes).onSuccess { relPath ->
                EditorImageAspectCache.warmFile(repo.resolveMediaFile(relPath))
                if (isPlain) {
                    val (updated, focusId) = PlainBlockOps.insertBlockAfter(plainBlocks, activePlainBlockId, PlainBlock.Image(src = relPath))
                    updatePlainBlocks(updated); requestPlainFocus(focusId, 0)
                } else onMarkdownChange(MarkdownEditHelpers.insertImageMarkdown(markdownValue, relPath), forceSnapshot = true)
                persistence.saveNow(manual = false)
            }.onFailure { onToast("插入图片失败：${it.message}") }
        }
    }

    suspend fun insertAudioFromTempFile(tempFile: File, appendedToast: String, failedToast: String, appendAtEnd: Boolean = false) {
        val id = persistence.ensureMaterialized() ?: return
        repo.saveAudioFromPath(id, tempFile.absolutePath).onSuccess { relPath ->
            if (isPlain) {
                val (updated, focusId) = PlainBlockOps.insertBlockAfter(plainBlocks, activePlainBlockId, PlainBlock.Audio(src = relPath))
                updatePlainBlocks(updated); requestPlainFocus(focusId, 0)
            } else onMarkdownChange(MarkdownEditHelpers.insertAudioMarkdown(markdownValue, relPath, appendAtEnd), forceSnapshot = true)
            persistence.saveNow(manual = false); onToast(appendedToast)
        }.onFailure { onToast("$failedToast：${it.message.orEmpty()}") }
    }

    fun replaceImageReference(oldRef: String, newRef: String) {
        if (oldRef.isBlank() || newRef.isBlank() || oldRef == newRef) return
        if (isPlain) {
            var changed = false
            val updated = plainBlocks.map { blk -> if (blk is PlainBlock.Image && blk.src == oldRef) { changed = true; blk.copy(src = newRef) } else blk }
            if (changed) { updatePlainBlocks(updated); persistence.saveNow(manual = false) }
        } else if (markdownValue.text.contains(oldRef)) {
            val nextText = markdownValue.text.replace(oldRef, newRef)
            onMarkdownChange(TextFieldValue(nextText, TextRange(markdownValue.selection.max.coerceIn(0, nextText.length))), forceSnapshot = true)
            persistence.saveNow(manual = false)
        }
    }

    fun cleanUnusedImages() = EditorSessionMetaOps.cleanUnusedImagesAsync(
        persistScope, repo, noteId, if (isPlain) plainBlocks else null, if (isPlain) "" else markdownValue.text, onToast
    )

    fun setSwipeTransitionActive(active: Boolean) = persistence.setAutoSavePaused(active)
    fun saveNowAsync(manual: Boolean = true) = persistence.saveNow(manual)
    fun flushOnPause() = persistence.flushOnPause()
    fun flushBeforeExit() { wordCounter.cancel(); persistence.flushBeforeExit() }
    fun markDeletedSkipFlush() { wordCounter.cancel(); persistence.cancelPendingAndSkipFlush() }

    suspend fun restoreSnapshot(snapshotId: String, renderHtmlMarkdown: Boolean): Result<Note> = persistence.withLock {
        val id = noteId
        if (id.isBlank()) return@withLock Result.failure(IllegalStateException("note not saved"))
        persistence.flushDirtyUnlocked()
        val restored = repo.restoreSnapshot(id, snapshotId, suppressBroadcast = true).getOrElse { return@withLock Result.failure(it) }
        val prepared = persistence.prepareLoadedNote(restored, renderHtmlMarkdown)
        applyLoadedState(restored, prepared, isExternalReload = false)
        lastLocalSaveStamp = LocalSaveStamp(restored.updatedAt, prepared.wordCount)
        persistence.resetBaselineForRestore(restored.title, restored.content, restored.category)
        refreshHistoryFlags(); onNotePatched(restored, prepared.plainBlocks); onNotesChanged()
        Result.success(restored)
    }
}
