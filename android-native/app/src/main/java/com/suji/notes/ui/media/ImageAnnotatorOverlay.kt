package com.suji.notes.ui.media

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suji.notes.R
import com.suji.notes.core.SujiRepository
import com.suji.notes.core.sujiString
import com.suji.notes.ui.state.ImageAnnotateRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val StudioBg = Color(0xFF0E100F)

internal data class AnnotatorToastStrings(
    val loadFailed: String,
    val saved: String,
    val saveFailed: String,
    val restoredStay: String,
    val restoreFailed: String
)

internal interface AnnotatorPersistenceBackend {
    suspend fun loadOriginalBytes(): ByteArray?
    suspend fun loadAnnotationDoc(): DecodedAnnotationDoc? = null
    suspend fun loadBaseBytes(baseKey: String): ByteArray? = null
    suspend fun persistAnnotatedPng(payload: AnnotatorSavePayload): Result<String>
}

@Stable
internal class AnnotatorSessionState(
    val sourceFile: File,
    private val appContext: Context,
    private val backend: AnnotatorPersistenceBackend,
    private val scope: CoroutineScope,
    private val msgs: AnnotatorToastStrings,
    private val onSavedResult: (String) -> Unit,
    private val onDismiss: () -> Unit,
    private val onToast: (String) -> Unit
) {
    var baseBitmap by mutableStateOf<Bitmap?>(null)
    var cachedOriginalBytes by mutableStateOf<ByteArray?>(null)
    var loading by mutableStateOf(true)
    var busy by mutableStateOf(false)
    var initialObjects by mutableStateOf<List<AnnotatorObject>>(emptyList())
    var initialRotationSteps by mutableIntStateOf(0)
    var loadedFromOriginal by mutableStateOf(false)
    var canvasBaseKey by mutableStateOf<String?>(null)
    var history by mutableStateOf(AnnotatorHistory())
    var selectedId by mutableStateOf<String?>(null)
    var activeTool by mutableStateOf(AnnotatorSpec.DEFAULT_TOOL)
    var toolUsage by mutableStateOf<Map<AnnotatorTool, Int>>(emptyMap())
    var keepLocked by mutableStateOf(false)
    var activeColorArgb by mutableIntStateOf(AnnotatorSpec.PALETTE_ARGB.first())
    var widthIndex by mutableIntStateOf(1)
    var viewport by mutableStateOf(ViewportTransform())
    var rotationSteps by mutableIntStateOf(0)
    var restoredDirty by mutableStateOf(false)
    var cropActive by mutableStateOf(false)
    var cropRect by mutableStateOf(NormalizedRect(0.08f, 0.08f, 0.92f, 0.92f))
    var textEditReq by mutableStateOf<TextEditRequest?>(null)
    var showDiscardDialog by mutableStateOf(false)

    val hasAnyDirty: Boolean
        get() = history.present != initialObjects ||
            (rotationSteps % 4) != (initialRotationSteps % 4) ||
            cropActive ||
            restoredDirty

    suspend fun loadInitial() {
        loading = true
        toolUsage = withContext(Dispatchers.IO) { AnnotatorToolOrder.loadFromPrefs(appContext) }
        val origBytes = backend.loadOriginalBytes()
        cachedOriginalBytes = origBytes
        val doc = backend.loadAnnotationDoc()
        if (doc != null && (doc.objects.isNotEmpty() || doc.rotationSteps % 4 != 0)) {
            val baseBytes = doc.baseKey?.let { backend.loadBaseBytes(it) } ?: origBytes
            val decodedBase = baseBytes?.let { AnnotatorBitmapIo.decodeBytesWithLimit(it) }
            if (decodedBase != null) {
                baseBitmap = AnnotatorBitmapIo.rotateBitmapCwSteps(decodedBase, doc.rotationSteps)
                initialObjects = doc.objects
                initialRotationSteps = doc.rotationSteps
                history = AnnotatorHistory(present = doc.objects)
                rotationSteps = doc.rotationSteps
                loadedFromOriginal = true
                canvasBaseKey = doc.baseKey
                loading = false
                return
            }
        }
        val bmp = AnnotatorBitmapIo.decodeBitmapWithExif(sourceFile)
        if (bmp == null) { onToast(msgs.loadFailed); onDismiss(); return }
        baseBitmap = bmp
        loading = false
    }

    fun dispose() {
        baseBitmap?.let { if (!it.isRecycled) it.recycle() }
        baseBitmap = null
    }

    fun swapBitmapSafely(next: Bitmap) {
        val prev = baseBitmap
        baseBitmap = next
        if (prev != null && prev !== next && !prev.isRecycled) {
            scope.launch { delay(64L); if (!prev.isRecycled) prev.recycle() }
        }
    }

    fun requestBack() {
        if (busy) return
        when {
            cropActive -> cropActive = false
            activeTool != AnnotatorTool.SELECT -> { activeTool = AnnotatorTool.SELECT; selectedId = null }
            hasAnyDirty -> showDiscardDialog = true
            else -> onDismiss()
        }
    }

    fun requestCancel() {
        if (!busy) { if (hasAnyDirty) showDiscardDialog = true else onDismiss() }
    }

    fun rotate90() {
        val bmp = baseBitmap ?: return
        if (busy) return
        busy = true
        scope.launch {
            swapBitmapSafely(AnnotatorBitmapIo.rotateBitmap90Cw(bmp))
            history = history.mapAll(AnnotatorSpec::rotateObjects90Cw)
            rotationSteps = (rotationSteps + 1) % 4
            viewport = ViewportTransform()
            cropRect = NormalizedRect(0.08f, 0.08f, 0.92f, 0.92f)
            busy = false
        }
    }

    /** 恢复原图：原地刷新画布底图并停留在标注工作台，绝不直接退出。 */
    fun restoreOriginalInPlace() {
        val orig = cachedOriginalBytes ?: return
        if (busy) return
        busy = true
        scope.launch {
            val decoded = AnnotatorBitmapIo.decodeBytesWithLimit(orig)
            if (decoded == null) { onToast(msgs.restoreFailed); busy = false; return@launch }
            swapBitmapSafely(decoded)
            history = AnnotatorHistory()
            selectedId = null; rotationSteps = 0; cropActive = false
            loadedFromOriginal = true; canvasBaseKey = null
            viewport = ViewportTransform(); restoredDirty = true; busy = false
            onToast(msgs.restoredStay)
        }
    }

    fun saveAndClose() {
        val bmp = baseBitmap ?: return
        if (busy) return
        if (!hasAnyDirty) { onDismiss(); return }
        busy = true
        scope.launch {
            runCatching {
                val croppedNow = cropActive
                val png = AnnotatorBitmapIo.renderFinalPng(bmp, history.present, if (croppedNow) cropRect else null)
                backend.persistAnnotatedPng(
                    AnnotatorSavePayload(
                        sourceFile = sourceFile,
                        cachedOriginalBytes = cachedOriginalBytes,
                        pngBytes = png,
                        objects = history.present,
                        rotationSteps = rotationSteps,
                        cropped = croppedNow,
                        loadedFromOriginal = loadedFromOriginal,
                        canvasBaseKey = canvasBaseKey
                    )
                ).getOrThrow()
            }.onSuccess { savedTarget ->
                onSavedResult(savedTarget); onToast(msgs.saved); onDismiss()
            }.onFailure { err ->
                busy = false; onToast("${msgs.saveFailed}：${err.message.orEmpty()}")
            }
        }
    }

    fun applyColor(argb: Int) {
        activeColorArgb = argb
        val sid = selectedId ?: return
        history = history.commit(history.present.map { if (it.id == sid) it.copy(colorArgb = argb) else it })
    }

    fun applyWidthIndex(idx: Int) {
        widthIndex = idx
        val wf = AnnotatorSpec.WIDTH_PRESETS[idx]
        val sid = selectedId ?: return
        history = history.commit(history.present.map { if (it.id == sid) it.copy(widthFraction = wf) else it })
    }

    fun recordToolUsage(tool: AnnotatorTool) {
        if (!tool.isDrawingTool) return
        val next = AnnotatorToolOrder.incrementUsage(toolUsage, tool)
        toolUsage = next
        val nextCount = next[tool] ?: return
        AnnotatorToolOrder.saveToolCount(appContext, tool, nextCount)
    }

    fun addNewObject(created: AnnotatorObject) {
        history = history.push(created)
        recordToolUsage(created.tool)
        val nextTool = AnnotatorSpec.toolAfterDraw(activeTool, keepLocked)
        activeTool = nextTool
        selectedId = if (nextTool == AnnotatorTool.SELECT) created.id else null
    }

    fun confirmTextEdit(text: String, textBg: Boolean) {
        val req = textEditReq ?: return
        textEditReq = null
        if (req.editingObjectId != null) {
            val next = if (text.isNotEmpty()) {
                history.present.map { if (it.id == req.editingObjectId) it.copy(text = text, textBg = textBg) else it }
            } else history.present.filterNot { it.id == req.editingObjectId }
            history = history.commit(next)
            selectedId = if (text.isNotEmpty()) req.editingObjectId else null
            activeTool = AnnotatorTool.SELECT
        } else if (text.isNotEmpty()) {
            val obj = AnnotatorObject(
                tool = AnnotatorTool.TEXT, colorArgb = activeColorArgb,
                widthFraction = AnnotatorSpec.WIDTH_PRESETS[widthIndex],
                points = listOf(req.anchor), text = text, textBg = textBg
            )
            history = history.push(obj)
            recordToolUsage(AnnotatorTool.TEXT)
            if (keepLocked) selectedId = null else { selectedId = obj.id; activeTool = AnnotatorTool.SELECT }
        } else if (!keepLocked) {
            activeTool = AnnotatorTool.SELECT
        }
    }
}

/**
 * 全屏暗室图片标注工作台（1:1 复刻 v3.2.2 `ImageEditor.tsx`）：
 * - 根层与所有禁用态按钮严格消费触摸，彻底杜绝点击穿透到底层 `EditorTopBar`；
 * - 默认「选择」模式，支持双指缩放、单指拖图、点选拖动/缩放标注、实时改色改粗细、连续锁定、旋转、裁剪与原地恢复原图。
 */
@Composable
fun ImageAnnotatorOverlay(
    request: ImageAnnotateRequest?,
    repo: SujiRepository,
    onImageReplaced: (oldRef: String, newRef: String) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    var cached by remember { mutableStateOf<ImageAnnotateRequest?>(null) }
    if (request != null) cached = request

    AnimatedVisibility(visible = request != null, enter = fadeIn(tween(180)), exit = fadeOut(tween(150))) {
        val active = cached ?: return@AnimatedVisibility
        val backend = remember(active.noteId, active.imageRef, repo) {
            object : AnnotatorPersistenceBackend {
                override suspend fun loadOriginalBytes(): ByteArray? =
                    AnnotatorBitmapIo.restoreOriginalBytes(repo, active.imageRef)

                override suspend fun loadAnnotationDoc(): DecodedAnnotationDoc? =
                    AnnotationDocCodec.loadAnnotationDoc(repo, active.imageRef)

                override suspend fun loadBaseBytes(baseKey: String): ByteArray? =
                    AnnotationDocCodec.loadBaseBytes(repo, baseKey)

                override suspend fun persistAnnotatedPng(payload: AnnotatorSavePayload): Result<String> =
                    AnnotationDocCodec.saveAnnotatedWithSidecar(repo, active.noteId, active.imageRef, payload)
            }
        }
        ImageAnnotatorStudioBody(
            sessionKey = active.imageRef,
            sourceFile = repo.resolveMediaFile(active.imageRef),
            backend = backend,
            onSavedResult = { newRef -> onImageReplaced(active.imageRef, newRef) },
            onDismiss = onDismiss,
            onToast = onToast
        )
    }
}

/**
 * 独立文件版暗室标注工作台（供悬浮球截图速记复用与笔记内 100% 同一套标注系统）：
 * - 完整支持选择/移动/缩放、双指缩放、9 工具（含文字底色卡/序号①②③/真马赛克）、连续锁定、旋转、裁剪与原地恢复原图。
 */
@Composable
fun StandaloneImageAnnotatorStudio(
    sourceFile: File,
    originalFile: File?,
    outputDir: File,
    onSavedFile: (savedPath: String, originalPath: String?) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val effectiveOriginalPath = remember(sourceFile.absolutePath, originalFile?.absolutePath) {
        originalFile?.takeIf { it.isFile }?.absolutePath ?: sourceFile.absolutePath
    }
    val backend = remember(sourceFile.absolutePath, originalFile?.absolutePath, outputDir.absolutePath) {
        object : AnnotatorPersistenceBackend {
            override suspend fun loadOriginalBytes(): ByteArray? = withContext(Dispatchers.IO) {
                originalFile?.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
            }

            override suspend fun persistAnnotatedPng(payload: AnnotatorSavePayload): Result<String> =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val outFile = File(outputDir, "float_edit_${System.currentTimeMillis()}.png")
                        outFile.writeBytes(payload.pngBytes)
                        outFile.absolutePath
                    }
                }
        }
    }
    ImageAnnotatorStudioBody(
        sessionKey = sourceFile.absolutePath,
        sourceFile = sourceFile,
        backend = backend,
        onSavedResult = { savedPath -> onSavedFile(savedPath, effectiveOriginalPath) },
        onDismiss = onDismiss,
        onToast = onToast
    )
}

@Composable
private fun ImageAnnotatorStudioBody(
    sessionKey: String,
    sourceFile: File,
    backend: AnnotatorPersistenceBackend,
    onSavedResult: (String) -> Unit,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val msgs = AnnotatorToastStrings(
        loadFailed = sujiString(R.string.tr_annotator_load_failed),
        saved = sujiString(R.string.tr_annotator_saved),
        saveFailed = sujiString(R.string.tr_annotator_save_failed),
        restoredStay = sujiString(R.string.tr_annotator_restored_stay),
        restoreFailed = sujiString(R.string.tr_annotator_restore_failed)
    )
    val s = remember(sessionKey) {
        AnnotatorSessionState(sourceFile, appContext, backend, scope, msgs, onSavedResult, onDismiss, onToast)
    }
    val orderedTools = remember(s.toolUsage) { AnnotatorToolOrder.orderedTools(s.toolUsage) }

    LaunchedEffect(s) { s.loadInitial() }
    DisposableEffect(s) { onDispose { s.dispose() } }
    BackHandler(onBack = s::requestBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(StudioBg)
            .clickable(remember { MutableInteractionSource() }, null) {}
    ) {
        AnnotatorTopBar(
            canUndo = s.history.canUndo && !s.busy,
            canRedo = s.history.canRedo && !s.busy,
            canDelete = s.selectedId != null && !s.busy && !s.cropActive,
            cropActive = s.cropActive,
            hasBackup = s.cachedOriginalBytes != null,
            busy = s.busy,
            hasChanges = s.hasAnyDirty,
            onCancel = s::requestCancel,
            onUndo = { s.history = s.history.undo(); s.selectedId = null },
            onRedo = { s.history = s.history.redo(); s.selectedId = null },
            onDeleteSelected = {
                s.selectedId?.let { id -> s.history = s.history.commit(s.history.present.filterNot { it.id == id }); s.selectedId = null }
            },
            onRotate = s::rotate90,
            onToggleCrop = { s.cropActive = !s.cropActive; s.selectedId = null },
            onRestoreOriginal = s::restoreOriginalInPlace,
            onSave = s::saveAndClose
        )
        AnnotatorHintStrip(s.activeTool, s.keepLocked, s.cropActive, { s.viewport.scale }, { s.viewport = ViewportTransform() }) { s.cropActive = false }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), Alignment.Center) {
            val bmp = s.baseBitmap
            if (s.loading || bmp == null || bmp.isRecycled) {
                CircularProgressIndicator(color = Color.White.copy(alpha = 0.85f), strokeWidth = 2.dp)
            } else {
                ImageAnnotatorCanvas(
                    baseBitmap = bmp, objects = s.history.present, selectedId = s.selectedId,
                    activeTool = s.activeTool, activeColorArgb = s.activeColorArgb,
                    activeWidthFraction = AnnotatorSpec.WIDTH_PRESETS[s.widthIndex],
                    cropActive = s.cropActive, readCropRect = { s.cropRect }, readViewport = { s.viewport },
                    onViewportChange = { s.viewport = it }, onSelectObject = { s.selectedId = it },
                    onCommitObjects = { next, sel -> s.history = s.history.commit(next); s.selectedId = sel },
                    onAddNewObject = s::addNewObject,
                    onCropRectChange = { s.cropRect = it },
                    onRequestTextEdit = { s.textEditReq = it }
                )
            }
        }
        AnnotatorBottomToolbar(
            activeTool = s.activeTool, activeColorArgb = s.activeColorArgb, widthIndex = s.widthIndex, keepLocked = s.keepLocked,
            orderedTools = orderedTools,
            onSelectTool = { t -> s.cropActive = false; if (t != AnnotatorTool.SELECT) s.selectedId = null; s.activeTool = t },
            onSelectColor = s::applyColor,
            onSelectWidthIndex = s::applyWidthIndex,
            onToggleLock = { s.keepLocked = !s.keepLocked }
        )
    }

    AnnotatorTextLabelDialog(
        request = s.textEditReq,
        onDismiss = { s.textEditReq = null; if (!s.keepLocked) s.activeTool = AnnotatorSpec.toolAfterDraw(s.activeTool, false) },
        onConfirm = s::confirmTextEdit
    )
    if (s.showDiscardDialog) AnnotatorDiscardDialog({ s.showDiscardDialog = false }, { s.showDiscardDialog = false; onDismiss() })
}
