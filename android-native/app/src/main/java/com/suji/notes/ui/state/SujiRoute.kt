package com.suji.notes.ui.state

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.TransformOrigin

/**
 * 卡片打开笔记时的归一化屏幕象限锚点（钳位至 `0.15f..0.85f` 防极端边缘过度拉伸）。
 */
@Immutable
data class EditorAnchorOrigin(
    val pivotFractionX: Float = 0.5f,
    val pivotFractionY: Float = 0.5f
) {
    fun toTransformOrigin(): TransformOrigin = TransformOrigin(pivotFractionX, pivotFractionY)

    companion object {
        val Center = EditorAnchorOrigin()
        const val MIN_PIVOT = 0.15f
        const val MAX_PIVOT = 0.85f

        fun fromCardCenter(
            centerX: Float,
            centerY: Float,
            viewportWidth: Float,
            viewportHeight: Float
        ): EditorAnchorOrigin {
            if (viewportWidth <= 0f || viewportHeight <= 0f) return Center
            return EditorAnchorOrigin(
                pivotFractionX = (centerX / viewportWidth).coerceIn(MIN_PIVOT, MAX_PIVOT),
                pivotFractionY = (centerY / viewportHeight).coerceIn(MIN_PIVOT, MAX_PIVOT)
            )
        }
    }
}

@Immutable
data class SujiToastState(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null
)

/**
 * 素记顶层导航路由与弹层状态定义（严格按领域收口，避免巨石 ViewModel）。
 */
sealed interface SujiRoute {
    /**
     * 导航级身份键：草稿首次落盘原地回填 `noteId` 时保持同一 `sessionKey`，
     * 防止根导航壳误判为“切页”而强制清焦并收起正在输入标题/正文的软键盘。
     */
    val navigationKey: Any
        get() = when (this) {
            is Editor -> "editor:$sessionKey"
            else -> this
        }

    data object Home : SujiRoute
    data class Editor(
        val noteId: String,
        val draftKind: String = "markdown",
        val draftCategory: String = "",
        val draftInVault: Boolean = false,
        val sessionKey: Long = 0L,
        val anchor: EditorAnchorOrigin = EditorAnchorOrigin.Center
    ) : SujiRoute {
        val isUnsavedDraft: Boolean get() = noteId.isBlank()
    }
    data object Trash : SujiRoute
    data object Settings : SujiRoute
    data object About : SujiRoute
    data object CategoryBrowser : SujiRoute
}

enum class VaultDialogMode {
    UNLOCK,
    SET_PIN,
    CHANGE_PIN
}

sealed interface PendingVaultAction {
    data object None : PendingVaultAction
    data object EnterVault : PendingVaultAction
    data class MoveNoteToVault(val noteId: String) : PendingVaultAction
}

data class ImageAnnotateRequest(
    val noteId: String,
    val imageRef: String
)
