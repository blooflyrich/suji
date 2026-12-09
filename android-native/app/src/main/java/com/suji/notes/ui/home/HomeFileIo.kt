package com.suji.notes.ui.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.suji.notes.core.NoteMetadata
import com.suji.notes.ui.state.AppSessionState
import com.suji.notes.ui.state.EditorAnchorOrigin
import com.suji.notes.ui.state.HomeDerivedData
import com.suji.notes.ui.state.HomeFilterQuery
import com.suji.notes.ui.state.SyncUiState
import com.suji.notes.ui.state.VaultUiState
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Immutable
data class HomeActions(
    val resolveCoverFile: (String) -> File,
    val onSelectNote: (String, EditorAnchorOrigin) -> Unit,
    val onCreateNote: (kindOverride: String?, categoryOverride: String?) -> Unit,
    val onCreateQuickThought: (String) -> Unit,
    val onTogglePin: (String) -> Unit,
    val onSaveTags: (String, List<String>) -> Unit,
    val onMoveCategory: (String, String) -> Unit,
    val onSetPrivacy: (String, String) -> Unit,
    val onDeleteNote: (String) -> Unit,
    val onOpenPoster: (NoteMetadata) -> Unit,
    val onCreateCategory: (String) -> Unit,
    val onRenameCategory: (String, String) -> Unit,
    val onDeleteCategory: (String) -> Unit,
    val onImportMarkdownFile: (String, String) -> Unit,
    val onExportMarkdownFile: (NoteMetadata, String, (String) -> Unit) -> Unit,
    val onSearchQueryChange: (String) -> Unit,
    val onSelectCategory: (String) -> Unit,
    val onToggleTag: (String) -> Unit,
    val onClearTags: () -> Unit,
    val onToggleTagMultiSelect: () -> Unit,
    val onTogglePinTag: (String) -> Unit,
    val onMovePinnedTag: (String, Int) -> Unit,
    val onRenameTag: (String, String, Boolean, Boolean) -> Unit,
    val onDeleteTag: (String, Boolean) -> Unit,
    val onToggleLayout: () -> Unit,
    val onTriggerSync: () -> Unit,
    val onRequestOpenVault: () -> Unit,
    val onLockVault: () -> Unit,
    val onQuickVoice: () -> Unit,
    val onOpenCategories: () -> Unit,
    val onOpenTrash: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onToast: (String) -> Unit
)

internal suspend fun copyUriToImportCache(context: Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "imports").apply { mkdirs() }
            val out = File(dir, "import_${System.currentTimeMillis()}.md")
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return@runCatching null
            out.absolutePath
        }.getOrNull()
    }

internal fun shareExportedMarkdown(
    context: Context,
    target: NoteMetadata,
    onExportMarkdownFile: (NoteMetadata, String, (String) -> Unit) -> Unit,
    onToast: (String) -> Unit
) {
    val safeName = (target.title.ifBlank { "suji-note" })
        .replace(Regex("""[\\/:*?"<>|]"""), "_")
        .take(36)
    val outDir = File(context.cacheDir, "exports").apply { mkdirs() }
    val outFile = File(outDir, "$safeName.md")
    onExportMarkdownFile(target, outFile.absolutePath) { exportedPath ->
        runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                File(exportedPath)
            )
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(share, "导出 Markdown"))
        }.onFailure {
            onToast("已导出至：$exportedPath")
        }
    }
}

@Composable
internal fun HomeDialogsHost(
    tagDialogNote: NoteMetadata?,
    moveDialogNote: NoteMetadata?,
    manageCategoryPath: String?,
    tagManageState: TagManageDialogState?,
    derivedHome: HomeDerivedData,
    categories: List<String>,
    onDismissTag: () -> Unit,
    onDismissMove: () -> Unit,
    onDismissManageCategory: () -> Unit,
    onTagManageStateChange: (TagManageDialogState?) -> Unit,
    actions: HomeActions
) {
    tagDialogNote?.let { QuickTagDialog(it, derivedHome.allNotebookTags, onDismissTag, actions.onSaveTags) }
    moveDialogNote?.let { MoveCategoryDialog(it, categories, derivedHome.scopedNotes, onDismissMove, actions.onMoveCategory) }
    manageCategoryPath?.let { path ->
        CategoryManageDialog(
            categoryPath = path,
            onDismiss = onDismissManageCategory,
            onRename = { next -> onDismissManageCategory(); actions.onRenameCategory(path, next) },
            onDelete = { onDismissManageCategory(); actions.onDeleteCategory(path) }
        )
    }
    TagManageDialogsHost(
        state = tagManageState,
        allTagStats = derivedHome.allNotebookTags,
        pinnedTags = derivedHome.pinnedTags,
        scopedNotes = derivedHome.scopedNotes,
        onStateChange = onTagManageStateChange,
        onTogglePinTag = actions.onTogglePinTag,
        onMovePinnedTag = actions.onMovePinnedTag,
        onRenameTag = actions.onRenameTag,
        onDeleteTag = actions.onDeleteTag
    )
}

@Composable
internal fun HomeOverlayLayer(
    session: AppSessionState,
    filterQuery: HomeFilterQuery,
    derivedHome: HomeDerivedData,
    syncState: SyncUiState,
    vaultState: VaultUiState,
    dockHaze: HazeState,
    syncPopoverOpen: Boolean,
    createMenuOpen: Boolean,
    tagDrawerOpen: Boolean,
    quickThoughtOpen: Boolean,
    longPressNote: NoteMetadata?,
    onSearchFocusChange: (Boolean) -> Unit,
    onDismissSync: () -> Unit,
    onToggleCreateMenu: (Boolean) -> Unit,
    onDismissTagDrawer: () -> Unit,
    onOpenQuickThought: () -> Unit,
    onDismissQuickThought: () -> Unit,
    onOpenTagActions: (String) -> Unit,
    onDismissLongPress: () -> Unit,
    onDismissAll: () -> Unit,
    onImportClick: () -> Unit,
    onOpenTags: (NoteMetadata) -> Unit,
    onOpenMove: (NoteMetadata) -> Unit,
    actions: HomeActions
) {
    val context = LocalContext.current
    HomeBottomDock(
        searchQuery = filterQuery.searchQuery,
        activeCategory = filterQuery.selectedCategory,
        inVaultView = vaultState.inVaultView,
        defaultNoteKind = session.defaultNoteKind,
        createMenuOpen = createMenuOpen,
        dockHaze = dockHaze,
        onSearchQueryChange = actions.onSearchQueryChange,
        onSearchFocusChange = onSearchFocusChange,
        onOpenCategories = { onDismissAll(); actions.onOpenCategories() },
        onQuickVoice = { onDismissAll(); actions.onQuickVoice() },
        onCreateDefault = { onDismissAll(); actions.onCreateNote(null, null) },
        onOpenQuickThought = onOpenQuickThought,
        onToggleCreateMenu = onToggleCreateMenu,
        onCreateMarkdown = { onDismissAll(); actions.onCreateNote("markdown", null) },
        onCreatePlain = { onDismissAll(); actions.onCreateNote("plain", null) },
        onImportMarkdown = { onDismissAll(); onImportClick() }
    )

    SyncStatusPopover(
        visible = syncPopoverOpen,
        syncState = syncState,
        dockHaze = dockHaze,
        onDismiss = onDismissSync,
        onTriggerSync = actions.onTriggerSync,
        onOpenSettings = actions.onOpenSettings
    )

    TagDrawerSheet(
        visible = tagDrawerOpen,
        stats = derivedHome.scopedTags,
        pinnedTags = derivedHome.pinnedTags,
        selectedTags = filterQuery.selectedTags,
        multiSelect = filterQuery.tagMultiSelect,
        matchedNoteCount = derivedHome.visibleNotes.size,
        dockHaze = dockHaze,
        onDismiss = onDismissTagDrawer,
        onToggleTag = actions.onToggleTag,
        onClearTags = actions.onClearTags,
        onToggleMultiSelect = actions.onToggleTagMultiSelect,
        onTogglePinTag = actions.onTogglePinTag,
        onMovePinnedTag = actions.onMovePinnedTag,
        onOpenTagActions = onOpenTagActions
    )

    NoteLongPressOverlay(
        note = longPressNote,
        dockHaze = dockHaze,
        resolveCoverFile = actions.resolveCoverFile,
        onDismiss = onDismissLongPress,
        onSetPrivacy = actions.onSetPrivacy,
        onTogglePin = actions.onTogglePin,
        onOpenTags = onOpenTags,
        onOpenMoveCategory = onOpenMove,
        onOpenPoster = actions.onOpenPoster,
        onExportMarkdown = { target -> shareExportedMarkdown(context, target, actions.onExportMarkdownFile, actions.onToast) },
        onDeleteNote = actions.onDeleteNote
    )

    QuickThoughtBar(
        visible = quickThoughtOpen,
        inVaultView = vaultState.inVaultView,
        dockHaze = dockHaze,
        onDismiss = onDismissQuickThought,
        onSubmit = { text ->
            onDismissQuickThought()
            actions.onCreateQuickThought(text)
        }
    )
}
