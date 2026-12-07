package com.suji.notes

import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 悬浮速记键盘上方轻量横向快捷编辑栏控制器：
 * - 提供 `- [ ] 待办`（高亮胶囊）、`B`、`I`、`H`、`•`、`1.`、`❝`、`<>`、`—` 与右侧「收键」按钮；
 * - 仅在标题/正文获焦或软键盘可见时显示，切回列表、失焦或点击「收键」自动隐藏；
 * - 按钮全部不可获焦（`isFocusable = false`），绝不抢夺输入框焦点或破坏中文拼音 `composition`。
 */
internal class FloatingNoteFormatBarController(
  private val context: Context,
  palette: FloatingThemePalette,
) {
  private val density = context.resources.displayMetrics.density
  private fun dp(v: Float): Int = (v * density).toInt()

  val rootView: LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.VERTICAL
    visibility = View.GONE
  }

  private var cardFrame: View? = null
  private var titleInput: EditText? = null
  private var bodyInput: EditText? = null
  private var isEditorPage: () -> Boolean = { true }
  private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
  private var lastImeVisible = false
  private val visibleRect = Rect()

  init {
    rootView.addView(
      View(context).apply { setBackgroundColor(palette.paperDeep) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f).coerceAtLeast(1)),
    )

    val barRow = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(0, dp(5f), dp(14f), dp(4f))
    }

    val chipsRow = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }

    fun makeKey(
      label: String,
      highlighted: Boolean = false,
      bold: Boolean = false,
      italic: Boolean = false,
      rightMarginDp: Float = 5f,
      onClick: () -> Unit,
    ): TextView {
      val chipBg = if (highlighted) palette.accentMist else palette.paperWarm
      val chipFg = if (highlighted) palette.accent else palette.inkSoft
      val strokeColor = if (highlighted) (palette.accent and 0x00FFFFFF) or 0x44000000 else palette.paperDeep
      return TextView(context).apply {
        text = label
        setTextColor(chipFg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (highlighted) 11.5f else 12f)
        setTypeface(
          Typeface.DEFAULT,
          when {
            bold || highlighted -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
          },
        )
        gravity = Gravity.CENTER
        isSingleLine = true
        isFocusable = false
        isFocusableInTouchMode = false
        setPadding(dp(if (highlighted) 9f else 8f), dp(4f), dp(if (highlighted) 9f else 8f), dp(4f))
        background = GradientDrawable().apply {
          setColor(chipBg)
          cornerRadius = dp(8f).toFloat()
          setStroke(dp(0.8f).coerceAtLeast(1), strokeColor)
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.WRAP_CONTENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
          rightMargin = dp(rightMarginDp)
        }
      }
    }

    chipsRow.addView(makeKey("- [ ] 待办", highlighted = true) { applyFormat(FloatingFormatAction.TODO) })
    chipsRow.addView(makeKey("B", bold = true) { applyFormat(FloatingFormatAction.BOLD) })
    chipsRow.addView(makeKey("I", italic = true) { applyFormat(FloatingFormatAction.ITALIC) })
    chipsRow.addView(makeKey("H", bold = true) { applyFormat(FloatingFormatAction.HEADING) })
    chipsRow.addView(makeKey("•") { applyFormat(FloatingFormatAction.UL) })
    chipsRow.addView(makeKey("1.") { applyFormat(FloatingFormatAction.OL) })
    chipsRow.addView(makeKey("❝") { applyFormat(FloatingFormatAction.QUOTE) })
    chipsRow.addView(makeKey("<>") { applyFormat(FloatingFormatAction.CODE) })
    chipsRow.addView(makeKey("—", rightMarginDp = 2f) { applyFormat(FloatingFormatAction.HR) })

    val scroll = HorizontalScrollView(context).apply {
      isHorizontalScrollBarEnabled = false
      isFocusable = false
      isFocusableInTouchMode = false
      addView(
        chipsRow,
        FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT,
          FrameLayout.LayoutParams.WRAP_CONTENT,
        ),
      )
    }
    barRow.addView(scroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val hideKeyBtn = TextView(context).apply {
      text = "收键"
      setTextColor(palette.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = Typeface.DEFAULT_BOLD
      gravity = Gravity.CENTER
      isSingleLine = true
      isFocusable = false
      isFocusableInTouchMode = false
      setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
      background = GradientDrawable().apply {
        setColor(palette.accentMist)
        cornerRadius = dp(8f).toFloat()
      }
      setOnClickListener { hideKeyboardAndClearFocus() }
    }
    barRow.addView(
      hideKeyBtn,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply {
        leftMargin = dp(6f)
      },
    )

    rootView.addView(
      barRow,
      LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
      ),
    )
  }

  fun attachToCard(
    cardFrame: View,
    titleInput: EditText,
    bodyInput: EditText,
    isEditorPage: () -> Boolean,
  ) {
    detach()
    this.cardFrame = cardFrame
    this.titleInput = titleInput
    this.bodyInput = bodyInput
    this.isEditorPage = isEditorPage

    val focusWatcher = View.OnFocusChangeListener { _, _ ->
      rootView.post { syncVisibility() }
    }
    titleInput.onFocusChangeListener = focusWatcher
    bodyInput.onFocusChangeListener = focusWatcher
    titleInput.setOnClickListener { syncVisibility() }
    bodyInput.setOnClickListener { syncVisibility() }

    val listener = ViewTreeObserver.OnGlobalLayoutListener {
      val imeNow = isImeVisible(cardFrame)
      val wasVisible = lastImeVisible
      lastImeVisible = imeNow
      if (wasVisible && !imeNow && (titleInput.hasFocus() || bodyInput.hasFocus())) {
        cardFrame.requestFocus()
      }
      syncVisibility()
    }
    globalLayoutListener = listener
    cardFrame.viewTreeObserver.addOnGlobalLayoutListener(listener)
    lastImeVisible = isImeVisible(cardFrame)
    syncVisibility()
  }

  fun detach() {
    val listener = globalLayoutListener
    val frame = cardFrame
    if (listener != null && frame != null && frame.viewTreeObserver.isAlive) {
      frame.viewTreeObserver.removeOnGlobalLayoutListener(listener)
    }
    globalLayoutListener = null
    titleInput?.onFocusChangeListener = null
    bodyInput?.onFocusChangeListener = null
    cardFrame = null
    titleInput = null
    bodyInput = null
  }

  fun syncVisibility(forceHide: Boolean = false) {
    if (forceHide || !isEditorPage()) {
      rootView.visibility = View.GONE
      return
    }
    val frame = cardFrame
    val imeNow = if (frame != null) isImeVisible(frame) else false
    val inputFocused = (titleInput?.hasFocus() == true) || (bodyInput?.hasFocus() == true)
    rootView.visibility = if (imeNow || inputFocused) View.VISIBLE else View.GONE
  }

  private fun applyFormat(action: FloatingFormatAction) {
    val targetBody = bodyInput ?: return
    if (titleInput?.hasFocus() == true || !targetBody.hasFocus()) {
      targetBody.requestFocus()
      val len = targetBody.text?.length ?: 0
      val curStart = targetBody.selectionStart
      if (curStart < 0 || curStart > len) {
        targetBody.setSelection(len)
      }
    }
    FloatingNoteFormatOps.applyToEditText(targetBody, action)
    syncVisibility()
  }

  private fun hideKeyboardAndClearFocus() {
    val frame = cardFrame
    frame?.requestFocus()
    titleInput?.clearFocus()
    bodyInput?.clearFocus()
    val token = frame?.windowToken ?: bodyInput?.windowToken ?: titleInput?.windowToken
    if (token != null) {
      runCatching {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(token, 0)
      }
    }
    lastImeVisible = false
    rootView.visibility = View.GONE
  }

  private fun isImeVisible(anchor: View): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val imeVisible = anchor.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
      if (imeVisible != null) return imeVisible
    }
    anchor.getWindowVisibleDisplayFrame(visibleRect)
    val screenH = context.resources.displayMetrics.heightPixels
    return (screenH - visibleRect.bottom) > dp(120f)
  }
}
