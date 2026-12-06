package com.suji.notes.ui.state

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.suji.notes.FloatingBubbleService
import com.suji.notes.FloatingBubbleStore
import com.suji.notes.SujiApplication
import com.suji.notes.core.AppConfig
import com.suji.notes.core.CoreEvent
import com.suji.notes.core.FontChoice
import com.suji.notes.core.Note
import com.suji.notes.core.NoteMetadata
import com.suji.notes.core.QuickNoteDrainResult
import com.suji.notes.core.QuickNoteIngestor
import com.suji.notes.core.SujiBridge
import com.suji.notes.core.SujiLocaleManager
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.design.SujiBackgroundSpec
import com.suji.notes.ui.editor.PlainBlock
import com.suji.notes.ui.home.CoverMetaCache
import com.suji.notes.ui.theme.MonetEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 顶层会话状态（轻量化、零巨石计算属性）：
 * 列表筛选交给 `HomeFilterStateHolder`，同步交给 `SyncStateHolder`，
 * 暗匣交给 `VaultStateHolder`，外观/莫奈/三语交给 `AppearanceController`。
 */
data class AppSessionState(
    val isReady: Boolean = false,
    val route: SujiRoute = SujiRoute.Home,
    val config: AppConfig = AppConfig(),
    val locale: String = SujiLocaleManager.ZH_CN,
    val paperThemeId: String = "xuan",
    val themeMode: String = "system",
    val paperTexture: String = "subtle",
    val liquidGlassCards: Boolean = false,
    val monetSeedHex: String = MonetEngine.DEFAULT_SEED_HEX,
    val isManualMonetSeed: Boolean = false,
    val fontChoice: FontChoice = FontChoice.HARMONY,
    val fontSizeSp: Int = 14,
    val defaultNoteKind: String = "markdown",
    val readingWidth: String = "comfortable",
    val background: SujiBackgroundSpec = SujiBackgroundSpec(),
    val floatingBubbleEnabled: Boolean = false,
    val showVaultTopbarButton: Boolean = false,
    val freshDraftNoteId: String? = null,
    val toastMessage: String? = null,
    val categories: List<String> = emptyList(),
    val noteCountTotal: Int = 0,
    val coreBootMillis: Long = 0L
)

class AppSessionViewModel(application: Application) : AndroidViewModel(application) {

    val repo: SujiRepository = (application as SujiApplication).repository

    private val _session = MutableStateFlow(buildInitialSession())
    val session: StateFlow<AppSessionState> = _session.asStateFlow()

    private val _allNotes = MutableStateFlow<List<NoteMetadata>>(emptyList())
    val allNotes: StateFlow<List<NoteMetadata>> = _allNotes.asStateFlow()

    val vault = VaultStateHolder()

    val homeFilter = HomeFilterStateHolder(
        scope = viewModelScope,
        allNotesFlow = _allNotes,
        vaultStateFlow = vault.vaultPair,
        initialLayout = repo.getListLayoutMode(),
        onPersistLayout = repo::setListLayoutMode
    )

    val sync = SyncStateHolder(scope = viewModelScope, repo = repo, onToast = ::showToast)
    val noteActions = NoteActionsHandler(scope = viewModelScope, repo = repo, onReloadNotes = ::scheduleReloadNotes, onToast = ::showToast)
    val appearance = AppearanceController(app = application, scope = viewModelScope, repo = repo, sessionFlow = _session, persistConfig = ::persistConfig)

    val media = MediaOverlayStateHolder(
        scope = viewModelScope,
        repo = repo,
        isVaultOpen = { vault.state.value.inVaultView && vault.state.value.vaultUnlocked },
        activeCategory = { homeFilter.query.value.selectedCategory },
        defaultNoteKind = { _session.value.defaultNoteKind },
        onReloadNotes = ::scheduleReloadNotes,
        onToast = ::showToast
    )

    private var toastJob: Job? = null
    private var reloadJob: Job? = null
    private var searchJob: Job? = null
    @Volatile private var syncBooted: Boolean = false
    private var pendingShortcutAction: String? = null
    private var pendingEnableOverlay: Boolean = false
    private var editorSessionSeq: Long = 0L

    init {
        bootstrapCore()
        observeCoreEvents()
    }

    private fun buildInitialSession(): AppSessionState {
        val manualSeed = repo.getManualMonetSeedHex()
        val cachedSeed = repo.getCachedWallpaperSeedHex()
        return AppSessionState(
            locale = repo.getLocale(),
            paperThemeId = repo.getPaperThemeId(),
            themeMode = repo.getThemeMode(),
            paperTexture = repo.getPaperTexture(),
            liquidGlassCards = repo.getLiquidGlassCards(),
            monetSeedHex = manualSeed ?: cachedSeed ?: MonetEngine.DEFAULT_SEED_HEX,
            isManualMonetSeed = !manualSeed.isNullOrBlank(),
            fontChoice = repo.getFontChoice(),
            fontSizeSp = repo.getFontSizeSp(),
            defaultNoteKind = repo.getDefaultNoteKind(),
            readingWidth = repo.getReadingWidth(),
            background = SujiBackgroundSpec(
                imagePath = repo.getBackgroundImagePath(),
                displayName = repo.getBackgroundImageName(),
                fit = repo.getBackgroundFit(),
                dim = repo.getBackgroundDim(),
                blur = repo.getBackgroundBlur(),
                scale = repo.getBackgroundScale(),
                positionX = repo.getBackgroundPositionX(),
                positionY = repo.getBackgroundPositionY()
            ),
            floatingBubbleEnabled = repo.getFloatingBubbleEnabled(),
            showVaultTopbarButton = repo.getShowVaultTopbarButton()
        )
    }

    private fun bootstrapCore() {
        val t0 = System.currentTimeMillis()
        viewModelScope.launch {
            repo.initAsync()
            val coldDrain = QuickNoteIngestor.drainBlocking(getApplication())
            val notes = repo.listNotes().getOrDefault(emptyList())
            val categories = repo.listCategories().getOrDefault(emptyList())
            val config = repo.loadConfig().getOrNull()
            homeFilter.updatePinnedTags(repo.getPinnedTags(false).getOrDefault(emptyList()), repo.getPinnedTags(true).getOrDefault(emptyList()))
            withContext(Dispatchers.IO) { CoverMetaCache.warmLeadingCoverFlags(notes, repo.dataDirPath) }

            _allNotes.value = notes
            _session.update { s ->
                appearance.reconcileFromConfig(config, s).copy(
                    isReady = true,
                    categories = categories,
                    noteCountTotal = notes.size,
                    coreBootMillis = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                )
            }

            appearance.syncFloatingThemePalette()
            appearance.refreshMonetWallpaperIfAuto()

            val stashedOpen = QuickNoteIngestor.consumePendingOpen()
            val toOpen = coldDrain.takeIf { it.openNewDraft || !it.openNoteId.isNullOrBlank() } ?: stashedOpen
            when {
                toOpen != null && toOpen.openNewDraft -> createNewNote()
                toOpen != null && !toOpen.openNoteId.isNullOrBlank() ->
                    openNote(toOpen.openNoteId, isFreshDraft = toOpen.isFreshDraft)
                else -> pendingShortcutAction?.let { act ->
                    pendingShortcutAction = null
                    executeShortcutAction(act)
                }
            }

            launch(Dispatchers.IO) {
                delay(180L)
                repo.startSyncAsync()
                syncBooted = true
                sync.refreshAll()
            }
        }
    }

    private fun observeCoreEvents() {
        viewModelScope.launch {
            SujiBridge.events.collect { ev ->
                when (ev) {
                    is CoreEvent.NotesChanged -> scheduleReloadNotes()
                    is CoreEvent.SyncStarted -> sync.onSyncStartedEvent()
                    is CoreEvent.SyncProgress -> sync.onSyncProgressEvent(ev.rawPayload)
                    is CoreEvent.SyncPeersChanged -> sync.onPeersChangedEvent()
                }
            }
        }
    }

    fun scheduleReloadNotes() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            delay(80L)
            val notes = repo.listNotes().getOrDefault(_allNotes.value)
            val categories = repo.listCategories().getOrDefault(_session.value.categories)
            homeFilter.updatePinnedTags(
                repo.getPinnedTags(false).getOrDefault(homeFilter.currentPinnedTags(false)),
                repo.getPinnedTags(true).getOrDefault(homeFilter.currentPinnedTags(true))
            )
            withContext(Dispatchers.IO) { CoverMetaCache.warmLeadingCoverFlags(notes, repo.dataDirPath) }
            _allNotes.value = notes
            _session.update { s ->
                if (s.categories == categories && s.noteCountTotal == notes.size) s
                else s.copy(categories = categories, noteCountTotal = notes.size)
            }
        }
    }

    /** 常规编辑器自动保存后原地 patch 单条元数据，跳过 4 次全库 JNI 重拉。 */
    fun patchSavedNote(updated: Note, plainBlocks: List<PlainBlock>? = null) {
        val curList = _allNotes.value
        val idx = curList.indexOfFirst { it.id == updated.id }
        if (idx < 0 || curList[idx].category != updated.category) { scheduleReloadNotes(); return }
        val existing = curList[idx]
        viewModelScope.launch {
            val (patched, isLeading) = withContext(Dispatchers.Default) {
                patchMetadataFromSavedNote(existing, updated, plainBlocks)
            }
            if (isLeading != null) CoverMetaCache.putLeadingCoverFlag(updated.id, updated.updatedAt, isLeading)
            _allNotes.update { list ->
                val i = list.indexOfFirst { it.id == updated.id }
                if (i < 0) return@update list
                val cur = list[i]
                if (cur.updatedAt.isNotEmpty() && cur.updatedAt != existing.updatedAt && updated.updatedAt < cur.updatedAt) list
                else list.toMutableList().apply { this[i] = patched }
            }
        }
    }

    fun onQuickNoteDrained(result: QuickNoteDrainResult) {
        if (result.didIngest) scheduleReloadNotes()
        if (result.openNewDraft) {
            if (_session.value.isReady) createNewNote() else QuickNoteIngestor.stashPendingOpen(result)
            return
        }
        val targetId = result.openNoteId
        if (!targetId.isNullOrBlank()) {
            if (_session.value.isReady) openNote(targetId, isFreshDraft = result.isFreshDraft)
            else QuickNoteIngestor.stashPendingOpen(result)
        }
    }

    fun handleShortcutAction(action: String) {
        if (!_session.value.isReady) { pendingShortcutAction = action; return }
        executeShortcutAction(action)
    }

    private fun executeShortcutAction(action: String) = when (action) {
        ACTION_QUICK_NEW_NOTE -> createNewNote()
        ACTION_QUICK_VOICE -> requestQuickVoice()
        else -> Unit
    }

    fun requestQuickVoice() = media.startStandaloneVoice()

    fun updateSearchQuery(query: String) {
        homeFilter.updateSearchQuery(query)
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        searchJob = viewModelScope.launch {
            delay(140L)
            val hits = repo.searchNotes(trimmed).getOrDefault(emptyList())
            homeFilter.updateSearchHits(hits.associateBy { it.id })
        }
    }

    fun showToast(message: String) {
        toastJob?.cancel()
        _session.update { it.copy(toastMessage = message) }
        toastJob = viewModelScope.launch {
            delay(2200L)
            _session.update { it.copy(toastMessage = null) }
        }
    }

    fun openNote(noteId: String, isFreshDraft: Boolean = false) {
        val nextKey = ++editorSessionSeq
        _session.update { it.copy(route = SujiRoute.Editor(noteId = noteId, sessionKey = nextKey), freshDraftNoteId = if (isFreshDraft) noteId else null) }
    }

    /** 纯内存延迟落盘新建草稿：输入实质内容前零写盘，根治空笔记闪烁与同步回填。 */
    fun createNewNote(kindOverride: String? = null, categoryOverride: String? = null) {
        val s = _session.value
        val inVault = vault.state.value.inVaultView && vault.state.value.vaultUnlocked
        val kind = if ((kindOverride ?: s.defaultNoteKind) == "plain") "plain" else "markdown"
        val rawCat = if (inVault) "" else (categoryOverride ?: homeFilter.query.value.selectedCategory)
        val cleanCat = if (rawCat == HomeFilterEngine.UNCATEGORIZED_KEY) "" else rawCat.trim()
        val nextKey = ++editorSessionSeq
        _session.update { it.copy(route = SujiRoute.Editor("", kind, cleanCat, inVault, nextKey), freshDraftNoteId = null) }
    }

    /** 草稿首次落盘后原地绑定真实 noteId，保持同一 `sessionKey` 避免丢失输入法焦点。 */
    fun bindMaterializedDraftId(noteId: String, sessionKey: Long) {
        if (noteId.isBlank()) return
        _session.update { s ->
            val cur = s.route as? SujiRoute.Editor ?: return@update s
            if (cur.sessionKey != sessionKey || cur.noteId == noteId) s else s.copy(route = cur.copy(noteId = noteId))
        }
    }

    fun navigateTo(route: SujiRoute) { _session.update { it.copy(route = route) } }

    fun navigateHome(skipEmptyDraftDiscard: Boolean = false) {
        val current = _session.value
        val leavingEditorId = (current.route as? SujiRoute.Editor)?.noteId.orEmpty()
        val freshId = current.freshDraftNoteId
        _session.update { it.copy(route = SujiRoute.Home, freshDraftNoteId = null) }
        if (leavingEditorId.isNotEmpty() && leavingEditorId == freshId) {
            _allNotes.update { list -> list.filterNot { it.id == leavingEditorId && it.title.isBlank() && it.preview.isBlank() } }
            if (!skipEmptyDraftDiscard) noteActions.discardFreshDraftIfEmpty(leavingEditorId)
        }
    }

    fun requestSetNotePrivacy(noteId: String, nextPrivacy: String) {
        if (nextPrivacy == "vault") {
            val hasPin = _session.value.config.vaultPinHash.isNotBlank()
            vault.requestMoveNoteToVault(noteId, hasPin) { targetId ->
                noteActions.setPrivacy(targetId, "vault", "已移入私密暗匣")
            }
        } else {
            val msg = if (nextPrivacy.isEmpty() && vault.state.value.inVaultView) "已移出私密暗匣" else null
            noteActions.setPrivacy(noteId, nextPrivacy, msg)
        }
    }

    fun requestOpenVault() {
        if (vault.state.value.inVaultView && vault.state.value.vaultUnlocked) {
            lockVaultIfNeeded(notifyToast = true)
            return
        }
        vault.requestOpenVault(_session.value.config.vaultPinHash.isNotBlank())
    }

    fun requestChangeVaultPin() {
        vault.requestChangePin(_session.value.config.vaultPinHash.isNotBlank())
    }

    fun onVaultUnlocked() {
        vault.onUnlockSuccess(
            onEnterVault = {
                homeFilter.resetForVaultTransition()
                showToast("暗匣已开启 · 左滑即可落锁")
            },
            onMoveNote = { noteId ->
                noteActions.setPrivacy(noteId, "vault", "已移入私密暗匣")
            }
        )
    }

    fun onVaultPinSaved(newHash: String) {
        vault.onPinSaved(
            newHash = newHash,
            onPersistPinHash = { hash -> persistConfig { it.copy(vaultPinHash = hash) } },
            onEnterVault = {
                homeFilter.resetForVaultTransition()
                showToast("暗匣 PIN 码已设置并开启")
            },
            onMoveNote = { noteId ->
                noteActions.setPrivacy(noteId, "vault", "PIN 码已设置，笔记已移入暗匣")
            },
            onPinChangedOnly = { showToast("暗匣 PIN 码已更新") }
        )
    }

    fun lockVaultIfNeeded(notifyToast: Boolean = false) {
        if (vault.lockVault()) {
            homeFilter.resetForVaultTransition()
            if (notifyToast) showToast("暗匣已落锁")
        }
    }

    fun renameCategory(oldPath: String, newPath: String) {
        noteActions.renameCategory(oldPath, newPath) { oldP, newP ->
            val selected = homeFilter.query.value.selectedCategory
            if (selected == oldP) homeFilter.selectCategory(newP)
            else if (selected.startsWith("$oldP/")) homeFilter.selectCategory(newP + selected.removePrefix(oldP))
        }
    }

    fun deleteCategory(path: String) {
        noteActions.deleteCategory(path) { deleted ->
            val selected = homeFilter.query.value.selectedCategory
            if (selected == deleted || selected.startsWith("$deleted/")) homeFilter.selectCategory("")
        }
    }

    fun setFloatingBubbleEnabledState(enabled: Boolean) {
        repo.setFloatingBubbleEnabled(enabled)
        _session.update { it.copy(floatingBubbleEnabled = enabled) }
    }

    fun toggleFloatingBubble(enabled: Boolean): Boolean {
        val app = getApplication<Application>()
        if (enabled && !FloatingBubbleService.canDrawOverlays(app)) {
            pendingEnableOverlay = true
            return false
        }
        pendingEnableOverlay = false
        FloatingBubbleStore.setTemporarilyDismissed(app, false)
        setFloatingBubbleEnabledState(enabled)
        if (enabled) {
            appearance.syncFloatingThemePalette()
            FloatingBubbleService.start(app, showBubble = false)
            showToast("悬浮球已开启，切出素记后自动浮现")
        } else {
            FloatingBubbleService.stop(app)
            showToast("悬浮球已关闭")
        }
        return true
    }

    fun onOverlayPermissionMaybeGranted() {
        if (!pendingEnableOverlay) return
        val app = getApplication<Application>()
        if (FloatingBubbleService.canDrawOverlays(app)) {
            pendingEnableOverlay = false
            toggleFloatingBubble(true)
        }
    }

    fun onAppResumed() { if (syncBooted) sync.onForegroundResumed() }
    fun onWifiRecovered() { if (syncBooted) sync.onWifiRecovered() }

    private fun persistConfig(transform: (AppConfig) -> AppConfig) {
        viewModelScope.launch {
            val next = transform(_session.value.config)
            _session.update { it.copy(config = next) }
            repo.saveConfig(next)
        }
    }

    companion object {
        const val ACTION_QUICK_NEW_NOTE = "com.suji.notes.ACTION_QUICK_NEW_NOTE"
        const val ACTION_QUICK_VOICE = "com.suji.notes.ACTION_QUICK_VOICE"
    }
}
