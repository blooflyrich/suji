package com.suji.notes.core

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 线程安全、主线程零阻塞的数据仓库：
 * - 所有 JNI / 磁盘 IO 严格调度在 `Dispatchers.IO`；
 * - 首帧外观配置走本地 `SharedPreferences` 极速同步缓存，保证冷启动第 0 帧零闪白、零跳色。
 */
class SujiRepository(private val appContext: Context) {

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var initialized = false

    val dataDirPath: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        appContext.applicationInfo?.dataDir?.takeIf { it.isNotBlank() }
            ?: appContext.filesDir.absolutePath
    }

    private val mediaResolver = MediaFileResolver(dataDirProvider = { dataDirPath })

    fun resolveMediaFile(relativePath: String): File = mediaResolver.resolve(relativePath)

    fun ensureInitialized(): Result<Boolean> {
        if (initialized) return Result.success(true)
        synchronized(this) {
            if (initialized) return Result.success(true)
            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            val deviceModel = when {
                manufacturer.isNotEmpty() && model.startsWith(manufacturer, ignoreCase = true) -> model
                manufacturer.isNotEmpty() && model.isNotEmpty() -> "$manufacturer $model"
                else -> model.ifBlank { "Android 手机" }
            }
            val raw = SujiBridge.nativeInit(
                dataDir = dataDirPath,
                cacheDir = appContext.cacheDir.absolutePath,
                deviceModel = deviceModel,
                callback = SujiBridge.eventCallback
            )
            val parsed = decodeEnvelope(raw, Boolean.serializer())
            if (parsed.isSuccess) {
                initialized = true
            }
            return parsed
        }
    }

    suspend fun initAsync(): Result<Boolean> = withContext(Dispatchers.IO) { ensureInitialized() }

    suspend fun startSyncAsync(): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeStartSync(), Boolean.serializer())
    }

    // =========================================================================
    // Frame-0 极速本地外观偏好缓存
    // =========================================================================

    fun hasCachedPaperTheme(): Boolean = prefs.contains("paper_theme")
    fun getPaperThemeId(): String = prefs.getString("paper_theme", "xuan") ?: "xuan"
    fun setPaperThemeId(id: String) { prefs.edit().putString("paper_theme", id).apply() }

    fun getAccentMode(): String = if (prefs.getString("accent_mode", "paper") == "monet") "monet" else "paper"
    fun setAccentMode(mode: String) {
        prefs.edit().putString("accent_mode", if (mode == "monet") "monet" else "paper").apply()
    }

    fun getMonetTintPaper(): Boolean = prefs.getBoolean("monet_tint_paper", false)
    fun setMonetTintPaper(enabled: Boolean) { prefs.edit().putBoolean("monet_tint_paper", enabled).apply() }

    fun hasCachedThemeMode(): Boolean = prefs.contains("theme_mode")
    fun getThemeMode(): String = prefs.getString("theme_mode", "system") ?: "system"
    fun setThemeMode(mode: String) { prefs.edit().putString("theme_mode", mode).apply() }

    fun getPaperTexture(): String = prefs.getString("paper_texture", "subtle") ?: "subtle"
    fun setPaperTexture(texture: String) { prefs.edit().putString("paper_texture", texture).apply() }

    fun getLiquidGlassCards(): Boolean = prefs.getBoolean("liquid_glass_cards", false)
    fun setLiquidGlassCards(enabled: Boolean) { prefs.edit().putBoolean("liquid_glass_cards", enabled).apply() }

    fun getManualMonetSeedHex(): String? = prefs.getString("monet_manual_seed", null)?.takeIf { it.isNotBlank() }
    fun setManualMonetSeedHex(hex: String?) {
        prefs.edit().apply {
            if (hex.isNullOrBlank()) remove("monet_manual_seed") else putString("monet_manual_seed", hex)
        }.apply()
    }

    fun getCachedWallpaperSeedHex(): String? = prefs.getString("monet_wallpaper_seed", null)?.takeIf { it.isNotBlank() }
    fun setCachedWallpaperSeedHex(hex: String) { prefs.edit().putString("monet_wallpaper_seed", hex).apply() }

    fun getFontChoice(): FontChoice = FontChoice.fromId(prefs.getString("font_choice", FontChoice.HARMONY.id))
    fun setFontChoice(choice: FontChoice) { prefs.edit().putString("font_choice", choice.id).apply() }

    fun getListLayoutMode(): ListLayoutMode = ListLayoutMode.fromId(prefs.getString("list_layout", ListLayoutMode.WATERFALL.id))
    fun setListLayoutMode(mode: ListLayoutMode) { prefs.edit().putString("list_layout", mode.id).apply() }

    fun getFontSizeSp(): Int = prefs.getInt("font_size_sp", 14).coerceIn(8, 30)
    fun setFontSizeSp(sp: Int) { prefs.edit().putInt("font_size_sp", sp.coerceIn(8, 30)).apply() }

    fun getDefaultNoteKind(): String = prefs.getString("default_note_kind", "markdown") ?: "markdown"
    fun setDefaultNoteKind(kind: String) { prefs.edit().putString("default_note_kind", kind).apply() }

    fun getShowVaultTopbarButton(): Boolean = prefs.getBoolean("show_vault_topbar_button", false)
    fun setShowVaultTopbarButton(show: Boolean) { prefs.edit().putBoolean("show_vault_topbar_button", show).apply() }

    fun getReadingWidth(): String = if (prefs.getString("reading_width", "comfortable") == "full") "full" else "comfortable"
    fun setReadingWidth(width: String) {
        prefs.edit().putString("reading_width", if (width == "full") "full" else "comfortable").apply()
    }

    fun getBackgroundImagePath(): String = prefs.getString("bg_image_path", "") ?: ""
    fun getBackgroundImageName(): String = prefs.getString("bg_image_name", "") ?: ""
    fun getBackgroundFit(): String = prefs.getString("bg_fit", "cover") ?: "cover"
    fun getBackgroundDim(): Float = prefs.getFloat("bg_dim", 0.25f).coerceIn(0f, 1f)
    fun getBackgroundBlur(): Float = prefs.getFloat("bg_blur", 0f).coerceIn(0f, 20f)
    fun getBackgroundScale(): Float = prefs.getFloat("bg_scale", 1f).coerceIn(0.5f, 2f)
    fun getBackgroundPositionX(): Float = prefs.getFloat("bg_pos_x", 50f).coerceIn(0f, 100f)
    fun getBackgroundPositionY(): Float = prefs.getFloat("bg_pos_y", 50f).coerceIn(0f, 100f)
    fun saveBackgroundPrefs(
        path: String,
        displayName: String,
        fit: String,
        dim: Float,
        blur: Float,
        scale: Float,
        posX: Float,
        posY: Float
    ) {
        prefs.edit()
            .putString("bg_image_path", path)
            .putString("bg_image_name", displayName)
            .putString("bg_fit", fit)
            .putFloat("bg_dim", dim.coerceIn(0f, 1f))
            .putFloat("bg_blur", blur.coerceIn(0f, 20f))
            .putFloat("bg_scale", scale.coerceIn(0.5f, 2f))
            .putFloat("bg_pos_x", posX.coerceIn(0f, 100f))
            .putFloat("bg_pos_y", posY.coerceIn(0f, 100f))
            .apply()
    }

    fun getLocale(): String = SujiLocaleManager.normalizeTag(prefs.getString("locale", SujiLocaleManager.ZH_CN))
    fun setLocale(tag: String) {
        prefs.edit().putString("locale", SujiLocaleManager.normalizeTag(tag)).apply()
    }

    fun getFloatingBubbleEnabled(): Boolean = com.suji.notes.FloatingBubbleStore.isEnabled(appContext)
    fun setFloatingBubbleEnabled(enabled: Boolean) {
        com.suji.notes.FloatingBubbleStore.setEnabled(appContext, enabled)
    }

    fun syncFloatingTheme(
        paper: String,
        paperWarm: String,
        paperDeep: String,
        ink: String,
        inkSoft: String,
        accent: String,
        accentMist: String,
        isDark: Boolean
    ) {
        com.suji.notes.FloatingBubbleStore.saveThemePalette(
            context = appContext,
            paper = paper,
            paperWarm = paperWarm,
            paperDeep = paperDeep,
            ink = ink,
            inkSoft = inkSoft,
            accent = accent,
            accentMist = accentMist,
            isDark = isDark
        )
        com.suji.notes.FloatingBubbleStore.saveThemeOption(appContext, getThemeMode())
        runCatching { com.suji.notes.FloatingBubbleService.refreshTheme() }
    }

    // =========================================================================
    // 笔记与分类（全异步 Dispatchers.IO）
    // =========================================================================

    suspend fun listNotes(): Result<List<NoteMetadata>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesList(), ListSerializer(NoteMetadata.serializer()))
    }

    suspend fun getNote(id: String): Result<Note> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesGet(id), Note.serializer())
    }

    suspend fun createNote(request: SaveNoteRequest): Result<Note> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val reqJson = json.encodeToString(SaveNoteRequest.serializer(), request)
        decodeEnvelope(SujiBridge.nativeNotesCreate(reqJson), Note.serializer())
    }

    suspend fun updateNote(
        id: String,
        request: SaveNoteRequest,
        suppressBroadcast: Boolean = false
    ): Result<Note> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val reqJson = json.encodeToString(SaveNoteRequest.serializer(), request)
        val raw = if (suppressBroadcast) {
            SujiBridge.withLocalNotesChangedSuppressed { SujiBridge.nativeNotesUpdate(id, reqJson) }
        } else {
            SujiBridge.nativeNotesUpdate(id, reqJson)
        }
        decodeEnvelope(raw, Note.serializer())
    }

    suspend fun softDeleteNote(id: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesDelete(id), Boolean.serializer())
    }

    suspend fun listTrashNotes(): Result<List<NoteMetadata>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesTrashList(), ListSerializer(NoteMetadata.serializer()))
    }

    suspend fun restoreNote(id: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesRestore(id), Boolean.serializer())
    }

    suspend fun restoreNotesBatch(ids: List<String>): Result<Int> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val payload = json.encodeToString(ListSerializer(String.serializer()), ids)
        decodeEnvelope(SujiBridge.nativeNotesRestoreBatch(payload), Int.serializer())
    }

    suspend fun purgeNote(id: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesPurge(id), Boolean.serializer())
            .onSuccess { mediaResolver.invalidateForNote(id) }
    }

    suspend fun purgeNotesBatch(ids: List<String>): Result<Int> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val payload = json.encodeToString(ListSerializer(String.serializer()), ids)
        decodeEnvelope(SujiBridge.nativeNotesPurgeBatch(payload), Int.serializer())
            .onSuccess { ids.forEach(mediaResolver::invalidateForNote) }
    }

    suspend fun emptyTrash(): Result<Int> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesTrashEmpty(), Int.serializer())
            .onSuccess { mediaResolver.clear() }
    }

    suspend fun searchNotes(query: String): Result<List<NoteSearchHit>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesSearch(query), ListSerializer(NoteSearchHit.serializer()))
    }

    suspend fun searchNotesV2(
        query: String,
        scope: String = "public"
    ): Result<List<NoteSearchHitV2>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val reqJson = json.encodeToString(
            SearchNotesV2Request.serializer(),
            SearchNotesV2Request(query = query, scope = scope)
        )
        decodeEnvelope(
            SujiBridge.nativeSearchNotesV2(reqJson),
            ListSerializer(NoteSearchHitV2.serializer())
        )
    }

    suspend fun loadOcrSidecar(mediaSha256OrRef: String): Result<OcrSidecarV1?> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val raw = SujiBridge.nativeOcrLoad(mediaSha256OrRef)
        if (raw.isNullOrBlank()) {
            Result.success(null)
        } else {
            runCatching { json.decodeFromString(OcrSidecarV1.serializer(), raw) }
        }
    }

    suspend fun saveOcrSidecar(sidecar: OcrSidecarV1): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val payload = json.encodeToString(OcrSidecarV1.serializer(), sidecar)
        decodeEnvelope(SujiBridge.nativeOcrSave(payload), Boolean.serializer())
    }

    suspend fun listPendingOcrImages(limit: Int = 32): Result<List<PendingOcrImage>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(
            SujiBridge.nativeOcrListPendingImages(limit),
            ListSerializer(PendingOcrImage.serializer())
        )
    }

    suspend fun ocrLibrarySummary(): Result<OcrLibrarySummary> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeOcrLibrarySummary(), OcrLibrarySummary.serializer())
    }

    suspend fun listLegacyOcrImages(
        targetEngine: String = "rapidocr-ppocrv5",
        limit: Int = 32
    ): Result<List<PendingOcrImage>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(
            SujiBridge.nativeOcrListLegacyImages(targetEngine, limit),
            ListSerializer(PendingOcrImage.serializer())
        )
    }

    suspend fun moveNoteCategory(id: String, category: String): Result<NoteMetadata> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesMoveCategory(id, category), NoteMetadata.serializer())
    }

    suspend fun togglePin(id: String): Result<NoteMetadata> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesTogglePin(id), NoteMetadata.serializer())
    }

    suspend fun setTags(id: String, tags: List<String>): Result<NoteMetadata> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val payload = json.encodeToString(ListSerializer(String.serializer()), tags)
        decodeEnvelope(SujiBridge.nativeNotesSetTags(id, payload), NoteMetadata.serializer())
    }

    suspend fun getPinnedTags(vaultOnly: Boolean): Result<List<String>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeTagsGetPinned(vaultOnly), ListSerializer(String.serializer()))
    }

    suspend fun setPinnedTags(tags: List<String>, vaultOnly: Boolean): Result<List<String>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val payload = json.encodeToString(ListSerializer(String.serializer()), tags)
        decodeEnvelope(SujiBridge.nativeTagsSetPinned(payload, vaultOnly), ListSerializer(String.serializer()))
    }

    suspend fun renameTag(
        oldTag: String,
        newTag: String,
        includeChildren: Boolean,
        vaultOnly: Boolean
    ): Result<TagMutationResult> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(
            SujiBridge.nativeTagsRename(oldTag, newTag, includeChildren, vaultOnly),
            TagMutationResult.serializer()
        )
    }

    suspend fun deleteTag(
        tag: String,
        includeChildren: Boolean,
        vaultOnly: Boolean
    ): Result<TagMutationResult> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(
            SujiBridge.nativeTagsDelete(tag, includeChildren, vaultOnly),
            TagMutationResult.serializer()
        )
    }

    suspend fun setPrivacy(id: String, privacy: String): Result<NoteMetadata> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesSetPrivacy(id, privacy), NoteMetadata.serializer())
    }

    suspend fun importMarkdown(path: String, category: String = ""): Result<Note> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesImportMarkdown(path, category), Note.serializer())
    }

    suspend fun exportMarkdown(id: String, destPath: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeNotesExportMarkdown(id, destPath), Boolean.serializer())
    }

    suspend fun listSnapshots(noteId: String): Result<List<NoteSnapshotMeta>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSnapshotsList(noteId), ListSerializer(NoteSnapshotMeta.serializer()))
    }

    suspend fun getSnapshot(noteId: String, snapshotId: String): Result<NoteSnapshot> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSnapshotsGet(noteId, snapshotId), NoteSnapshot.serializer())
    }

    suspend fun restoreSnapshot(
        noteId: String,
        snapshotId: String,
        suppressBroadcast: Boolean = true
    ): Result<Note> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val raw = if (suppressBroadcast) {
            SujiBridge.withLocalNotesChangedSuppressed { SujiBridge.nativeSnapshotsRestore(noteId, snapshotId) }
        } else {
            SujiBridge.nativeSnapshotsRestore(noteId, snapshotId)
        }
        decodeEnvelope(raw, Note.serializer())
    }

    suspend fun listCategories(): Result<List<String>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeCategoriesList(), ListSerializer(String.serializer()))
    }

    suspend fun createCategory(name: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeCategoriesCreate(name), Boolean.serializer())
    }

    suspend fun renameCategory(oldName: String, newName: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeCategoriesRename(oldName, newName), Boolean.serializer())
    }

    suspend fun deleteCategory(name: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeCategoriesDelete(name), Boolean.serializer())
    }

    // =========================================================================
    // 媒体与附件（零 Base64 直通）
    // =========================================================================

    suspend fun saveImageBytes(noteId: String, extension: String, bytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeImagesSaveBytes(noteId, extension, bytes), String.serializer())
        }

    suspend fun saveImageFromPath(noteId: String, filePath: String): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeImagesSaveFromPath(noteId, filePath), String.serializer())
        }

    suspend fun cleanUnusedImages(noteId: String, content: String): Result<Int> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(
                SujiBridge.nativeImagesCleanUnused(noteId, content),
                ListSerializer(String.serializer())
            ).map { removed ->
                if (removed.isNotEmpty()) {
                    mediaResolver.invalidatePaths(removed)
                    mediaResolver.invalidateForNote(noteId)
                }
                removed.size
            }
        }

    suspend fun cleanAllUnusedImages(): Result<CleanAllUnusedImagesResult> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(
                SujiBridge.nativeImagesCleanAllUnused(),
                CleanAllUnusedImagesResult.serializer()
            ).onSuccess { res ->
                if (res.removedCount > 0 || res.removedOrphanDirs > 0) {
                    mediaResolver.clear()
                }
            }
        }

    suspend fun saveAudioBytes(noteId: String, extension: String, bytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeAudioSaveBytes(noteId, extension, bytes), String.serializer())
        }

    suspend fun saveAudioFromPath(noteId: String, filePath: String): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeAudioSaveFromPath(noteId, filePath), String.serializer())
        }

    suspend fun saveOriginalImage(name: String, bytes: ByteArray): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeAttachmentsSaveOriginal(name, bytes), String.serializer())
        }

    suspend fun restoreOriginalImage(name: String): ByteArray? = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeAttachmentsRestoreOriginal(name)
    }

    suspend fun saveImageAnnotations(name: String, json: String): Result<String> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeAttachmentsSaveAnnotations(name, json), String.serializer())
        }

    suspend fun loadImageAnnotations(name: String): String? = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeAttachmentsLoadAnnotations(name)
    }

    suspend fun deleteImageAnnotations(name: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            ensureInitialized()
            decodeEnvelope(SujiBridge.nativeAttachmentsDeleteAnnotations(name), Boolean.serializer())
        }

    // =========================================================================
    // 配置与全量备份
    // =========================================================================

    suspend fun loadConfig(): Result<AppConfig> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeConfigGet(), AppConfig.serializer())
    }

    suspend fun saveConfig(config: AppConfig): Result<AppConfig> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val raw = json.encodeToString(AppConfig.serializer(), config)
        decodeEnvelope(SujiBridge.nativeConfigSave(raw), AppConfig.serializer())
    }

    suspend fun exportBackupZip(destPath: String = ""): Result<BackupExportResult> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeBackupExport(destPath), BackupExportResult.serializer())
    }

    // =========================================================================
    // 局域网加密同步
    // =========================================================================

    suspend fun getSyncSettings(): Result<SyncSettings> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncGetSettings(), SyncSettings.serializer())
    }

    suspend fun setSyncEnabled(enabled: Boolean): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncSetEnabled(enabled), Boolean.serializer())
    }

    suspend fun setSyncDebounce(ms: Long): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncSetDebounce(ms), Boolean.serializer())
    }

    suspend fun setSyncFallbackPollSecs(secs: Long): Result<Long> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncSetFallbackPoll(secs), Long.serializer())
    }

    suspend fun notifySyncResume(reason: String): Result<Boolean> = withContext(Dispatchers.IO) {
        if (!initialized) return@withContext Result.success(false)
        decodeEnvelope(SujiBridge.nativeSyncNotifyResume(reason), Boolean.serializer())
    }

    suspend fun triggerSync(): Result<ParsedSyncResult> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val raw = SujiBridge.nativeSyncTrigger()
        runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            root["err"]?.let { err ->
                val msg = err.jsonObject["message"]?.jsonPrimitive?.content ?: "同步失败"
                error(msg)
            }
            parseSyncResultJson(root["ok"].toString())
        }
    }

    suspend fun generatePairCode(): Result<String> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncGeneratePairCode(), String.serializer())
    }

    suspend fun pairWithCode(code: String): Result<String> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncPair(code), String.serializer())
    }

    suspend fun isSyncPaired(): Boolean = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeSyncIsPaired()
    }

    suspend fun getSyncDeviceId(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeSyncDeviceId()
    }

    suspend fun getSyncDeviceName(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeSyncDeviceName()
    }

    suspend fun setSyncDeviceName(name: String): Result<String> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncSetDeviceName(name), String.serializer())
    }

    suspend fun getTrustedDevices(): Result<List<TrustedDeviceInfo>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(
            SujiBridge.nativeSyncTrustedDeviceInfos(),
            ListSerializer(TrustedDeviceInfo.serializer())
        )
    }

    suspend fun renamePeer(peerId: String, alias: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncRenamePeer(peerId, alias), Boolean.serializer())
    }

    suspend fun untrustDevice(peerId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncUntrustDevice(peerId), Boolean.serializer())
    }

    suspend fun getSyncRecentLogs(limit: Int = 50): Result<List<DiagEntry>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        decodeEnvelope(SujiBridge.nativeSyncRecentLogs(limit), ListSerializer(DiagEntry.serializer()))
    }

    suspend fun getDiagnosticsReport(): String = withContext(Dispatchers.IO) {
        ensureInitialized()
        SujiBridge.nativeDiagnosticsReport()
    }

    fun logInfo(msg: String) {
        if (initialized) SujiBridge.nativeLog("info", msg)
    }

    fun logError(msg: String) {
        if (initialized) SujiBridge.nativeLog("error", msg)
    }

    /**
     * 1:1 对齐 Rust `SyncResult` (`#[serde(tag = "status", rename_all = "snake_case")]`) 协议解析，
     * 完整识别全部 8 种状态与附件补齐计数。
     */
    fun parseSyncResultJson(payload: String): ParsedSyncResult =
        Companion.parseSyncResultJson(payload)

    private fun <T> decodeEnvelope(
        raw: String,
        serializer: kotlinx.serialization.KSerializer<T>
    ): Result<T> {
        return runCatching {
            val env = json.decodeFromString(CoreEnvelope.serializer(serializer), raw)
            if (env.err != null) {
                throw IllegalStateException("${env.err.code}: ${env.err.message}")
            }
            env.ok ?: throw IllegalStateException("empty core response")
        }
    }

    companion object {
        private const val PREFS_NAME = "suji_native_prefs"
        private val staticJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * 1:1 对齐 Rust `SyncResult` (`#[serde(tag = "status", rename_all = "snake_case")]`) 协议解析，
         * 完整识别全部 8 种状态与附件补齐计数。
         */
        fun parseSyncResultJson(payload: String): ParsedSyncResult {
            return runCatching {
                val elem = staticJson.parseToJsonElement(payload)
                if (elem is JsonPrimitive) {
                    return when (elem.content) {
                        "up_to_date", "UpToDate", "upToDate" -> ParsedSyncResult("up_to_date")
                        "no_peer", "NoPeer", "noPeer" -> ParsedSyncResult("no_peer")
                        "disabled", "Disabled" -> ParsedSyncResult("disabled")
                        "skipped", "Skipped", "Busy", "busy" -> ParsedSyncResult("skipped")
                        else -> ParsedSyncResult("failed", message = elem.content)
                    }
                }
                val obj = elem.jsonObject
                val tag = obj["status"]?.jsonPrimitive?.content ?: obj["kind"]?.jsonPrimitive?.content
                if (tag != null) {
                    return when (tag) {
                        "completed" -> ParsedSyncResult(
                            status = "completed",
                            pushed = obj["pushed"]?.jsonPrimitive?.intOrNull ?: 0,
                            pulled = obj["pulled"]?.jsonPrimitive?.intOrNull ?: 0,
                            merged = obj["merged"]?.jsonPrimitive?.intOrNull ?: 0,
                            conflicts = obj["conflicts"]?.jsonPrimitive?.intOrNull ?: 0,
                            attachmentsPulled = obj["attachments_pulled"]?.jsonPrimitive?.intOrNull
                                ?: obj["attachmentsPulled"]?.jsonPrimitive?.intOrNull ?: 0,
                            attachmentsPushed = obj["attachments_pushed"]?.jsonPrimitive?.intOrNull
                                ?: obj["attachmentsPushed"]?.jsonPrimitive?.intOrNull ?: 0
                        )
                        "up_to_date", "upToDate" -> ParsedSyncResult("up_to_date")
                        "no_peer", "noPeer" -> ParsedSyncResult("no_peer")
                        "disabled" -> ParsedSyncResult("disabled")
                        "skipped", "busy" -> ParsedSyncResult(
                            status = "skipped",
                            message = obj["reason"]?.jsonPrimitive?.content
                                ?: obj["message"]?.jsonPrimitive?.content.orEmpty()
                        )
                        "not_trusted", "notTrusted" -> ParsedSyncResult(
                            status = "not_trusted",
                            message = obj["reason"]?.jsonPrimitive?.content
                                ?: obj["message"]?.jsonPrimitive?.content.orEmpty()
                        )
                        "aborted" -> ParsedSyncResult(
                            status = "aborted",
                            message = obj["reason"]?.jsonPrimitive?.content
                                ?: obj["message"]?.jsonPrimitive?.content.orEmpty()
                        )
                        "failed", "error" -> ParsedSyncResult(
                            status = "failed",
                            phase = obj["phase"]?.jsonPrimitive?.content.orEmpty(),
                            message = obj["reason"]?.jsonPrimitive?.content
                                ?: obj["message"]?.jsonPrimitive?.content
                                ?: "同步失败"
                        )
                        else -> ParsedSyncResult(
                            status = "failed",
                            message = obj["reason"]?.jsonPrimitive?.content
                                ?: obj["message"]?.jsonPrimitive?.content
                                ?: tag
                        )
                    }
                }
                when {
                    obj.containsKey("Completed") -> {
                        val inner = obj["Completed"] as? JsonObject
                        ParsedSyncResult(
                            status = "completed",
                            pushed = inner?.get("pushed")?.jsonPrimitive?.intOrNull ?: 0,
                            pulled = inner?.get("pulled")?.jsonPrimitive?.intOrNull ?: 0,
                            merged = inner?.get("merged")?.jsonPrimitive?.intOrNull ?: 0,
                            conflicts = inner?.get("conflicts")?.jsonPrimitive?.intOrNull ?: 0,
                            attachmentsPulled = inner?.get("attachments_pulled")?.jsonPrimitive?.intOrNull ?: 0,
                            attachmentsPushed = inner?.get("attachments_pushed")?.jsonPrimitive?.intOrNull ?: 0
                        )
                    }
                    obj.containsKey("Failed") -> {
                        val inner = obj["Failed"] as? JsonObject
                        ParsedSyncResult(
                            status = "failed",
                            phase = inner?.get("phase")?.jsonPrimitive?.content.orEmpty(),
                            message = inner?.get("reason")?.jsonPrimitive?.content ?: obj["Failed"]?.toString().orEmpty()
                        )
                    }
                    else -> ParsedSyncResult("failed", message = "同步结果格式无法识别")
                }
            }.getOrElse { ParsedSyncResult("failed", message = it.message ?: "同步结果解析失败") }
        }
    }
}
