package com.suji.notes.ui.state

import com.suji.notes.core.ListLayoutMode
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.NoteSearchHit
import com.suji.notes.ui.home.TagOrganizerEngine
import com.suji.notes.ui.theme.normalizeTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * 主页筛选条件（仅在用户主动切换分类/标签/搜索/布局时变更，不与 Toast、同步灯等无关状态耦合）。
 */
data class HomeFilterQuery(
    val selectedCategory: String = "",
    val selectedTags: Set<String> = emptySet(),
    val tagMultiSelect: Boolean = false,
    val searchQuery: String = "",
    val searchHits: Map<String, NoteSearchHit> = emptyMap(),
    val listLayout: ListLayoutMode = ListLayoutMode.WATERFALL
)

/**
 * 经 `StateFlow.combine` 真正缓存（Memoized）的主页派生视图数据：
 * 只有当原始笔记列表、暗匣状态或筛选条件发生变化时才重新过滤排序，彻底杜绝 Toast/侧滑帧触发全库重算。
 */
data class HomeDerivedData(
    val scopedNotes: List<NoteMetadata> = emptyList(),
    val notesBeforeTagFilter: List<NoteMetadata> = emptyList(),
    val visibleNotes: List<NoteMetadata> = emptyList(),
    val scopedTags: List<Pair<String, Int>> = emptyList(),
    val ribbonTags: List<Pair<String, Int>> = emptyList(),
    val pinnedTags: List<String> = emptyList(),
    val allNotebookTags: List<Pair<String, Int>> = emptyList()
)

/**
 * 纯函数过滤排序引擎（可直接跑 JVM 单测锁死防窥隐私与多词搜索契约）。
 */
object HomeFilterEngine {
    const val UNCATEGORIZED_KEY = "__uncategorized__"
    private val WS_RE = Regex("""\s+""")

    fun collectNormalizedTagStats(list: List<NoteMetadata>): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (note in list) {
            val seenInNote = HashSet<String>()
            for (raw in note.tags) {
                val clean = normalizeTag(raw)
                if (clean.isEmpty()) continue
                val key = clean.lowercase()
                if (!seenInNote.add(key)) continue
                val prev = counts[key]
                counts[key] = if (prev == null) clean to 1 else prev.first to (prev.second + 1)
            }
        }
        return counts.values.sortedWith(
            compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() }
        )
    }

    fun compute(
        allNotes: List<NoteMetadata>,
        inVaultView: Boolean,
        vaultUnlocked: Boolean,
        filter: HomeFilterQuery,
        pinnedTags: List<String> = emptyList()
    ): HomeDerivedData {
        val scopedNotes = if (inVaultView && vaultUnlocked) {
            allNotes.filter { it.isVault }
        } else {
            allNotes.filter { !it.isVault }
        }

        val q = filter.searchQuery.trim()
        val afterSearch = if (q.isEmpty()) {
            scopedNotes
        } else {
            val terms = q.lowercase().split(WS_RE).filter { it.isNotEmpty() }
            val hitIds = filter.searchHits.keys
            scopedNotes.filter { note ->
                // 1:1 v3.2.2 防窥隐私防线：防窥笔记严禁经由 preview 或全文索引命中，仅匹配标题/标签/分类
                if (!note.isMasked && terms.size == 1 && hitIds.contains(note.id)) {
                    true
                } else {
                    val titleLower = note.title.lowercase()
                    val previewLower = if (note.isMasked) "" else note.preview.lowercase()
                    val catLower = note.category.lowercase()
                    val tagTokens = note.tags.flatMap { t ->
                        val norm = normalizeTag(t).lowercase()
                        if (norm.isEmpty()) emptyList() else listOf(norm, "#$norm")
                    }
                    val localMatch = terms.all { term ->
                        val cleanTag = term.trimStart('#')
                        titleLower.contains(term) ||
                            previewLower.contains(term) ||
                            catLower.contains(term) ||
                            tagTokens.any { tk -> tk.contains(term) || (cleanTag.isNotEmpty() && tk == cleanTag) }
                    }
                    localMatch || (!note.isMasked && hitIds.contains(note.id) && terms.all { term ->
                        val snippet = filter.searchHits[note.id]?.snippet?.lowercase().orEmpty()
                        titleLower.contains(term) || previewLower.contains(term) ||
                            snippet.contains(term) || catLower.contains(term) ||
                            tagTokens.any { it.contains(term) }
                    })
                }
            }
        }

        val notesBeforeTag = when {
            inVaultView -> afterSearch
            filter.selectedCategory.isEmpty() -> afterSearch
            filter.selectedCategory == UNCATEGORIZED_KEY -> afterSearch.filter { it.category.isBlank() }
            else -> afterSearch.filter {
                it.category == filter.selectedCategory || it.category.startsWith("${filter.selectedCategory}/")
            }
        }

        val afterTags = if (filter.selectedTags.isEmpty()) {
            notesBeforeTag
        } else {
            val wanted = filter.selectedTags.map { normalizeTag(it).lowercase() }.filter { it.isNotEmpty() }
            notesBeforeTag.filter { note ->
                val noteTags = note.tags.map { normalizeTag(it).lowercase() }.filter { it.isNotEmpty() }
                wanted.all { target ->
                    noteTags.any { nt -> nt == target || nt.startsWith("$target/") }
                }
            }
        }

        val sorted = afterTags.sortedWith(
            compareByDescending<NoteMetadata> { it.pinned }
                .thenByDescending { it.updatedAt }
        )

        val scopedTags = collectNormalizedTagStats(notesBeforeTag)
        val allNotebookTags = if (notesBeforeTag === scopedNotes) scopedTags else collectNormalizedTagStats(scopedNotes)
        return HomeDerivedData(
            scopedNotes = scopedNotes,
            notesBeforeTagFilter = notesBeforeTag,
            visibleNotes = sorted,
            scopedTags = scopedTags,
            ribbonTags = TagOrganizerEngine.orderTagsForRibbon(scopedTags, filter.selectedTags, pinnedTags),
            pinnedTags = pinnedTags,
            allNotebookTags = allNotebookTags
        )
    }
}

class HomeFilterStateHolder(
    scope: CoroutineScope,
    allNotesFlow: StateFlow<List<NoteMetadata>>,
    vaultStateFlow: StateFlow<Pair<Boolean, Boolean>>,
    initialLayout: ListLayoutMode,
    private val onPersistLayout: (ListLayoutMode) -> Unit
) {
    private val _query = MutableStateFlow(HomeFilterQuery(listLayout = initialLayout))
    val query: StateFlow<HomeFilterQuery> = _query.asStateFlow()

    private val _pinnedTagsPair = MutableStateFlow(emptyList<String>() to emptyList<String>())

    /** 始终持有普通公开主页的独立派生缓存，确保暗匣左/右滑落锁时底层常驻主页完整可见、绝不空白。 */
    val publicDerived: StateFlow<HomeDerivedData> = combine(
        allNotesFlow,
        vaultStateFlow,
        _query,
        _pinnedTagsPair
    ) { notes, (inVault, unlocked), filter, (publicPins, _) ->
        val publicFilter = if (inVault && unlocked) HomeFilterQuery(listLayout = filter.listLayout) else filter
        HomeFilterEngine.compute(notes, inVaultView = false, vaultUnlocked = false, filter = publicFilter, pinnedTags = publicPins)
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, HomeDerivedData())

    /** 非暗匣态直接复用 publicDerived，避免双倍主线程过滤排序。 */
    val derived: StateFlow<HomeDerivedData> = combine(
        allNotesFlow,
        vaultStateFlow,
        _query,
        _pinnedTagsPair,
        publicDerived
    ) { notes, (inVault, unlocked), filter, (_, vaultPins), pub ->
        if (inVault && unlocked) {
            HomeFilterEngine.compute(notes, inVaultView = true, vaultUnlocked = true, filter = filter, pinnedTags = vaultPins)
        } else {
            pub
        }
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, HomeDerivedData())

    fun updatePinnedTags(publicTags: List<String>, vaultTags: List<String>) {
        _pinnedTagsPair.value = publicTags to vaultTags
    }

    fun updateScopedPinnedTags(vaultOnly: Boolean, tags: List<String>) {
        _pinnedTagsPair.update { (pub, vault) -> if (vaultOnly) pub to tags else tags to vault }
    }

    fun currentPinnedTags(vaultOnly: Boolean): List<String> =
        if (vaultOnly) _pinnedTagsPair.value.second else _pinnedTagsPair.value.first

    fun replaceSelectedTags(next: Set<String>) {
        _query.update { it.copy(selectedTags = next) }
    }

    fun selectCategory(category: String) {
        _query.update { it.copy(selectedCategory = category) }
    }

    fun toggleTag(tag: String, forceMulti: Boolean = _query.value.tagMultiSelect) {
        val norm = normalizeTag(tag)
        if (norm.isEmpty()) return
        _query.update { q ->
            val current = q.selectedTags
            val exists = current.any { it.equals(norm, ignoreCase = true) }
            val next = if (forceMulti) {
                if (exists) current.filterNot { it.equals(norm, ignoreCase = true) }.toSet()
                else current + norm
            } else {
                if (exists && current.size == 1) emptySet() else setOf(norm)
            }
            q.copy(selectedTags = next)
        }
    }

    fun toggleTagMultiSelect() {
        _query.update { q ->
            val nextMulti = !q.tagMultiSelect
            val nextTags = if (!nextMulti && q.selectedTags.size > 1) {
                setOf(q.selectedTags.first())
            } else {
                q.selectedTags
            }
            q.copy(tagMultiSelect = nextMulti, selectedTags = nextTags)
        }
    }

    fun clearTags() {
        _query.update { it.copy(selectedTags = emptySet()) }
    }

    fun updateSearchQuery(text: String) {
        _query.update {
            it.copy(
                searchQuery = text,
                searchHits = if (text.isBlank()) emptyMap() else it.searchHits
            )
        }
    }

    fun updateSearchHits(hits: Map<String, NoteSearchHit>) {
        _query.update { it.copy(searchHits = hits) }
    }

    fun setListLayout(mode: ListLayoutMode) {
        onPersistLayout(mode)
        _query.update { it.copy(listLayout = mode) }
    }

    fun resetForVaultTransition() {
        _query.update { it.copy(selectedCategory = "", selectedTags = emptySet(), searchQuery = "", searchHits = emptyMap()) }
    }
}
