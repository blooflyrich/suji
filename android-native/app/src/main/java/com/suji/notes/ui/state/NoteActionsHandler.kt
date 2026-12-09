package com.suji.notes.ui.state

import com.suji.notes.core.Note
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.QuickNoteContentComposer
import com.suji.notes.core.SaveNoteRequest
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.home.TagOrganizerEngine
import com.suji.notes.ui.theme.normalizeTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 笔记与分类写操作处理器（从 AppSessionViewModel 剥离，确保单文件体量可控且错误统一 Toast）。
 */
class NoteActionsHandler(
    private val scope: CoroutineScope,
    private val repo: SujiRepository,
    private val onReloadNotes: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onActionToast: (message: String, actionLabel: String, durationMs: Long, onAction: () -> Unit) -> Unit =
        { msg, _, _, _ -> onToast(msg) }
) {

    fun createNote(
        kind: String,
        category: String,
        inVault: Boolean,
        onCreated: (Note) -> Unit
    ) {
        val cleanCategory = if (category == HomeFilterEngine.UNCATEGORIZED_KEY) "" else category.trim()
        scope.launch {
            repo.createNote(
                SaveNoteRequest(
                    title = "",
                    content = "",
                    category = cleanCategory,
                    kind = if (kind == "plain") "plain" else "markdown"
                )
            ).onSuccess { created ->
                if (inVault) {
                    repo.setPrivacy(created.id, "vault")
                }
                onReloadNotes()
                onCreated(if (inVault) created.copy(privacy = "vault") else created)
            }.onFailure { err ->
                onToast("新建笔记失败：${err.message}")
            }
        }
    }

    /**
     * 首页长按 `+` 闪念速记直存（复用 `QuickNoteContentComposer` 与 `suji-core` `#标签` 自动解析）：
     * 暗匣态严格执行「空壳建档 → 立即上锁 → 写回正文并触发标签抽取」防止公开主页短暂泄露。
     */
    fun createQuickThought(
        rawText: String,
        defaultNoteKind: String,
        category: String,
        inVault: Boolean,
        savedToast: String,
        savedVaultToast: String,
        failedToastTemplate: (String) -> String,
        onCommitted: () -> Unit = {}
    ) {
        val payload = QuickNoteContentComposer.composeQuickThought(rawText, defaultNoteKind) ?: return
        val cleanCategory = if (inVault || category == HomeFilterEngine.UNCATEGORIZED_KEY) "" else category.trim()
        scope.launch {
            if (inVault) {
                val created = repo.createNote(
                    SaveNoteRequest(title = "", content = "", category = "", kind = payload.kind)
                ).getOrElse { err ->
                    onToast(failedToastTemplate(err.message.orEmpty()))
                    return@launch
                }
                repo.setPrivacy(created.id, "vault").onFailure { err ->
                    repo.softDeleteNote(created.id)
                    repo.purgeNote(created.id)
                    onToast(failedToastTemplate(err.message.orEmpty()))
                    return@launch
                }
                repo.updateNote(
                    created.id,
                    SaveNoteRequest(title = payload.title, content = payload.content, category = "", kind = payload.kind)
                ).onSuccess {
                    onReloadNotes()
                    onToast(savedVaultToast)
                    onCommitted()
                }.onFailure { err ->
                    repo.softDeleteNote(created.id)
                    repo.purgeNote(created.id)
                    onToast(failedToastTemplate(err.message.orEmpty()))
                }
            } else {
                repo.createNote(
                    SaveNoteRequest(
                        title = payload.title,
                        content = payload.content,
                        category = cleanCategory,
                        kind = payload.kind
                    )
                ).onSuccess {
                    onReloadNotes()
                    onToast(savedToast)
                    onCommitted()
                }.onFailure { err ->
                    onToast(failedToastTemplate(err.message.orEmpty()))
                }
            }
        }
    }

    /**
     * 1:1 v3.2.2：误点新建空白草稿若未输入任何标题/正文/标签/置顶/隐私，退出时静默彻底清除（不留空白垃圾也不进回收站）。
     */
    fun discardFreshDraftIfEmpty(noteId: String) {
        scope.launch {
            val note = repo.getNote(noteId).getOrNull() ?: return@launch
            val strippedBody = note.content
                .replace(Regex("<[^>]+>"), "")
                .replace("&nbsp;", "")
                .trim()
            val isUntouchedEmpty = note.title.isBlank() &&
                strippedBody.isBlank() &&
                !note.content.contains("<img", ignoreCase = true) &&
                !note.content.contains("<audio", ignoreCase = true) &&
                !note.content.contains("![") &&
                note.tags.isEmpty() &&
                !note.pinned &&
                note.privacy.isBlank()
            if (isUntouchedEmpty) {
                repo.softDeleteNote(noteId)
                repo.purgeNote(noteId)
                onReloadNotes()
            }
        }
    }

    fun togglePin(noteId: String) {
        scope.launch {
            repo.togglePin(noteId)
                .onSuccess { onReloadNotes() }
                .onFailure { onToast("置顶操作失败：${it.message}") }
        }
    }

    fun setTags(noteId: String, rawTags: List<String>) {
        val cleaned = LinkedHashMap<String, String>()
        for (raw in rawTags) {
            val norm = normalizeTag(raw)
            if (norm.isNotEmpty()) {
                cleaned.putIfAbsent(norm.lowercase(), norm)
            }
        }
        scope.launch {
            repo.setTags(noteId, cleaned.values.toList())
                .onSuccess { onReloadNotes() }
                .onFailure { onToast("更新印签失败：${it.message}") }
        }
    }

    fun togglePinTag(
        tag: String,
        currentPinned: List<String>,
        vaultOnly: Boolean,
        pinnedToast: String,
        unpinnedToast: String,
        onApplied: (List<String>) -> Unit
    ) {
        val wasPinned = currentPinned.any { it.equals(tag, ignoreCase = true) }
        val next = TagOrganizerEngine.togglePinnedTagList(currentPinned, tag)
        onApplied(next)
        scope.launch {
            repo.setPinnedTags(next, vaultOnly)
                .onSuccess { persisted ->
                    onApplied(persisted)
                    onToast(if (wasPinned) unpinnedToast else pinnedToast)
                }
                .onFailure { err ->
                    onApplied(currentPinned)
                    onToast("印签操作失败：${err.message}")
                }
        }
    }

    fun movePinnedTag(
        tag: String,
        delta: Int,
        currentPinned: List<String>,
        vaultOnly: Boolean,
        onApplied: (List<String>) -> Unit
    ) {
        val next = TagOrganizerEngine.movePinnedTag(currentPinned, tag, delta)
        if (next == currentPinned) return
        onApplied(next)
        scope.launch {
            repo.setPinnedTags(next, vaultOnly)
                .onSuccess(onApplied)
                .onFailure { err ->
                    onApplied(currentPinned)
                    onToast("印签操作失败：${err.message}")
                }
        }
    }

    fun renameGlobalTag(
        oldTag: String,
        newTag: String,
        includeChildren: Boolean,
        vaultOnly: Boolean,
        isMerge: Boolean,
        onApplied: (pinnedTags: List<String>, affectedNotes: Int, isMerge: Boolean) -> Unit
    ) {
        scope.launch {
            repo.renameTag(oldTag, newTag, includeChildren, vaultOnly)
                .onSuccess { res ->
                    onApplied(res.pinnedTags, res.affectedNotes, isMerge)
                    onReloadNotes()
                }
                .onFailure { err -> onToast("印签操作失败：${err.message}") }
        }
    }

    fun deleteGlobalTag(
        tag: String,
        includeChildren: Boolean,
        vaultOnly: Boolean,
        onApplied: (pinnedTags: List<String>, affectedNotes: Int) -> Unit
    ) {
        scope.launch {
            repo.deleteTag(tag, includeChildren, vaultOnly)
                .onSuccess { res ->
                    onApplied(res.pinnedTags, res.affectedNotes)
                    onReloadNotes()
                }
                .onFailure { err -> onToast("印签操作失败：${err.message}") }
        }
    }

    fun moveNoteCategory(noteId: String, category: String) {
        val clean = category.trim().trim('/').replace(Regex("/+"), "/")
        scope.launch {
            repo.moveNoteCategory(noteId, clean)
                .onSuccess {
                    onReloadNotes()
                    onToast(if (clean.isEmpty()) "已移至未分类" else "已移至「$clean」")
                }
                .onFailure { onToast("移动分类失败：${it.message}") }
        }
    }

    fun setPrivacy(noteId: String, privacy: String, customToast: String? = null) {
        scope.launch {
            repo.setPrivacy(noteId, privacy)
                .onSuccess {
                    onReloadNotes()
                    val msg = customToast ?: when (privacy) {
                        "masked" -> "已开启防窥隐藏"
                        "vault" -> "已移入私密暗匣"
                        else -> "已恢复常规显示"
                    }
                    onToast(msg)
                }
                .onFailure { onToast("设置隐私状态失败：${it.message}") }
        }
    }

    fun softDeleteNote(noteId: String) {
        scope.launch {
            repo.softDeleteNote(noteId)
                .onSuccess {
                    onReloadNotes()
                    onActionToast("已移入回收站", "撤销", 3500L) { restoreNote(noteId) }
                }
                .onFailure { onToast("移入回收站失败：${it.message}") }
        }
    }

    fun restoreNote(noteId: String) {
        scope.launch {
            repo.restoreNote(noteId)
                .onSuccess {
                    onReloadNotes()
                    onToast("已恢复笔记")
                }
                .onFailure { onToast("恢复失败：${it.message}") }
        }
    }

    fun createCategory(rawPath: String, onSuccess: ((String) -> Unit)? = null) {
        val clean = rawPath.trim().trim('/').replace(Regex("/+"), "/")
        if (clean.isEmpty()) return
        scope.launch {
            repo.createCategory(clean)
                .onSuccess {
                    onReloadNotes()
                    onToast("已新建分类「$clean」")
                    onSuccess?.invoke(clean)
                }
                .onFailure { onToast("新建分类失败：${it.message}") }
        }
    }

    fun renameCategory(oldPath: String, newPath: String, onRenamed: (String, String) -> Unit) {
        val cleanNew = newPath.trim().trim('/').replace(Regex("/+"), "/")
        if (cleanNew.isEmpty() || cleanNew == oldPath) return
        scope.launch {
            repo.renameCategory(oldPath, cleanNew)
                .onSuccess {
                    onRenamed(oldPath, cleanNew)
                    onReloadNotes()
                    onToast("分类已重命名为「$cleanNew」")
                }
                .onFailure { onToast("重命名失败：${it.message}") }
        }
    }

    fun deleteCategory(path: String, onDeleted: (String) -> Unit) {
        scope.launch {
            repo.deleteCategory(path)
                .onSuccess {
                    onDeleted(path)
                    onReloadNotes()
                    onToast("已删除分类「$path」")
                }
                .onFailure { onToast("删除分类失败：${it.message}") }
        }
    }

    fun importMarkdown(tempFilePath: String, category: String, onImported: (Note) -> Unit) {
        val cleanCat = if (category == HomeFilterEngine.UNCATEGORIZED_KEY) "" else category.trim()
        scope.launch {
            repo.importMarkdown(tempFilePath, cleanCat)
                .onSuccess { note ->
                    onReloadNotes()
                    onToast("已导入「${note.title.ifBlank { "Markdown 笔记" }}」")
                    onImported(note)
                }
                .onFailure { onToast("导入失败：${it.message}") }
        }
    }

    fun exportMarkdown(note: NoteMetadata, destPath: String, onExported: (String) -> Unit) {
        scope.launch {
            repo.exportMarkdown(note.id, destPath)
                .onSuccess { onExported(destPath) }
                .onFailure { onToast("导出失败：${it.message}") }
        }
    }
}
