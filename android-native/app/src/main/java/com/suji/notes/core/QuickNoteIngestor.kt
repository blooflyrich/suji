package com.suji.notes.core

import android.content.Context
import com.suji.notes.SujiApplication
import com.suji.notes.ui.media.AnnotatorSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 悬浮速记球直通 Rust 核心入库引擎：
 * - 互斥串行队列防并发乱序；
 * - 先读取队列预览，逐条确认 `createNote` / `updateNote` 成功后才移除已处理项并清理临时媒体，防止写盘失败静默丢稿；
 * - 完整处理 `updateMode == "open"`（不写库不扰同步）、目标已被删（不建垃圾笔记）、普通笔记 HTML 严格转义；
 * - 暂存冷启动待打开笔记 ID，彻底杜绝悬浮球点“全屏编辑”冷启动丢导航竞态。
 */
object QuickNoteIngestor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private val queueJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile
    private var pendingOpenResult: QuickNoteDrainResult? = null

    fun consumePendingOpen(): QuickNoteDrainResult? {
        val current = pendingOpenResult
        pendingOpenResult = null
        return current
    }

    fun stashPendingOpen(result: QuickNoteDrainResult) {
        if (result.openNewDraft || !result.openNoteId.isNullOrBlank()) {
            pendingOpenResult = result
        }
    }

    fun drainAsync(
        context: Context,
        onDrained: ((QuickNoteDrainResult) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            val result = drainBlocking(appCtx)
            if (onDrained != null) {
                onDrained(result)
            } else if (result.openNewDraft || !result.openNoteId.isNullOrBlank()) {
                pendingOpenResult = result
            }
        }
    }

    suspend fun drainBlocking(context: Context): QuickNoteDrainResult = withContext(Dispatchers.IO) {
        drainMutex.withLock {
            val queueStore = AndroidQuickNoteQueueStore(context.applicationContext)
            val repoAdapter = SujiQuickNoteRepositoryAdapter(SujiApplication.instance.repository)
            drainWithDependencies(queueStore, repoAdapter)
        }
    }

    internal suspend fun drainWithDependencies(
        queueStore: QuickNoteQueueStore,
        repo: QuickNoteRepositoryAdapter
    ): QuickNoteDrainResult {
        val raw = queueStore.peekPendingJson()
        if (raw.isBlank() || raw == "[]") return QuickNoteDrainResult()

        val items = runCatching {
            queueJson.decodeFromString(ListSerializer(PendingQuickNoteItem.serializer()), raw)
        }.getOrElse { err ->
            return QuickNoteDrainResult(
                failedCount = 1,
                lastError = err.message ?: "暂存队列解析失败"
            )
        }
        if (items.isEmpty()) return QuickNoteDrainResult()

        val initRes = repo.ensureInitialized()
        if (initRes.isFailure) {
            return QuickNoteDrainResult(
                failedCount = items.size,
                lastError = initRes.exceptionOrNull()?.message ?: "存储核心尚未就绪"
            )
        }

        val processedIds = LinkedHashSet<String>()
        val filesToDelete = mutableListOf<String>()
        var openResult = QuickNoteDrainResult()
        var ingestedAny = false
        var processedCount = 0
        var failedCount = 0
        var missingTargetCount = 0
        var lastError: String? = null
        val stampFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        for (item in items) {
            val targetId = item.targetNoteId?.trim().orEmpty()
            val updateMode = item.updateMode?.trim().orEmpty()
            val titleRaw = item.title.trim()
            val textRaw = item.text
            val openEditor = item.openEditor

            val imagePaths = item.imagePaths.map { it.trim() }.filter { it.isNotEmpty() && File(it).exists() }
            val imageOriginals = item.imageOriginals.entries
                .mapNotNull { (k, v) ->
                    val orig = v.trim()
                    if (orig.isNotEmpty() && File(orig).isFile) k to orig else null
                }
                .toMap()
            val audioPaths = item.audioPaths.map { it.trim() }.filter { it.isNotEmpty() && File(it).exists() }

            if (targetId.isNotEmpty()) {
                val existingRes = repo.getNote(targetId)
                if (existingRes.isFailure) {
                    val errMsg = existingRes.exceptionOrNull()?.message.orEmpty()
                    if (isNoteNotFoundError(errMsg)) {
                        missingTargetCount++
                        if (item.id.isNotBlank()) processedIds.add(item.id)
                    } else {
                        failedCount++
                        lastError = errMsg.ifBlank { "读取原笔记失败" }
                    }
                    continue
                }
                val existing = existingRes.getOrThrow()

                if (updateMode == "open" && imagePaths.isEmpty() && audioPaths.isEmpty()) {
                    if (item.id.isNotBlank()) processedIds.add(item.id)
                    if (openEditor) {
                        openResult = QuickNoteDrainResult(openNoteId = existing.id, isFreshDraft = false)
                    }
                    continue
                }

                val itemTempFiles = mutableListOf<String>()
                val (savedImgs, savedAudios) = saveItemMedia(
                    repo = repo,
                    noteId = existing.id,
                    imagePaths = imagePaths,
                    imageOriginals = imageOriginals,
                    audioPaths = audioPaths,
                    tempFilesOut = itemTempFiles
                )
                val nextContent = QuickNoteContentComposer.composeUpdatedContent(
                    existing = existing,
                    updateMode = updateMode,
                    textRaw = textRaw,
                    savedImgs = savedImgs,
                    savedAudios = savedAudios,
                    preservedMediaTags = item.preservedMediaTags
                )
                val nextTitle = titleRaw.ifBlank { existing.title }
                val updateRes = repo.updateNote(
                    existing.id,
                    SaveNoteRequest(nextTitle, nextContent, existing.category, existing.kind)
                )
                if (updateRes.isSuccess) {
                    if (item.id.isNotBlank()) processedIds.add(item.id)
                    filesToDelete.addAll(itemTempFiles)
                    ingestedAny = true
                    processedCount++
                    if (openEditor) {
                        openResult = QuickNoteDrainResult(
                            openNoteId = existing.id,
                            isFreshDraft = false,
                            didIngest = true
                        )
                    }
                } else {
                    failedCount++
                    lastError = updateRes.exceptionOrNull()?.message ?: "更新原笔记失败"
                }
                continue
            }

            val isCompletelyEmpty = titleRaw.isBlank() && textRaw.isBlank() && imagePaths.isEmpty() && audioPaths.isEmpty()
            if (isCompletelyEmpty) {
                if (item.id.isNotBlank()) processedIds.add(item.id)
                if (openEditor) {
                    openResult = QuickNoteDrainResult(
                        openNoteId = null,
                        isFreshDraft = true,
                        openNewDraft = true,
                        didIngest = ingestedAny
                    )
                }
                continue
            }

            val title = when {
                titleRaw.isNotBlank() -> titleRaw
                audioPaths.isNotEmpty() && textRaw.isBlank() -> "语音速记 ${stampFmt.format(Date())}"
                imagePaths.isNotEmpty() && textRaw.isBlank() -> "灵感截屏 ${stampFmt.format(Date())}"
                else -> textRaw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(24)
                    ?: "速记 ${stampFmt.format(Date())}"
            }

            val targetKind = QuickNoteContentComposer.normalizeQuickKind(repo.getDefaultNoteKind())
            val isPlainNew = targetKind == "plain"
            val createRes = repo.createNote(
                SaveNoteRequest(
                    title = title,
                    content = QuickNoteContentComposer.composeInitialNewContent(isPlainNew, textRaw),
                    category = "",
                    kind = targetKind
                )
            )
            if (createRes.isFailure) {
                failedCount++
                lastError = createRes.exceptionOrNull()?.message ?: "创建速记失败"
                continue
            }
            val created = createRes.getOrThrow()

            var commitOk = true
            val itemTempFiles = mutableListOf<String>()
            if (imagePaths.isNotEmpty() || audioPaths.isNotEmpty()) {
                val (savedImgs, savedAudios) = saveItemMedia(
                    repo = repo,
                    noteId = created.id,
                    imagePaths = imagePaths,
                    imageOriginals = imageOriginals,
                    audioPaths = audioPaths,
                    tempFilesOut = itemTempFiles
                )
                val fullBody = QuickNoteContentComposer.composeNewContentWithMedia(
                    isPlain = created.isPlain,
                    textRaw = textRaw,
                    savedImgs = savedImgs,
                    savedAudios = savedAudios
                )
                val updateRes = repo.updateNote(
                    created.id,
                    SaveNoteRequest(title = title, content = fullBody, category = "", kind = created.kind)
                )
                if (updateRes.isFailure) {
                    commitOk = false
                    failedCount++
                    lastError = updateRes.exceptionOrNull()?.message ?: "写入速记附件失败"
                }
            }

            if (commitOk) {
                if (item.id.isNotBlank()) processedIds.add(item.id)
                filesToDelete.addAll(itemTempFiles)
                ingestedAny = true
                processedCount++
                if (openEditor) {
                    openResult = QuickNoteDrainResult(
                        openNoteId = created.id,
                        isFreshDraft = false,
                        didIngest = true
                    )
                }
            }
        }

        if (processedIds.isNotEmpty()) {
            queueStore.removeProcessed(processedIds)
        }
        for (path in filesToDelete) {
            runCatching { File(path).delete() }
        }
        if (ingestedAny) {
            repo.triggerSyncIfNeeded()
        }

        return openResult.copy(
            didIngest = ingestedAny || openResult.didIngest,
            processedCount = processedCount,
            failedCount = failedCount,
            missingTargetCount = missingTargetCount,
            lastError = lastError
        )
    }

    private suspend fun saveItemMedia(
        repo: QuickNoteRepositoryAdapter,
        noteId: String,
        imagePaths: List<String>,
        imageOriginals: Map<String, String>,
        audioPaths: List<String>,
        tempFilesOut: MutableList<String>
    ): Pair<List<String>, List<String>> {
        val savedImgs = mutableListOf<String>()
        for (path in imagePaths) {
            val saved = repo.saveImageFromPath(noteId, path).getOrNull()
            if (saved != null) {
                savedImgs.add(saved)
                backupOriginalIfPresent(repo, saved, path, imageOriginals[path])?.let {
                    tempFilesOut.add(it)
                }
                tempFilesOut.add(path)
            }
        }
        val savedAudios = mutableListOf<String>()
        for (path in audioPaths) {
            val saved = repo.saveAudioFromPath(noteId, path).getOrNull()
            if (saved != null) {
                savedAudios.add(saved)
                tempFilesOut.add(path)
            }
        }
        return savedImgs to savedAudios
    }

    private fun isNoteNotFoundError(message: String): Boolean {
        val lower = message.lowercase(Locale.ROOT)
        return lower.contains("notenotfound") || lower.contains("was not found")
    }

    private suspend fun backupOriginalIfPresent(
        repo: QuickNoteRepositoryAdapter,
        savedRef: String,
        editedPath: String,
        originalPath: String?
    ): String? {
        if (originalPath.isNullOrBlank() || originalPath == editedPath) return null
        val origFile = File(originalPath)
        if (!origFile.isFile) return null
        val bytes = runCatching { origFile.readBytes() }.getOrNull() ?: return null
        if (bytes.isNotEmpty()) {
            runCatching { repo.saveOriginalImage(AnnotatorSpec.backupKeyForImageRef(savedRef), bytes) }
        }
        return originalPath
    }

    fun quickTextToPlainHtml(text: String): String =
        QuickNoteContentComposer.quickTextToPlainHtml(text)
}
