package com.suji.notes.ui.editor

import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.theme.normalizeTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 编辑器字数统计调度器：
 * - 短文（`<= 2000` 字符）零正则同步计算；
 * - 长文（`> 2000` 字符）防抖 `250ms` 下沉至 `Dispatchers.Default`，避免每次按键阻塞主线程。
 */
internal class EditorWordCountTracker(
    private val scope: CoroutineScope,
    private val onCountUpdated: (Int) -> Unit
) {
    private var job: Job? = null

    fun schedulePlain(title: String, blocks: List<PlainBlock>) {
        var approx = title.length
        for (b in blocks) if (b is PlainBlock.Text) approx += b.text.length
        job?.cancel()
        if (approx <= ASYNC_THRESHOLD) {
            onCountUpdated(MarkdownEditHelpers.countPlainBlockWords(title, blocks))
            return
        }
        job = scope.launch {
            delay(DEBOUNCE_MS)
            onCountUpdated(withContext(Dispatchers.Default) { MarkdownEditHelpers.countPlainBlockWords(title, blocks) })
        }
    }

    fun scheduleMarkdown(title: String, markdown: String) {
        job?.cancel()
        if (title.length + markdown.length <= ASYNC_THRESHOLD) {
            onCountUpdated(MarkdownEditHelpers.countWords(title, markdown, isPlain = false))
            return
        }
        job = scope.launch {
            delay(DEBOUNCE_MS)
            onCountUpdated(withContext(Dispatchers.Default) { MarkdownEditHelpers.countWords(title, markdown, isPlain = false) })
        }
    }

    fun cancel() {
        job?.cancel()
    }

    companion object {
        private const val ASYNC_THRESHOLD = 2000
        private const val DEBOUNCE_MS = 250L
    }
}

/** 编辑器元信息与附件清理辅助操作，保持 `EditorSessionController.kt` 体量 ≤ 450 行。 */
internal object EditorSessionMetaOps {
    private val MULTI_SLASH_RE = Regex("/+")

    fun deduplicateTags(rawTags: List<String>): List<String> {
        val dedup = LinkedHashMap<String, String>()
        for (raw in rawTags) {
            val clean = normalizeTag(raw)
            if (clean.isNotEmpty()) dedup.putIfAbsent(clean.lowercase(), clean)
        }
        return dedup.values.toList()
    }

    fun cleanCategoryPath(raw: String): String =
        raw.trim().trim('/').replace(MULTI_SLASH_RE, "/")

    fun cleanUnusedImagesAsync(
        scope: CoroutineScope,
        repo: SujiRepository,
        noteId: String,
        plainSnap: List<PlainBlock>?,
        mdSnap: String,
        onToast: (String) -> Unit
    ) {
        if (noteId.isBlank()) {
            onToast("没有需要清理的图片")
            return
        }
        scope.launch {
            val contentSnapshot = if (plainSnap != null) {
                withContext(Dispatchers.Default) { PlainHtmlCodec.blocksToStoredHtml(plainSnap) }
            } else mdSnap
            repo.cleanUnusedImages(noteId, contentSnapshot)
                .onSuccess { removed ->
                    onToast(if (removed > 0) "已清理 $removed 张未使用图片" else "没有需要清理的图片")
                }
                .onFailure { onToast("清理图片失败：${it.message}") }
        }
    }
}
