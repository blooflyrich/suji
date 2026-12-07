package com.suji.notes

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.suji.notes.core.QuickNoteDrainResult
import com.suji.notes.core.QuickNoteIngestor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 底部栏手势容器：轻点正常触发内部按钮（截屏/清空/保存），
 * 单指在底部栏横向滑动（右滑回笔记列表 / 左滑回编辑页）直接拦截触发页面切换。
 */
private class SwipeableFooterLayout(
  context: Context,
  private val onSwipeRight: (() -> Unit)? = null,
  private val onSwipeLeft: (() -> Unit)? = null,
) : LinearLayout(context) {
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private val swipeThreshold = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_DIP, 44f, context.resources.displayMetrics
  )
  private var downX = 0f
  private var downY = 0f
  private var swiping = false

  override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
    when (ev.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = ev.rawX
        downY = ev.rawY
        swiping = false
      }
      MotionEvent.ACTION_MOVE -> {
        val dx = ev.rawX - downX
        val dy = ev.rawY - downY
        if (abs(dx) > touchSlop * 1.4f && abs(dx) > abs(dy) * 1.25f) {
          swiping = true
          return true
        }
      }
    }
    return false
  }

  override fun onTouchEvent(ev: MotionEvent): Boolean {
    when (ev.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = ev.rawX
        downY = ev.rawY
        swiping = false
        return true
      }
      MotionEvent.ACTION_MOVE -> {
        val dx = ev.rawX - downX
        val dy = ev.rawY - downY
        if (!swiping && abs(dx) > touchSlop * 1.4f && abs(dx) > abs(dy) * 1.25f) {
          swiping = true
        }
        if (swiping) {
          translationX = (dx * 0.18f).coerceIn(-28f, 28f)
        }
        return true
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        val dx = ev.rawX - downX
        animate().translationX(0f).setDuration(140L).start()
        if (swiping && ev.actionMasked == MotionEvent.ACTION_UP) {
          if (dx >= swipeThreshold && onSwipeRight != null) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onSwipeRight.invoke()
          } else if (dx <= -swipeThreshold && onSwipeLeft != null) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onSwipeLeft.invoke()
          }
        }
        swiping = false
        return true
      }
    }
    return super.onTouchEvent(ev)
  }
}

data class FloatingThemePalette(
  val paper: Int,
  val paperWarm: Int,
  val paperDeep: Int,
  val ink: Int,
  val inkSoft: Int,
  val accent: Int,
  val accentMist: Int,
  val isDark: Boolean,
)

object FloatingBubbleStore {
  private const val PREFS = "floral_floating_bubble"
  private const val KEY_ENABLED = "enabled"
  private const val KEY_TEMP_DISMISSED = "temp_dismissed"
  private const val KEY_POS_X = "pos_x"
  private const val KEY_POS_Y = "pos_y"
  private const val KEY_LAND_ON_RIGHT = "land_on_right"
  private const val KEY_LAND_Y = "land_y"
  private const val KEY_CARD_W = "card_w"
  private const val KEY_CARD_H = "card_h"
  private const val KEY_PENDING = "pending_quick_notes"
  private const val KEY_TH_PAPER = "th_paper"
  private const val KEY_TH_WARM = "th_warm"
  private const val KEY_TH_DEEP = "th_deep"
  private const val KEY_TH_INK = "th_ink"
  private const val KEY_TH_INK_SOFT = "th_ink_soft"
  private const val KEY_TH_ACCENT = "th_accent"
  private const val KEY_TH_MIST = "th_mist"
  private const val KEY_TH_DARK = "th_dark"
  private const val KEY_THEME_OPTION = "theme_option"
  private const val KEY_APPLIED_NIGHT_MODE = "applied_night_mode"

  private fun parseHex(hex: String?, fallback: Int): Int {
    val raw = hex?.trim().orEmpty()
    if (raw.isEmpty()) return fallback
    return try {
      Color.parseColor(raw)
    } catch (_: Throwable) {
      fallback
    }
  }

  fun saveThemePalette(
    context: Context,
    paper: String,
    paperWarm: String,
    paperDeep: String,
    ink: String,
    inkSoft: String,
    accent: String,
    accentMist: String,
    isDark: Boolean,
  ) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString(KEY_TH_PAPER, paper)
      .putString(KEY_TH_WARM, paperWarm)
      .putString(KEY_TH_DEEP, paperDeep)
      .putString(KEY_TH_INK, ink)
      .putString(KEY_TH_INK_SOFT, inkSoft)
      .putString(KEY_TH_ACCENT, accent)
      .putString(KEY_TH_MIST, accentMist)
      .putBoolean(KEY_TH_DARK, isDark)
      .apply()
  }

  fun loadThemePalette(context: Context): FloatingThemePalette {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val opt = sp.getString(KEY_THEME_OPTION, null)
    val sysDark =
      (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val savedDark = sp.getBoolean(KEY_TH_DARK, sysDark)
    // 若用户选「跟随系统」（或首次未落盘）且系统已切换日夜，使用与当前系统匹配的默认东方纸色避免开屏反色爆闪
    if ((opt == null || opt == "system") && savedDark != sysDark) {
      return if (sysDark) {
        FloatingThemePalette(
          paper = Color.parseColor("#191B1D"),
          paperWarm = Color.parseColor("#222528"),
          paperDeep = Color.parseColor("#32363B"),
          ink = Color.parseColor("#E5E7EB"),
          inkSoft = Color.parseColor("#B4B9C0"),
          accent = Color.parseColor("#4FAA70"),
          accentMist = Color.parseColor("#192C21"),
          isDark = true,
        )
      } else {
        FloatingThemePalette(
          paper = Color.parseColor("#FAF7F0"),
          paperWarm = Color.parseColor("#F1ECE0"),
          paperDeep = Color.parseColor("#E2DAC7"),
          ink = Color.parseColor("#1A1A18"),
          inkSoft = Color.parseColor("#3D3D38"),
          accent = Color.parseColor("#2D5A3D"),
          accentMist = Color.parseColor("#E3EEE7"),
          isDark = false,
        )
      }
    }
    return FloatingThemePalette(
      paper = parseHex(sp.getString(KEY_TH_PAPER, null), if (savedDark) Color.parseColor("#191B1D") else Color.parseColor("#FAF7F0")),
      paperWarm = parseHex(sp.getString(KEY_TH_WARM, null), if (savedDark) Color.parseColor("#222528") else Color.parseColor("#F1ECE0")),
      paperDeep = parseHex(sp.getString(KEY_TH_DEEP, null), if (savedDark) Color.parseColor("#32363B") else Color.parseColor("#E2DAC7")),
      ink = parseHex(sp.getString(KEY_TH_INK, null), if (savedDark) Color.parseColor("#E5E7EB") else Color.parseColor("#1A1A18")),
      inkSoft = parseHex(sp.getString(KEY_TH_INK_SOFT, null), if (savedDark) Color.parseColor("#B4B9C0") else Color.parseColor("#3D3D38")),
      accent = parseHex(sp.getString(KEY_TH_ACCENT, null), if (savedDark) Color.parseColor("#4FAA70") else Color.parseColor("#2D5A3D")),
      accentMist = parseHex(sp.getString(KEY_TH_MIST, null), if (savedDark) Color.parseColor("#192C21") else Color.parseColor("#E3EEE7")),
      isDark = savedDark,
    )
  }

  fun saveThemeOption(context: Context, option: String) {
    val clean = when (option.trim().lowercase()) {
      "light" -> "light"
      "dark" -> "dark"
      else -> "system"
    }
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString(KEY_THEME_OPTION, clean)
      .apply()
  }

  fun loadThemeOption(context: Context): String? =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_THEME_OPTION, null)

  fun saveAppliedNightMode(context: Context, mode: String) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString(KEY_APPLIED_NIGHT_MODE, mode)
      .apply()
  }

  fun loadAppliedNightMode(context: Context): String? =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_APPLIED_NIGHT_MODE, null)

  fun isEnabled(context: Context): Boolean =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

  fun setEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
  }

  fun isTemporarilyDismissed(context: Context): Boolean =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TEMP_DISMISSED, false)

  fun setTemporarilyDismissed(context: Context, dismissed: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_TEMP_DISMISSED, dismissed).apply()
  }

  fun loadPosition(context: Context, defaultX: Int, defaultY: Int): Pair<Int, Int> {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return Pair(sp.getInt(KEY_POS_X, defaultX), sp.getInt(KEY_POS_Y, defaultY))
  }

  fun loadSavedPortraitPosition(context: Context): Pair<Int?, Int?> {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val x = if (sp.contains(KEY_POS_X)) sp.getInt(KEY_POS_X, 0) else null
    val y = if (sp.contains(KEY_POS_Y)) sp.getInt(KEY_POS_Y, 0) else null
    return Pair(x, y)
  }

  fun savePosition(context: Context, x: Int, y: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putInt(KEY_POS_X, x).putInt(KEY_POS_Y, y).apply()
  }

  fun loadSavedLandscapePosition(context: Context): Pair<Boolean?, Int?> {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val onRight = if (sp.contains(KEY_LAND_ON_RIGHT)) sp.getBoolean(KEY_LAND_ON_RIGHT, true) else null
    val y = if (sp.contains(KEY_LAND_Y)) sp.getInt(KEY_LAND_Y, 0) else null
    return Pair(onRight, y)
  }

  fun saveLandscapePosition(context: Context, onRight: Boolean, y: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putBoolean(KEY_LAND_ON_RIGHT, onRight).putInt(KEY_LAND_Y, y).apply()
  }

  fun loadCardSize(context: Context, defaultW: Int, defaultH: Int): Pair<Int, Int> {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return Pair(sp.getInt(KEY_CARD_W, defaultW), sp.getInt(KEY_CARD_H, defaultH))
  }

  fun saveCardSize(context: Context, w: Int, h: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putInt(KEY_CARD_W, w).putInt(KEY_CARD_H, h).apply()
  }

  @Synchronized
  fun enqueueQuickNote(
    context: Context,
    targetNoteId: String? = null,
    updateMode: String? = null,
    title: String = "",
    text: String = "",
    imagePaths: List<String> = emptyList(),
    imageOriginals: Map<String, String> = emptyMap(),
    audioPaths: List<String> = emptyList(),
    openEditor: Boolean = false,
  ) {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val arr = try {
      JSONArray(sp.getString(KEY_PENDING, "[]") ?: "[]")
    } catch (_: Throwable) {
      JSONArray()
    }
    val item = JSONObject()
    item.put("id", UUID.randomUUID().toString())
    if (!targetNoteId.isNullOrBlank()) {
      item.put("targetNoteId", targetNoteId)
    }
    if (!updateMode.isNullOrBlank()) {
      item.put("updateMode", updateMode)
    }
    item.put("title", title)
    item.put("text", text)
    if (imagePaths.isNotEmpty()) {
      val imgs = JSONArray()
      for (p in imagePaths) imgs.put(p)
      item.put("imagePaths", imgs)
    }
    if (imageOriginals.isNotEmpty()) {
      val origs = JSONObject()
      for ((editedPath, rawPath) in imageOriginals) {
        if (editedPath.isNotBlank() && rawPath.isNotBlank()) origs.put(editedPath, rawPath)
      }
      if (origs.length() > 0) item.put("imageOriginals", origs)
    }
    if (audioPaths.isNotEmpty()) {
      val auds = JSONArray()
      for (p in audioPaths) auds.put(p)
      item.put("audioPaths", auds)
    }
    item.put("openEditor", openEditor)
    item.put("createdAt", System.currentTimeMillis())
    arr.put(item)
    sp.edit().putString(KEY_PENDING, arr.toString()).apply()
  }

  @Synchronized
  fun peekPendingJson(context: Context): String {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    return sp.getString(KEY_PENDING, "[]") ?: "[]"
  }

  @Synchronized
  fun removePendingItems(context: Context, processedIds: Set<String>) {
    if (processedIds.isEmpty()) return
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val raw = sp.getString(KEY_PENDING, "[]") ?: "[]"
    if (raw.isBlank() || raw == "[]") return
    val arr = try {
      JSONArray(raw)
    } catch (_: Throwable) {
      return
    }
    val remaining = JSONArray()
    for (i in 0 until arr.length()) {
      val item = arr.optJSONObject(i) ?: continue
      val id = item.optString("id", "").trim()
      if (id.isNotEmpty() && id in processedIds) continue
      remaining.put(item)
    }
    sp.edit().putString(KEY_PENDING, remaining.toString()).apply()
  }

  @Synchronized
  fun takePendingJson(context: Context): String {
    val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val raw = sp.getString(KEY_PENDING, "[]") ?: "[]"
    if (raw != "[]") {
      sp.edit().putString(KEY_PENDING, "[]").apply()
    }
    return raw
  }
}

/**
 * v3.2.1：极简磨砂玉石 / 雾黑琉璃悬浮球（告别反光塑料感，贴近现代 Apple AssistiveTouch × 东方素笺审美）：
 * - 极柔中性悬浮接触影（无浑浊彩色光晕）
 * - 干净克制的半透磨砂玉白 / 曜石雾黑圆盘，仅微染极淡主题色气韵，无卡通大白椭圆反光斑与高光点
 * - 1dp 极细微光玻璃描边（上微亮下柔暗，呈现真实切割玻璃边缘厚度）
 * - 居中绘制与素记图标一致的折角素纸标（主题主色描边 + 极淡素纸内衬 + 实心主色折角），在任意明暗背景下皆高级耐看
 */
private class BubbleButtonView(context: Context) : View(context) {
  private val dp = context.resources.displayMetrics.density
  private var themePaper: Int = FloatingBubbleStore.loadThemePalette(context).paper
  private var themeAccent: Int = FloatingBubbleStore.loadThemePalette(context).accent
  private var themeIsDark: Boolean = FloatingBubbleStore.loadThemePalette(context).isDark
  private var lastW: Int = 0
  private var lastH: Int = 0

  private val ambientShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val discBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val outerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.15f * dp
  }
  private val innerHairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 0.7f * dp
  }
  private val pageFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.85f * dp
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val flapFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val pagePath = Path()
  private val flapPath = Path()

  init {
    background = null
    contentDescription = "素记速记悬浮球"
  }

  fun updateTheme(th: FloatingThemePalette) {
    if (themePaper == th.paper && themeAccent == th.accent && themeIsDark == th.isDark) return
    themePaper = th.paper
    themeAccent = th.accent
    themeIsDark = th.isDark
    rebuildShaders(width, height)
    invalidate()
  }

  private fun mixColor(base: Int, target: Int, ratio: Float): Int {
    val r = (Color.red(base) * (1f - ratio) + Color.red(target) * ratio).toInt().coerceIn(0, 255)
    val g = (Color.green(base) * (1f - ratio) + Color.green(target) * ratio).toInt().coerceIn(0, 255)
    val b = (Color.blue(base) * (1f - ratio) + Color.blue(target) * ratio).toInt().coerceIn(0, 255)
    return Color.rgb(r, g, b)
  }

  private fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

  private fun rebuildShaders(w: Int, h: Int) {
    if (w <= 0 || h <= 0) return
    val cx = w / 2f
    val cy = h / 2f
    val r = minOf(w, h) * 0.415f

    // 1. 干净柔和的悬浮接触影（纯中性炭影，无脏色光晕）
    ambientShadowPaint.shader = RadialGradient(
      cx,
      cy + 2.4f * dp,
      r * 1.18f,
      intArrayOf(
        Color.argb(if (themeIsDark) 120 else 58, 12, 14, 16),
        Color.argb(if (themeIsDark) 44 else 20, 12, 14, 16),
        Color.TRANSPARENT,
      ),
      floatArrayOf(0.58f, 0.84f, 1f),
      Shader.TileMode.CLAMP,
    )

    // 2. 克制磨砂玉石 / 曜石玻璃圆盘（上下仅 4% 细微自然漫射明暗，彻底杜绝廉价高光塑料感）
    val topSurface = if (themeIsDark) {
      mixColor(Color.parseColor("#262A2D"), themeAccent, 0.08f)
    } else {
      mixColor(Color.parseColor("#FDFDFB"), themePaper, 0.45f)
    }
    val bottomSurface = if (themeIsDark) {
      mixColor(Color.parseColor("#181B1D"), themeAccent, 0.06f)
    } else {
      mixColor(themePaper, themeAccent, 0.05f)
    }
    discBodyPaint.shader = LinearGradient(
      cx,
      cy - r,
      cx,
      cy + r,
      withAlpha(topSurface, if (themeIsDark) 216 else 224),
      withAlpha(bottomSurface, if (themeIsDark) 226 else 232),
      Shader.TileMode.CLAMP,
    )

    // 3. 1dp 极细微光切边环（顶部极细清亮，底部柔和收敛）
    outerRimPaint.shader = LinearGradient(
      cx,
      cy - r,
      cx,
      cy + r,
      if (themeIsDark) Color.argb(95, 255, 255, 255) else Color.argb(235, 255, 255, 255),
      if (themeIsDark) withAlpha(themeAccent, 90) else withAlpha(themeAccent, 68),
      Shader.TileMode.CLAMP,
    )
    innerHairlinePaint.color =
      if (themeIsDark) Color.argb(26, 255, 255, 255) else Color.argb(120, 255, 255, 255)

    // 4. 居中素记折角标配色（与当前纸色/莫奈主色严格和谐）
    val iconColor = if (themeIsDark) {
      mixColor(themeAccent, Color.WHITE, 0.24f)
    } else {
      themeAccent
    }
    strokePaint.color = iconColor
    flapFillPaint.color = iconColor
    pageFillPaint.color = withAlpha(iconColor, if (themeIsDark) 34 else 24)
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    lastW = w
    lastH = h
    rebuildShaders(w, h)
    // Android 10+ 仅对 54dp 悬浮球本体声明系统边缘返回手势排除区，避免横屏贴边时轻点或拖拉误触发系统返回
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && w > 0 && h > 0) {
      systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
    }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 2f || h <= 2f) return
    if (width != lastW || height != lastH) {
      lastW = width
      lastH = height
      rebuildShaders(width, height)
    }
    val cx = w / 2f
    val cy = h / 2f
    val r = minOf(w, h) * 0.415f

    // 底层柔和悬浮影
    canvas.drawCircle(cx, cy + 2.4f * dp, r * 1.18f, ambientShadowPaint)

    // 磨砂玻璃圆盘主体 + 双层极细玻璃切边
    canvas.drawCircle(cx, cy, r, discBodyPaint)
    canvas.drawCircle(cx, cy, r - 0.58f * dp, outerRimPaint)
    canvas.drawCircle(cx, cy, r - 1.65f * dp, innerHairlinePaint)

    // 素记极简折角素纸标（无文字，居中，现代线条比例）
    val iconScale = r * 1.88f
    val px0 = cx - iconScale * 0.205f
    val py0 = cy - iconScale * 0.245f
    val px1 = px0 + iconScale * 0.41f
    val py1 = py0 + iconScale * 0.49f
    val fold = iconScale * 0.145f
    val cr = iconScale * 0.065f

    pagePath.reset()
    pagePath.moveTo(px0 + cr, py0)
    pagePath.lineTo(px1 - fold, py0)
    pagePath.lineTo(px1, py0 + fold)
    pagePath.lineTo(px1, py1 - cr)
    pagePath.quadTo(px1, py1, px1 - cr, py1)
    pagePath.lineTo(px0 + cr, py1)
    pagePath.quadTo(px0, py1, px0, py1 - cr)
    pagePath.lineTo(px0, py0 + cr)
    pagePath.quadTo(px0, py0, px0 + cr, py0)
    pagePath.close()

    flapPath.reset()
    flapPath.moveTo(px1 - fold, py0)
    flapPath.lineTo(px1, py0 + fold)
    flapPath.lineTo(px1 - fold, py0 + fold)
    flapPath.close()

    canvas.drawPath(pagePath, pageFillPaint)
    strokePaint.strokeWidth = 1.75f * dp
    canvas.drawPath(pagePath, strokePaint)
    canvas.drawPath(flapPath, flapFillPaint)

    val lx = px0 + iconScale * 0.085f
    val ly1 = py0 + iconScale * 0.245f
    val ly2 = py0 + iconScale * 0.345f
    strokePaint.strokeWidth = 1.45f * dp
    canvas.drawLine(lx, ly1, lx + iconScale * 0.155f, ly1, strokePaint)
    canvas.drawLine(lx, ly2, lx + iconScale * 0.23f, ly2, strokePaint)
  }
}

/** 悬浮窗右下角自由调整高宽手柄（三条柔和斜线，参考桌面/FV悬浮窗手感）。 */
private class ResizeGripView(context: Context) : View(context) {
  private val dp = context.resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.parseColor("#B5AEA0")
    style = Paint.Style.STROKE
    strokeWidth = 1.7f * dp
    strokeCap = Paint.Cap.ROUND
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    val pad = 5f * dp
    canvas.drawLine(w - pad - 11f * dp, h - pad, w - pad, h - pad - 11f * dp, paint)
    canvas.drawLine(w - pad - 6.5f * dp, h - pad, w - pad, h - pad - 6.5f * dp, paint)
    canvas.drawLine(w - pad - 2f * dp, h - pad, w - pad, h - pad - 2f * dp, paint)
  }
}

/** 自绘四大编辑器图标（图片 / 剪贴板图片 / 音频文件 / 麦克风录音），风格与素记主编辑器一致。 */
private class ToolbarIconView(
  context: Context,
  private val iconType: Int,
) : View(context) {
  private val dp = context.resources.displayMetrics.density
  var activeColor: Int = Color.parseColor("#6E6C64")
    set(value) {
      field = value
      strokePaint.color = value
      invalidate()
    }
  private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = activeColor
    style = Paint.Style.STROKE
    strokeWidth = 1.7f * dp
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val rect = RectF()
  private val path = Path()

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val s = minOf(width, height).toFloat() * 0.56f
    val l = (width - s) / 2f
    val t = (height - s) / 2f
    val r = l + s
    val b = t + s

    when (iconType) {
      ICON_IMAGE -> {
        rect.set(l, t, r, b)
        canvas.drawRoundRect(rect, 2.5f * dp, 2.5f * dp, strokePaint)
        canvas.drawCircle(l + s * 0.30f, t + s * 0.30f, s * 0.08f, strokePaint)
        path.reset()
        path.moveTo(l + s * 0.14f, b - s * 0.12f)
        path.lineTo(l + s * 0.52f, t + s * 0.52f)
        path.lineTo(l + s * 0.72f, t + s * 0.70f)
        path.lineTo(r - s * 0.12f, t + s * 0.44f)
        canvas.drawPath(path, strokePaint)
      }
      ICON_CLIPBOARD_IMAGE -> {
        rect.set(l + s * 0.10f, t + s * 0.14f, r - s * 0.10f, b)
        canvas.drawRoundRect(rect, 2.2f * dp, 2.2f * dp, strokePaint)
        rect.set(l + s * 0.30f, t, r - s * 0.30f, t + s * 0.24f)
        canvas.drawRoundRect(rect, 1.4f * dp, 1.4f * dp, strokePaint)
        path.reset()
        path.moveTo(l + s * 0.24f, b - s * 0.22f)
        path.lineTo(l + s * 0.44f, b - s * 0.42f)
        path.lineTo(l + s * 0.58f, b - s * 0.28f)
        path.lineTo(r - s * 0.24f, b - s * 0.48f)
        canvas.drawPath(path, strokePaint)
      }
      ICON_AUDIO -> {
        path.reset()
        path.moveTo(l + s * 0.34f, b - s * 0.20f)
        path.lineTo(l + s * 0.34f, t + s * 0.16f)
        path.lineTo(r - s * 0.14f, t + s * 0.06f)
        path.lineTo(r - s * 0.14f, b - s * 0.30f)
        canvas.drawPath(path, strokePaint)
        canvas.drawCircle(l + s * 0.22f, b - s * 0.18f, s * 0.12f, strokePaint)
        canvas.drawCircle(r - s * 0.26f, b - s * 0.28f, s * 0.12f, strokePaint)
      }
      ICON_MIC -> {
        rect.set(l + s * 0.34f, t + s * 0.04f, r - s * 0.34f, t + s * 0.58f)
        canvas.drawRoundRect(rect, s * 0.16f, s * 0.16f, strokePaint)
        rect.set(l + s * 0.16f, t + s * 0.24f, r - s * 0.16f, t + s * 0.74f)
        canvas.drawArc(rect, 0f, 180f, false, strokePaint)
        canvas.drawLine(l + s * 0.5f, t + s * 0.74f, l + s * 0.5f, b - s * 0.04f, strokePaint)
      }
    }
  }

  companion object {
    const val ICON_IMAGE = 1
    const val ICON_CLIPBOARD_IMAGE = 2
    const val ICON_AUDIO = 3
    const val ICON_MIC = 4
  }
}

private class TrashDropZoneView(context: Context) : LinearLayout(context) {
  private val dp = context.resources.displayMetrics.density
  private val circleBg = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(Color.parseColor("#CC3B2B28"))
    setStroke((1.5f * dp).toInt().coerceAtLeast(1), Color.parseColor("#66FFFFFF"))
  }
  private val circleView: TextView
  private val labelView: TextView
  private var armed = false

  init {
    orientation = VERTICAL
    gravity = Gravity.CENTER_HORIZONTAL
    clipChildren = false
    clipToPadding = false
    // v3.0.2：为 1.22x 命中放大态与 elevation 阴影预留安全内边距，避免红圆上沿被悬浮窗边界水平裁切
    setPadding((14f * dp).toInt(), (12f * dp).toInt(), (14f * dp).toInt(), (6f * dp).toInt())
    val circleSize = (56f * dp).toInt()
    circleView = TextView(context).apply {
      text = "×"
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
      gravity = Gravity.CENTER
      background = circleBg
      elevation = 8f * dp
    }
    labelView = TextView(context).apply {
      text = "拖到此处关闭悬浮球"
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      setPadding((10f * dp).toInt(), (3f * dp).toInt(), (10f * dp).toInt(), (3f * dp).toInt())
      background = GradientDrawable().apply {
        setColor(Color.parseColor("#991A1A18"))
        cornerRadius = 99f * dp
      }
    }
    addView(circleView, LayoutParams(circleSize, circleSize))
    addView(
      labelView,
      LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = (8f * dp).toInt()
      }
    )
  }

  fun setArmed(next: Boolean) {
    if (armed == next) return
    armed = next
    if (next) {
      circleBg.setColor(Color.parseColor("#E6D94436"))
      circleView.animate().scaleX(1.22f).scaleY(1.22f).setDuration(140L).start()
      labelView.text = "松手关闭悬浮球"
    } else {
      circleBg.setColor(Color.parseColor("#CC3B2B28"))
      circleView.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
      labelView.text = "拖到此处关闭悬浮球"
    }
  }
}

class FloatingBubbleService : Service() {
  private var windowManager: WindowManager? = null
  private var bubbleView: View? = null
  private var bubbleParams: WindowManager.LayoutParams? = null
  private var trashView: TrashDropZoneView? = null
  private var quickMenuOverlay: View? = null
  private var floatingCardView: View? = null
  private var floatingCardParams: WindowManager.LayoutParams? = null
  private var cardTitleInput: EditText? = null
  private var cardBodyInput: EditText? = null
  private var cardThumbContainer: LinearLayout? = null
  private var cardThumbScroll: HorizontalScrollView? = null
  private var cardShotHintBar: LinearLayout? = null
  private var micBtnContainer: LinearLayout? = null
  private var micIconView: ToolbarIconView? = null
  private var micTimerText: TextView? = null
  private var headerBackBtn: TextView? = null
  private var headerTitleText: TextView? = null
  private var headerNewBtn: TextView? = null
  private var editorPageContainer: LinearLayout? = null
  private var listPageContainer: LinearLayout? = null
  private var listItemsContainer: LinearLayout? = null
  private var listSearchInput: EditText? = null
  private var existingPreviewCard: LinearLayout? = null
  private var existingPreviewMeta: TextView? = null
  private var existingPreviewBody: TextView? = null
  private var saveBtnText: TextView? = null
  private var cardFormatBar: FloatingNoteFormatBarController? = null

  private var cardPageMode: Int = PAGE_EDITOR
  private var editingNoteId: String? = null
  private var editingUpdateMode: String? = null
  private var editingNoteMasked: Boolean = false
  private var isLoadingExistingNote: Boolean = false
  private var editingExistingPreview: String = ""
  private var editingExistingMediaCount: Int = 0
  private var listSearchQuery: String = ""
  private var cachedLocalNotes: List<FloatingLocalNote> = emptyList()
  private val cachedNotePlainBodies = HashMap<String, String>()
  @Volatile private var openNoteGen = 0

  private var draftTitle: String = ""
  private var draftBody: String = ""
  private val draftImages = mutableListOf<String>()
  private val draftImageOriginals = mutableMapOf<String, String>()
  private val draftAudios = mutableListOf<String>()

  // 悬浮窗内现场录音状态
  private var mediaRecorder: MediaRecorder? = null
  private var activeRecordingFile: File? = null
  private var recordingStartedAtMs: Long = 0L
  private var isRecordingAudio: Boolean = false
  private var recTickRunnable: Runnable? = null

  // v3.0.0：悬浮球一级菜单「快速录音」原地胶囊状态
  private var quickVoicePillView: View? = null
  private var quickVoiceTimerText: TextView? = null
  private var quickVoiceDotView: View? = null
  private var quickVoiceDotAnimator: ValueAnimator? = null
  private var pendingQuickVoiceAfterMic: Boolean = false

  private val ui = Handler(Looper.getMainLooper())
  private val ioExec = Executors.newSingleThreadExecutor { r ->
    Thread(r, "suji-float-io").apply { isDaemon = true }
  }
  private val thumbCache = LruCache<String, Bitmap>(32)
  private val wsSplitRe = Regex("""\s+""")
  @Volatile private var listQueryGen = 0
  private var bubbleLayoutPending = false
  private var cardLayoutPending = false
  private var idleDimRunnable: Runnable? = null
  private var orientationSyncRunnable: Runnable? = null
  private var snapAnimator: ValueAnimator? = null
  private var currentPlacement: BubblePlacement? = null

  private fun scheduleBubbleLayoutUpdate(v: View, p: WindowManager.LayoutParams) {
    if (bubbleLayoutPending) return
    bubbleLayoutPending = true
    v.postOnAnimation {
      bubbleLayoutPending = false
      try { windowManager?.updateViewLayout(v, p) } catch (_: Throwable) {}
    }
  }

  private fun scheduleCardLayoutUpdate(v: View, p: WindowManager.LayoutParams) {
    if (cardLayoutPending) return
    cardLayoutPending = true
    v.postOnAnimation {
      cardLayoutPending = false
      try { windowManager?.updateViewLayout(v, p) } catch (_: Throwable) {}
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    activeService = WeakReference(this)
    windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    startAsForeground()
    NativeDiagLogger.log(this, TAG, "FloatingBubbleService.onCreate")
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startAsForeground()
    if (intent?.action == ACTION_STOP) {
      FloatingBubbleStore.setEnabled(this, false)
      FloatingBubbleStore.setTemporarilyDismissed(this, false)
      MainActivity.notifyFloatingStateIfAlive()
      stopSelf()
      return START_NOT_STICKY
    }
    if (!canDrawOverlays(this) || !FloatingBubbleStore.isEnabled(this)) {
      stopSelf()
      return START_NOT_STICKY
    }
    // v3.2.2：START_STICKY 系统重建时 intent 为 null，若素记正在前台则绝不闪现悬浮球；
    // 且当 showNow == false 时延迟至切出应用时再 wm.addView，从物理上消灭冷启悬浮球闪现。
    val showNow = if (intent == null) {
      !isAppInForeground
    } else {
      intent.getBooleanExtra(EXTRA_SHOW_BUBBLE, true) && !isAppInForeground
    }
    if (showNow) {
      ensureBubbleCreated(initialVisible = true)
      applyBubbleVisibility(true)
    } else {
      applyBubbleVisibility(false)
    }
    return START_STICKY
  }

  private fun startAsForeground(requireMic: Boolean = false) {
    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val ch = NotificationChannel(CHANNEL_ID, "素记速记悬浮球", NotificationManager.IMPORTANCE_LOW)
      ch.setShowBadge(false)
      nm.createNotificationChannel(ch)
    }
    val openIntent = Intent(this, MainActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
    val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    } else {
      PendingIntent.FLAG_UPDATE_CURRENT
    }
    val openPi = PendingIntent.getActivity(this, 1, openIntent, piFlags)
    val stopIntent = Intent(this, FloatingBubbleService::class.java).apply { action = ACTION_STOP }
    val stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags)

    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }
    @Suppress("DEPRECATION")
    val stopAction = Notification.Action.Builder(
      android.R.drawable.ic_menu_close_clear_cancel,
      "关闭悬浮球",
      stopPi,
    ).build()

    val notification = builder
      .setSmallIcon(android.R.drawable.ic_menu_edit)
      .setContentTitle(if (requireMic) "素记正在录音…" else "素记悬浮速记已就绪")
      .setContentText("点击悬浮球可呼出可调大小悬浮窗、快速录音或无弹窗截屏")
      .setContentIntent(openPi)
      .setOngoing(true)
      .addAction(stopAction)
      .build()

    try {
      if (Build.VERSION.SDK_INT >= 34) {
        val hasMicPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val fgsType = if (requireMic && hasMicPerm) {
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        startForeground(NOTIFICATION_ID, notification, fgsType)
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (error: Throwable) {
      NativeDiagLogger.error(this, TAG, "startForeground fallback (requireMic=$requireMic)", error)
      try {
        if (Build.VERSION.SDK_INT >= 34) {
          startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
          startForeground(NOTIFICATION_ID, notification)
        }
      } catch (_: Throwable) {
      }
    }
  }

  private fun dp(v: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

  /**
   * v3.0.2：读取真实物理屏幕尺寸（不受系统小窗/自由窗口模式或横竖屏切换滞后影响），
   * 彻底修复「通过系统悬浮窗打开素记或横屏看视频时，速记悬浮球被困在屏幕中间」的边界错乱。
   */
  private fun realDisplaySize(): Pair<Int, Int> {
    val wm = windowManager
    if (wm != null) {
      try {
        if (Build.VERSION.SDK_INT >= 30) {
          val bounds = wm.maximumWindowMetrics.bounds
          if (bounds.width() > 0 && bounds.height() > 0) {
            return Pair(bounds.width(), bounds.height())
          }
        } else {
          val dm = DisplayMetrics()
          @Suppress("DEPRECATION")
          wm.defaultDisplay?.getRealMetrics(dm)
          if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            return Pair(dm.widthPixels, dm.heightPixels)
          }
        }
      } catch (_: Throwable) {
      }
    }
    val dm = resources.displayMetrics
    return Pair(dm.widthPixels, dm.heightPixels)
  }

  private fun bubbleEdgeMetrics(): BubbleEdgeMetrics =
    BubbleEdgeMetrics.fromDensity(resources.displayMetrics.density)

  private fun computeCurrentPlacement(screenW: Int, screenH: Int, sizePx: Int): BubblePlacement {
    val (portraitX, portraitY) = FloatingBubbleStore.loadSavedPortraitPosition(this)
    val (landOnRight, landY) = FloatingBubbleStore.loadSavedLandscapePosition(this)
    return FloatingBubbleLayoutMath.resolvePlacement(
      screenW = screenW,
      screenH = screenH,
      sizePx = sizePx,
      savedPortraitX = portraitX,
      savedPortraitY = portraitY,
      savedLandscapeOnRight = landOnRight,
      savedLandscapeY = landY,
      metrics = bubbleEdgeMetrics(),
    )
  }

  private fun animateBubbleX(
    view: View,
    params: WindowManager.LayoutParams,
    targetX: Int,
    durationMs: Long = 220L,
  ) {
    val wm = windowManager ?: return
    if (params.x == targetX) return
    snapAnimator?.cancel()
    snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
      duration = durationMs
      interpolator = DecelerateInterpolator()
      addUpdateListener { anim ->
        params.x = anim.animatedValue as Int
        try { wm.updateViewLayout(view, params) } catch (_: Throwable) {}
      }
      start()
    }
  }

  private fun syncBubbleToCurrentOrientation(animate: Boolean) {
    val wm = windowManager ?: return
    val v = bubbleView ?: return
    val bp = bubbleParams ?: return
    val (screenW, screenH) = realDisplaySize()
    val sizePx = dp(54f)
    val prevLandscape = currentPlacement?.landscape
    val next = computeCurrentPlacement(screenW, screenH, sizePx)
    currentPlacement = next
    bp.y = next.y
    if (animate && prevLandscape == next.landscape) {
      try { wm.updateViewLayout(v, bp) } catch (_: Throwable) {}
      animateBubbleX(v, bp, next.activeX, durationMs = 180L)
    } else {
      snapAnimator?.cancel()
      bp.x = next.activeX
      try { wm.updateViewLayout(v, bp) } catch (_: Throwable) {}
    }
  }

  private fun clampFloatingCardToDisplay(screenW: Int, screenH: Int) {
    val wm = windowManager ?: return
    val card = floatingCardView ?: return
    val cp = floatingCardParams ?: return
    val maxW = (screenW - dp(12f)).coerceAtLeast(dp(264f))
    val maxH = (screenH * 0.82f).toInt().coerceAtLeast(dp(272f))
    cp.width = cp.width.coerceAtMost(maxW)
    cp.height = cp.height.coerceAtMost(maxH)
    cp.x = cp.x.coerceIn(0, (screenW - cp.width).coerceAtLeast(0))
    cp.y = cp.y.coerceIn(dp(24f), (screenH - dp(120f)).coerceAtLeast(dp(24f)))
    try { wm.updateViewLayout(card, cp) } catch (_: Throwable) {}
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    orientationSyncRunnable?.let { ui.removeCallbacks(it); orientationSyncRunnable = null }
    val applyOrientationSync = {
      dismissQuickMenu()
      val (screenW, screenH) = realDisplaySize()
      syncBubbleToCurrentOrientation(animate = false)
      clampFloatingCardToDisplay(screenW, screenH)
      if (bubbleView?.visibility == View.VISIBLE && floatingCardView == null && quickVoicePillView == null) {
        bubbleView?.alpha = 1f
        scheduleIdleDim()
      }
    }
    ui.post(applyOrientationSync)
    // 部分定制 ROM 在 onConfigurationChanged 首帧尚未更新 maximumWindowMetrics，160ms 后复核一次确保贴齐新物理边界
    val followUp = Runnable {
      orientationSyncRunnable = null
      val (screenW, screenH) = realDisplaySize()
      val nextLandscape = FloatingBubbleLayoutMath.isLandscape(screenW, screenH)
      val cur = currentPlacement
      if (cur == null || cur.landscape != nextLandscape) {
        applyOrientationSync()
      } else {
        clampFloatingCardToDisplay(screenW, screenH)
      }
    }
    orientationSyncRunnable = followUp
    ui.postDelayed(followUp, 160L)
  }

  private fun overlayWindowType(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else {
      @Suppress("DEPRECATION")
      WindowManager.LayoutParams.TYPE_PHONE
    }

  private fun onAccentTextColor(accent: Int): Int {
    val lum = (0.299f * Color.red(accent) + 0.587f * Color.green(accent) + 0.114f * Color.blue(accent)) / 255f
    return if (lum > 0.62f) Color.parseColor("#181A18") else Color.WHITE
  }

  private fun applyBubbleVisibility(visible: Boolean) {
    val task = Runnable {
      if (!visible) {
        dismissQuickMenu()
        dismissFloatingCard(restoreBubble = false)
        dismissQuickVoicePill(restoreBubble = false)
        cancelIdleDim()
        hideTrashZone()
        bubbleView?.let { v ->
          v.visibility = View.GONE
          v.alpha = 0f
        }
        return@Runnable
      }
      if (isAppInForeground) return@Runnable
      if (bubbleView == null) {
        ensureBubbleCreated(initialVisible = true)
      }
      val v = bubbleView ?: return@Runnable
      if (floatingCardView == null && quickVoicePillView == null) {
        syncBubbleToCurrentOrientation(animate = false)
        v.visibility = View.VISIBLE
        v.alpha = 1f
        scheduleIdleDim()
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      task.run()
    } else {
      ui.post(task)
    }
  }

  private fun applyThemeToBubble() {
    ui.post {
      val th = FloatingBubbleStore.loadThemePalette(this)
      (bubbleView as? BubbleButtonView)?.updateTheme(th)
    }
  }

  private fun ensureBubbleCreated(initialVisible: Boolean) {
    if (bubbleView != null) return
    val wm = windowManager ?: return
    val (screenW, screenH) = realDisplaySize()
    val sizePx = dp(54f)
    val placement = computeCurrentPlacement(screenW, screenH, sizePx)
    currentPlacement = placement

    val params = WindowManager.LayoutParams(
      sizePx,
      sizePx,
      overlayWindowType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = placement.activeX
      y = placement.y
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        layoutInDisplayCutoutMode =
          WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }

    val bubble = BubbleButtonView(this)
    bubble.visibility = if (initialVisible) View.VISIBLE else View.GONE
    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
    var downRawX = 0f
    var downRawY = 0f
    var startX = 0
    var startY = 0
    var dragW = 0
    var dragH = 0
    var dragLandscape = false
    var dragMetrics = bubbleEdgeMetrics()
    var moved = false
    var inTrashZone = false

    bubble.setOnTouchListener { v, event ->
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          snapAnimator?.cancel()
          cancelIdleDim()
          v.animate().cancel()
          v.alpha = 1f
          v.scaleX = 0.94f
          v.scaleY = 0.94f
          downRawX = event.rawX
          downRawY = event.rawY
          startX = params.x
          startY = params.y
          val (w, h) = realDisplaySize()
          dragW = w
          dragH = h
          dragLandscape = FloatingBubbleLayoutMath.isLandscape(w, h)
          dragMetrics = bubbleEdgeMetrics()
          moved = false
          inTrashZone = false
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = (event.rawX - downRawX).toInt()
          val dy = (event.rawY - downRawY).toInt()
          if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
            moved = true
            dismissQuickMenu()
            showTrashZone()
          }
          if (moved) {
            params.x = (startX + dx).coerceIn(0, (dragW - sizePx).coerceAtLeast(0))
            params.y = FloatingBubbleLayoutMath.clampY(
              rawY = startY + dy,
              screenH = dragH,
              sizePx = sizePx,
              landscape = dragLandscape,
              dragging = true,
              metrics = dragMetrics,
            )
            scheduleBubbleLayoutUpdate(v, params)
            val nowInTrash = isPointInTrashZone(
              params.x + sizePx / 2f,
              params.y + sizePx / 2f,
              dragW.toFloat(),
              dragH.toFloat(),
            )
            if (nowInTrash != inTrashZone) {
              inTrashZone = nowInTrash
              trashView?.setArmed(nowInTrash)
              if (nowInTrash) {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                v.animate().scaleX(0.82f).scaleY(0.82f).setDuration(120L).start()
              } else {
                v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(120L).start()
              }
            }
          }
          true
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
          hideTrashZone()
          if (moved) {
            if (inTrashZone && event.actionMasked == MotionEvent.ACTION_UP) {
              dismissTemporarilyByDrag()
            } else {
              snapToNearestEdge(v, params, sizePx)
              scheduleIdleDim()
            }
          } else if (event.actionMasked == MotionEvent.ACTION_UP) {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            // 横屏静置贴边收进状态下轻点时先平滑探回激活位，再展开快捷菜单
            currentPlacement?.let { cur ->
              if (params.x != cur.activeX) {
                animateBubbleX(v, params, cur.activeX, durationMs = 150L)
              }
            }
            toggleQuickActionMenu()
          }
          true
        }
        else -> false
      }
    }

    try {
      wm.addView(bubble, params)
      bubbleView = bubble
      bubbleParams = params
      if (initialVisible) scheduleIdleDim()
    } catch (error: Throwable) {
      NativeDiagLogger.error(this, TAG, "addView bubble failed", error)
      stopSelf()
    }
  }

  private fun toggleQuickActionMenu() {
    if (quickMenuOverlay != null) {
      dismissQuickMenu()
      scheduleIdleDim()
      return
    }
    val wm = windowManager ?: return
    val bp = bubbleParams ?: return
    val (screenW, screenH) = realDisplaySize()
    cancelIdleDim()

    val root = FrameLayout(this).apply {
      setBackgroundColor(Color.TRANSPARENT)
      setOnClickListener {
        dismissQuickMenu()
        scheduleIdleDim()
      }
    }

    val th = FloatingBubbleStore.loadThemePalette(this)
    val menuBgColor = (th.paper and 0x00FFFFFF) or (if (th.isDark) 0xE6000000 else 0xEC000000).toInt()
    val menuStrokeColor = if (th.isDark) Color.argb(66, 255, 255, 255) else Color.argb(205, 255, 255, 255)
    val menuCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
      background = GradientDrawable().apply {
        setColor(menuBgColor)
        cornerRadius = dp(20f).toFloat()
        setStroke(dp(1.2f).coerceAtLeast(1), menuStrokeColor)
      }
      elevation = dp(14f).toFloat()
      alpha = 0f
      scaleX = 0.92f
      scaleY = 0.92f
    }

    val onAccentFg = onAccentTextColor(th.accent)
    fun makeMenuItem(icon: String, label: String, highlight: Boolean, iconSizeSp: Float = 14f, onClick: () -> Unit): View {
      return LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10f), dp(10f), dp(14f), dp(10f))
        background = GradientDrawable().apply {
          setColor(if (highlight) th.accent else th.paperWarm)
          cornerRadius = dp(11f).toFloat()
        }
        // v3.0.2：固定 24dp 居中图标槽，确保彩色 Emoji 与单色矢量符号的右侧文字严格笔直对齐
        val iconView = TextView(context).apply {
          text = icon
          setTextSize(TypedValue.COMPLEX_UNIT_SP, iconSizeSp)
          if (iconSizeSp > 14.5f) {
            setTextColor(if (highlight) onAccentFg else th.accent)
            typeface = Typeface.DEFAULT_BOLD
          }
          gravity = Gravity.CENTER
          includeFontPadding = false
        }
        addView(iconView, LinearLayout.LayoutParams(dp(24f), LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(TextView(context).apply {
          text = label
          setTextColor(if (highlight) onAccentFg else th.ink)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
          typeface = Typeface.DEFAULT_BOLD
          setPadding(dp(6f), 0, 0, 0)
        })
        setOnClickListener {
          dismissQuickMenu()
          onClick()
        }
      }
    }

    val itemGap = dp(6f)
    menuCard.addView(
      makeMenuItem("📝", "悬浮速记", highlight = true) { showFloatingNoteCard() },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )
    menuCard.addView(
      makeMenuItem("🎙️", "快速录音", highlight = false) { startQuickVoiceOverlay() },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = itemGap
      },
    )
    menuCard.addView(
      makeMenuItem("📸", "截图速记", highlight = false) { triggerScreenshotCapture(fromCard = false) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = itemGap
      },
    )
    menuCard.addView(
      makeMenuItem("⤢", "全屏素记", highlight = false, iconSizeSp = 17f) {
        openSujiInFloatingOrLastScreen(fromCard = false)
      },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = itemGap
      },
    )

    val menuWidth = dp(146f)
    val menuHeightEst = dp(208f)
    val bubbleSize = dp(54f)
    val landscape = FloatingBubbleLayoutMath.isLandscape(screenW, screenH)
    val curPlacement = currentPlacement
    val onRightHalf = curPlacement?.onRight ?: (bp.x + bubbleSize / 2 >= screenW / 2)
    val anchorBubbleX = curPlacement?.activeX ?: bp.x
    val (targetX, targetY) = FloatingBubbleLayoutMath.quickMenuOrigin(
      bubbleActiveX = anchorBubbleX,
      bubbleY = bp.y,
      bubbleSizePx = bubbleSize,
      onRight = onRightHalf,
      menuWidthPx = menuWidth,
      menuHeightEstPx = menuHeightEst,
      screenW = screenW,
      screenH = screenH,
      landscape = landscape,
      gapPx = dp(10f),
      sideMarginPx = dp(12f),
      portraitVerticalMarginPx = dp(44f),
      landscapeVerticalMarginPx = dp(16f),
    )

    root.addView(
      menuCard,
      FrameLayout.LayoutParams(menuWidth, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
        gravity = Gravity.TOP or Gravity.START
        leftMargin = targetX
        topMargin = targetY
      },
    )

    val overlayParams = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.MATCH_PARENT,
      overlayWindowType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    )
    try {
      wm.addView(root, overlayParams)
      quickMenuOverlay = root
      menuCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150L).setInterpolator(DecelerateInterpolator()).start()
    } catch (err: Throwable) {
      NativeDiagLogger.error(this, TAG, "show quickMenu failed", err)
    }
  }

  private fun dismissQuickMenu() {
    val overlay = quickMenuOverlay ?: return
    quickMenuOverlay = null
    try { windowManager?.removeView(overlay) } catch (_: Throwable) {}
  }

  /**
   * v1.5.1 重做截屏方案（兼容三星 S24U / Android 11–16）：
   * 1. Android 11+ 已开启「素记快捷截屏」无障碍服务 → 隐藏悬浮元素 180ms 后直接抓取全屏，零弹窗不黑屏！
   * 2. Android 11+ 未开启无障碍服务 → 不再弹三星反复授权+黑屏的 MediaProjection，而是弹出卡片并展开
   *    轻量引导条（一键去开启无弹窗截屏 / 立刻粘贴系统刚截的图 / 从相册选图）；
   * 3. Android 7–10（API < 30）→ 走带跳黑帧修复的 ScreenCaptureActivity。
   */
  private fun triggerScreenshotCapture(fromCard: Boolean) {
    syncDraftFromCardInputs()
    dismissQuickMenu()
    if (FloralAccessibilityService.isSupported()) {
      if (FloralAccessibilityService.isReady()) {
        dismissFloatingCard(restoreBubble = false)
        bubbleView?.visibility = View.GONE
        cancelIdleDim()
        NativeDiagLogger.log(this, TAG, "taking zero-popup screenshot via FloralAccessibilityService")
        ui.postDelayed({
          FloralAccessibilityService.takeScreenshotNow(
            onCaptured = { path -> handleScreenshotCaptured(path) },
            onFailed = { msg ->
              Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
              showFloatingNoteCard(showShotGuide = false)
            },
          )
        }, 180L)
        return
      }
      // 未开启无障碍截屏：打开悬浮窗并展开一键引导条（含直接贴系统剪贴板刚截的图）
      if (fromCard && floatingCardView != null) {
        cardShotHintBar?.visibility = View.VISIBLE
      } else {
        showFloatingNoteCard(showShotGuide = true)
      }
      return
    }

    // Android < 11 兜底走 MediaProjection
    dismissFloatingCard(restoreBubble = false)
    bubbleView?.visibility = View.GONE
    cancelIdleDim()
    ui.postDelayed({ ScreenCaptureActivity.launch(this) }, 60L)
  }

  private fun handleScreenshotCaptured(filePath: String) {
    ui.post {
      draftImages.add(filePath)
      showFloatingNoteCard(showShotGuide = false)
      Toast.makeText(this, "已截取画面 ✓", Toast.LENGTH_SHORT).show()
    }
  }

  private fun handleScreenshotCancelled() {
    ui.post {
      if (draftTitle.isNotEmpty() || draftBody.isNotEmpty() || draftImages.isNotEmpty() || draftAudios.isNotEmpty()) {
        showFloatingNoteCard(showShotGuide = false)
      } else {
        bubbleView?.visibility = View.VISIBLE
        bubbleView?.alpha = 1f
        scheduleIdleDim()
      }
    }
  }

  private fun handleImagesPicked(paths: List<String>) {
    ui.post {
      draftImages.addAll(paths)
      showFloatingNoteCard(showShotGuide = false)
    }
  }

  private fun handleAudiosPicked(paths: List<String>) {
    ui.post {
      draftAudios.addAll(paths)
      showFloatingNoteCard(showShotGuide = false)
    }
  }

  private fun handleMediaPickerCancelled() {
    ui.post {
      showFloatingNoteCard(showShotGuide = false)
    }
  }

  private fun handleMicPermissionResult(granted: Boolean) {
    ui.post {
      if (pendingQuickVoiceAfterMic) {
        pendingQuickVoiceAfterMic = false
        if (granted) {
          startQuickVoiceOverlay()
        } else {
          bubbleView?.visibility = View.VISIBLE
          bubbleView?.alpha = 1f
          scheduleIdleDim()
          Toast.makeText(this, "未授予麦克风权限，无法快速录音", Toast.LENGTH_SHORT).show()
        }
        return@post
      }
      showFloatingNoteCard(showShotGuide = false)
      if (granted) {
        startVoiceRecording()
      } else {
        Toast.makeText(this, "未授予麦克风权限，无法录音", Toast.LENGTH_SHORT).show()
      }
    }
  }

  private fun defaultVoiceNoteTitle(): String {
    return try {
      "语音随记 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())
    } catch (_: Throwable) {
      "语音随记"
    }
  }

  /**
   * v3.0.0：悬浮球一级菜单「快速录音」——留在当前应用上方弹出轻盈录音胶囊，
   * 支持随时取消、展开悬浮窗补充文字/截屏，或一键静默保存为新语音随记。
   */
  private fun startQuickVoiceOverlay() {
    dismissQuickMenu()
    if (isRecordingAudio && quickVoicePillView != null) return
    if (isRecordingAudio) stopVoiceRecording(save = true)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
    ) {
      pendingQuickVoiceAfterMic = true
      bubbleView?.visibility = View.GONE
      cancelIdleDim()
      FloatingMediaPickerActivity.requestMic(this)
      return
    }

    dismissFloatingCard(restoreBubble = false)
    bubbleView?.visibility = View.GONE
    cancelIdleDim()
    startAsForeground(requireMic = true)
    if (!startVoiceRecording(showToast = false)) {
      bubbleView?.visibility = View.VISIBLE
      bubbleView?.alpha = 1f
      scheduleIdleDim()
      return
    }
    showQuickVoicePill()
  }

  private fun showQuickVoicePill() {
    dismissQuickVoicePill(restoreBubble = false)
    val wm = windowManager ?: return
    val th = FloatingBubbleStore.loadThemePalette(this)
    val pillBgColor = (th.paper and 0x00FFFFFF) or 0xF7000000.toInt()

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(16f), dp(14f), dp(16f), dp(13f))
      background = GradientDrawable().apply {
        setColor(pillBgColor)
        cornerRadius = dp(22f).toFloat()
        setStroke(dp(1f).coerceAtLeast(1), th.paperDeep)
      }
      elevation = dp(14f).toFloat()
      alpha = 0f
      translationY = dp(16f).toFloat()
    }

    // 顶部状态行：呼吸朱砂红点 + 正在录音 + 实时计时器
    val topRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val dot = View(this).apply {
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor("#D93829"))
      }
    }
    quickVoiceDotView = dot
    topRow.addView(dot, LinearLayout.LayoutParams(dp(9f), dp(9f)))

    topRow.addView(
      TextView(this).apply {
        text = "素记 · 正在录音"
        setTextColor(th.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(8f), 0, 0, 0)
      },
      LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
    )

    val timerView = TextView(this).apply {
      text = "00:00"
      setTextColor(Color.parseColor("#D93829"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
      typeface = Typeface.MONOSPACE
    }
    quickVoiceTimerText = timerView
    topRow.addView(timerView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    root.addView(topRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    // 操作按钮行：取消 / 展开补充 / 保存
    val btnRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(0, dp(12f), 0, 0)
    }
    fun makePillAction(label: String, bgColor: Int, textColor: Int, weight: Float, onClick: () -> Unit): TextView {
      return TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        background = GradientDrawable().apply {
          setColor(bgColor)
          cornerRadius = dp(12f).toFloat()
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
      }
    }

    val cancelBtn = makePillAction("取消", th.paperWarm, th.inkSoft, 0.9f) {
      finishQuickVoiceOverlay("cancel")
    }
    val expandBtn = makePillAction("展开补充", th.accentMist, th.accent, 1.15f) {
      finishQuickVoiceOverlay("expand")
    }.apply {
      (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8f)
    }
    val saveBtn = makePillAction("✓ 保存", th.accent, Color.WHITE, 1.05f) {
      finishQuickVoiceOverlay("save")
    }.apply {
      (layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8f)
    }

    btnRow.addView(cancelBtn)
    btnRow.addView(expandBtn)
    btnRow.addView(saveBtn)
    root.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    val (screenW, _) = realDisplaySize()
    val pillW = (screenW - dp(32f)).coerceAtMost(dp(320f)).coerceAtLeast(dp(260f))
    val params = WindowManager.LayoutParams(
      pillW,
      WindowManager.LayoutParams.WRAP_CONTENT,
      overlayWindowType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
      y = dp(92f)
    }

    try {
      wm.addView(root, params)
      quickVoicePillView = root
      root.animate().alpha(1f).translationY(0f).setDuration(200L).setInterpolator(DecelerateInterpolator()).start()
      quickVoiceDotAnimator?.cancel()
      quickVoiceDotAnimator = ValueAnimator.ofFloat(1f, 0.25f, 1f).apply {
        duration = 1100L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { anim ->
          quickVoiceDotView?.alpha = anim.animatedValue as Float
        }
        start()
      }
    } catch (err: Throwable) {
      NativeDiagLogger.error(this, TAG, "showQuickVoicePill failed", err)
      finishQuickVoiceOverlay("cancel")
    }
  }

  private fun dismissQuickVoicePill(restoreBubble: Boolean) {
    quickVoiceDotAnimator?.cancel()
    quickVoiceDotAnimator = null
    quickVoiceDotView = null
    quickVoiceTimerText = null
    val view = quickVoicePillView
    quickVoicePillView = null
    if (view != null) {
      try { windowManager?.removeView(view) } catch (_: Throwable) {}
    }
    if (restoreBubble && floatingCardView == null) {
      syncBubbleToCurrentOrientation(animate = false)
      bubbleView?.visibility = View.VISIBLE
      bubbleView?.alpha = 1f
      scheduleIdleDim()
    }
  }

  private fun finishQuickVoiceOverlay(mode: String) {
    if (mode == "cancel") {
      stopVoiceRecording(save = false, addToDraft = false)
      startAsForeground(requireMic = false)
      dismissQuickVoicePill(restoreBubble = true)
      Toast.makeText(this, "已取消录音", Toast.LENGTH_SHORT).show()
      return
    }
    val audioPath = stopVoiceRecording(save = true, addToDraft = false)
    startAsForeground(requireMic = false)
    if (audioPath == null) {
      dismissQuickVoicePill(restoreBubble = true)
      Toast.makeText(this, "录音为空，未保存", Toast.LENGTH_SHORT).show()
      return
    }
    if (mode == "expand") {
      dismissQuickVoicePill(restoreBubble = false)
      if (draftTitle.isBlank()) draftTitle = defaultVoiceNoteTitle()
      draftAudios.add(audioPath)
      showFloatingNoteCard(showShotGuide = false)
      return
    }
    // mode == "save"：原地静默入库，不离开当前应用
    dismissQuickVoicePill(restoreBubble = true)
    FloatingBubbleStore.enqueueQuickNote(
      context = this,
      targetNoteId = null,
      updateMode = null,
      title = defaultVoiceNoteTitle(),
      text = "",
      imagePaths = emptyList(),
      audioPaths = listOf(audioPath),
      openEditor = false,
    )
    drainAndNotifyInPlace(isUpdate = false, successToast = "已保存语音随记 ✓")
  }

  /** 在悬浮窗内直接从 Android 剪贴板粘贴图片（兼容三星截屏后自动入剪贴板）。 */
  private fun pasteClipboardImageInCard(): Boolean {
    return try {
      val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
      val clip = cm.primaryClip ?: run {
        Toast.makeText(this, "剪贴板中暂无图片", Toast.LENGTH_SHORT).show()
        return false
      }
      for (i in 0 until clip.itemCount) {
        val uri = clip.getItemAt(i)?.uri ?: continue
        val mime = contentResolver.getType(uri) ?: ""
        if (!mime.startsWith("image/") && !clip.description.hasMimeType("image/*")) continue
        val ext = when {
          mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
          mime.contains("webp") -> "webp"
          mime.contains("gif") -> "gif"
          else -> "png"
        }
        val outFile = File(cacheDir, "float_clip_${System.currentTimeMillis()}.$ext")
        ioExec.execute {
          val ok = try {
            contentResolver.openInputStream(uri)?.use { input ->
              FileOutputStream(outFile).use { output ->
                input.copyTo(output)
                output.flush()
              }
            }
            outFile.exists() && outFile.length() > 0L
          } catch (err: Throwable) {
            NativeDiagLogger.error(this, TAG, "pasteClipboardImageInCard io failed", err)
            false
          }
          ui.post {
            if (ok) {
              draftImages.add(outFile.absolutePath)
              cardShotHintBar?.visibility = View.GONE
              refreshAttachmentsStrip()
              Toast.makeText(this, "已粘贴剪贴板图片 ✓", Toast.LENGTH_SHORT).show()
            } else {
              Toast.makeText(this, "读取剪贴板图片失败", Toast.LENGTH_SHORT).show()
            }
          }
        }
        return true
      }
      Toast.makeText(this, "剪贴板中未检测到图片", Toast.LENGTH_SHORT).show()
      false
    } catch (err: Throwable) {
      NativeDiagLogger.error(this, TAG, "pasteClipboardImageInCard failed", err)
      Toast.makeText(this, "读取剪贴板图片失败", Toast.LENGTH_SHORT).show()
      false
    }
  }

  private fun toggleVoiceRecording() {
    if (isRecordingAudio) {
      stopVoiceRecording(save = true)
      return
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
    ) {
      syncDraftFromCardInputs()
      dismissFloatingCard(restoreBubble = false)
      FloatingMediaPickerActivity.requestMic(this)
      return
    }
    startVoiceRecording()
  }

  private fun startVoiceRecording(showToast: Boolean = true): Boolean {
    if (isRecordingAudio) return true
    startAsForeground(requireMic = true)
    val outFile = File(cacheDir, "float_rec_${System.currentTimeMillis()}.m4a")
    isRecordingAudio = true
    activeRecordingFile = outFile
    recordingStartedAtMs = System.currentTimeMillis()
    updateMicButtonUi()
    startRecordingTimer()
    ioExec.execute {
      try {
        val recorder = if (Build.VERSION.SDK_INT >= 31) {
          MediaRecorder(this)
        } else {
          @Suppress("DEPRECATION")
          MediaRecorder()
        }
        recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        recorder.setAudioEncodingBitRate(96000)
        recorder.setAudioSamplingRate(44100)
        recorder.setOutputFile(outFile.absolutePath)
        recorder.prepare()
        recorder.start()
        ui.post {
          if (!isRecordingAudio || activeRecordingFile != outFile) {
            ioExec.execute {
              try { recorder.stop() } catch (_: Throwable) {}
              try { recorder.reset() } catch (_: Throwable) {}
              try { recorder.release() } catch (_: Throwable) {}
              try { outFile.delete() } catch (_: Throwable) {}
            }
            return@post
          }
          mediaRecorder = recorder
          recordingStartedAtMs = System.currentTimeMillis()
          if (showToast) {
            Toast.makeText(this, "开始录音，再次点击麦克风结束", Toast.LENGTH_SHORT).show()
          }
        }
      } catch (err: Throwable) {
        NativeDiagLogger.error(this, TAG, "startVoiceRecording failed", err)
        try { outFile.delete() } catch (_: Throwable) {}
        ui.post {
          if (activeRecordingFile == outFile) {
            isRecordingAudio = false
            activeRecordingFile = null
            recTickRunnable?.let { ui.removeCallbacks(it); recTickRunnable = null }
            updateMicButtonUi()
            dismissQuickVoicePill(restoreBubble = true)
          }
          Toast.makeText(this, "启动录音失败，请检查麦克风权限", Toast.LENGTH_SHORT).show()
        }
      }
    }
    return true
  }

  private fun stopVoiceRecording(save: Boolean, addToDraft: Boolean = true): String? {
    recTickRunnable?.let { ui.removeCallbacks(it); recTickRunnable = null }
    val recorder = mediaRecorder
    val file = activeRecordingFile
    mediaRecorder = null
    activeRecordingFile = null
    isRecordingAudio = false
    updateMicButtonUi()
    if (!save) {
      ioExec.execute {
        if (recorder != null) {
          try { recorder.stop() } catch (_: Throwable) {}
          try { recorder.reset() } catch (_: Throwable) {}
          try { recorder.release() } catch (_: Throwable) {}
        }
        if (file != null) try { file.delete() } catch (_: Throwable) {}
      }
      return null
    }
    if (recorder != null) {
      try { recorder.stop() } catch (_: Throwable) {}
      ioExec.execute {
        try { recorder.reset() } catch (_: Throwable) {}
        try { recorder.release() } catch (_: Throwable) {}
      }
    }
    if (file != null && file.exists() && file.length() > 0L) {
      if (addToDraft) {
        draftAudios.add(file.absolutePath)
        refreshAttachmentsStrip()
        Toast.makeText(this, "录音已添加 ✓", Toast.LENGTH_SHORT).show()
      }
      return file.absolutePath
    } else if (file != null) {
      ioExec.execute { try { file.delete() } catch (_: Throwable) {} }
    }
    return null
  }

  private fun startRecordingTimer() {
    recTickRunnable?.let { ui.removeCallbacks(it) }
    val tick = object : Runnable {
      override fun run() {
        if (!isRecordingAudio) return
        val secs = ((System.currentTimeMillis() - recordingStartedAtMs) / 1000L).coerceAtLeast(0L)
        val formatted = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
        micTimerText?.text = formatted
        quickVoiceTimerText?.text = formatted
        ui.postDelayed(this, 300L)
      }
    }
    recTickRunnable = tick
    ui.post(tick)
  }

  private fun updateMicButtonUi() {
    val box = micBtnContainer ?: return
    val icon = micIconView ?: return
    val timer = micTimerText ?: return
    if (isRecordingAudio) {
      box.background = GradientDrawable().apply {
        setColor(Color.parseColor("#FDECEC"))
        cornerRadius = dp(8f).toFloat()
      }
      icon.activeColor = Color.parseColor("#D93829")
      timer.visibility = View.VISIBLE
      timer.setTextColor(Color.parseColor("#D93829"))
    } else {
      val th = FloatingBubbleStore.loadThemePalette(this)
      box.background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(8f).toFloat()
      }
      icon.activeColor = th.inkSoft
      timer.visibility = View.GONE
      timer.text = ""
    }
  }

  private fun syncDraftFromCardInputs() {
    cardTitleInput?.let { draftTitle = it.text?.toString() ?: "" }
    cardBodyInput?.let { draftBody = it.text?.toString() ?: "" }
  }

  private fun showFloatingNoteCard(showShotGuide: Boolean = false) {
    if (floatingCardView != null) {
      refreshAttachmentsStrip()
      if (showShotGuide) cardShotHintBar?.visibility = View.VISIBLE
      return
    }
    val wm = windowManager ?: return
    dismissQuickMenu()
    cancelIdleDim()
    bubbleView?.visibility = View.GONE

    val (screenW, screenH) = realDisplaySize()
    val minW = dp(264f)
    val maxW = (screenW - dp(12f)).coerceAtLeast(minW)
    val minH = dp(272f)
    val maxH = (screenH * 0.82f).toInt().coerceAtLeast(minH)
    val defaultW = (screenW - dp(24f)).coerceAtMost(dp(384f)).coerceIn(minW, maxW)
    val defaultH = dp(356f).coerceIn(minH, maxH)
    val (savedW, savedH) = FloatingBubbleStore.loadCardSize(this, defaultW, defaultH)
    val initW = savedW.coerceIn(minW, maxW)
    val initH = savedH.coerceIn(minH, maxH)

    val cardParams = WindowManager.LayoutParams(
      initW,
      initH,
      overlayWindowType(),
      WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      x = ((screenW - initW) / 2).coerceAtLeast(dp(6f))
      y = dp(60f)
      softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
    }

    val th = FloatingBubbleStore.loadThemePalette(this)
    val cardBgColor = (th.paper and 0x00FFFFFF) or 0xFA000000.toInt()
    val hintColor = if (th.isDark) Color.parseColor("#8A857C") else Color.parseColor("#A4A298")

    val cardFrame = FrameLayout(this).apply {
      isFocusable = true
      isFocusableInTouchMode = true
      background = GradientDrawable().apply {
        setColor(cardBgColor)
        cornerRadius = dp(18f).toFloat()
        setStroke(dp(1f).coerceAtLeast(1), th.paperDeep)
      }
      elevation = dp(14f).toFloat()
      clipToOutline = true
      alpha = 0f
      scaleX = 0.95f
      scaleY = 0.95f
    }

    val card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }

    // 1. 顶部可拖动标题栏（左侧带「‹ 笔记」返回找其他笔记入口）
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
      background = GradientDrawable().apply {
        setColor(th.paperWarm)
        cornerRadii = floatArrayOf(
          dp(18f).toFloat(), dp(18f).toFloat(),
          dp(18f).toFloat(), dp(18f).toFloat(),
          0f, 0f, 0f, 0f,
        )
      }
    }

    val backNotesBtn = TextView(this).apply {
      text = "‹ 笔记"
      setTextColor(th.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(dp(8f), dp(4f), dp(9f), dp(4f))
      background = GradientDrawable().apply {
        setColor(th.accentMist)
        cornerRadius = dp(8f).toFloat()
      }
      setOnClickListener { switchCardPage(PAGE_LIST) }
    }
    headerBackBtn = backNotesBtn
    header.addView(
      backNotesBtn,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        rightMargin = dp(8f)
      },
    )

    val hTitle = TextView(this).apply {
      text = "素记悬浮窗"
      setTextColor(th.inkSoft)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
      typeface = Typeface.DEFAULT_BOLD
      isSingleLine = true
    }
    headerTitleText = hTitle
    header.addView(hTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    fun makeHeaderBtn(label: String, highlight: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
      text = label
      setTextColor(if (highlight) Color.WHITE else th.inkSoft)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = if (highlight) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
      gravity = Gravity.CENTER
      setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
      background = GradientDrawable().apply {
        setColor(if (highlight) th.accent else th.paperDeep)
        cornerRadius = dp(8f).toFloat()
      }
      setOnClickListener { onClick() }
    }

    val newNoteBtn = makeHeaderBtn("+ 新建", highlight = true) {
      startFreshNoteInCard()
    }
    headerNewBtn = newNoteBtn
    header.addView(
      newNoteBtn,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        rightMargin = dp(6f)
      },
    )

    header.addView(makeHeaderBtn("⤢ 全屏") { openSujiInFloatingOrLastScreen(fromCard = true) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        rightMargin = dp(6f)
      })
    header.addView(makeHeaderBtn("收起") {
      if (isRecordingAudio) stopVoiceRecording(save = true)
      syncDraftFromCardInputs()
      dismissFloatingCard(restoreBubble = true)
    })

    var dragDownX = 0f
    var dragDownY = 0f
    var dragStartX = 0
    var dragStartY = 0
    var headerDragW = 0
    var headerDragH = 0
    header.setOnTouchListener { _, ev ->
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          dragDownX = ev.rawX
          dragDownY = ev.rawY
          dragStartX = cardParams.x
          dragStartY = cardParams.y
          val (w, h) = realDisplaySize()
          headerDragW = w
          headerDragH = h
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = (ev.rawX - dragDownX).toInt()
          val dy = (ev.rawY - dragDownY).toInt()
          cardParams.x = (dragStartX + dx).coerceIn(0, (headerDragW - cardParams.width).coerceAtLeast(0))
          cardParams.y = (dragStartY + dy).coerceIn(dp(24f), (headerDragH - dp(120f)).coerceAtLeast(dp(24f)))
          scheduleCardLayoutUpdate(cardFrame, cardParams)
          true
        }
        else -> false
      }
    }
    card.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    // ========= 页面 A：悬浮编辑页 =========
    val editorPage = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    editorPageContainer = editorPage

    // 2. 四大媒体快捷工具栏（插入图片 / 粘贴剪贴板图片 / 插入音频 / 现场录音）
    val mediaBar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(10f), dp(5f), dp(10f), dp(4f))
      setBackgroundColor(th.paperWarm)
    }

    fun addToolbarIconBtn(iconType: Int, desc: String, onClick: () -> Unit): LinearLayout {
      val container = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = desc
        setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
        background = GradientDrawable().apply {
          setColor(Color.TRANSPARENT)
          cornerRadius = dp(8f).toFloat()
        }
        setOnClickListener { onClick() }
      }
      val icon = ToolbarIconView(this, iconType).apply {
        activeColor = th.inkSoft
      }
      container.addView(icon, LinearLayout.LayoutParams(dp(24f), dp(24f)))
      mediaBar.addView(
        container,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
          rightMargin = dp(4f)
        },
      )
      return container
    }

    addToolbarIconBtn(ToolbarIconView.ICON_IMAGE, "插入图片") {
      syncDraftFromCardInputs()
      dismissFloatingCard(restoreBubble = false)
      FloatingMediaPickerActivity.pickImages(this)
    }
    addToolbarIconBtn(ToolbarIconView.ICON_CLIPBOARD_IMAGE, "粘贴剪贴板图片") {
      pasteClipboardImageInCard()
    }
    addToolbarIconBtn(ToolbarIconView.ICON_AUDIO, "插入音频文件") {
      syncDraftFromCardInputs()
      dismissFloatingCard(restoreBubble = false)
      FloatingMediaPickerActivity.pickAudios(this)
    }

    val micBox = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      contentDescription = "开始或停止录音"
      setPadding(dp(6f), dp(4f), dp(8f), dp(4f))
      setOnClickListener { toggleVoiceRecording() }
    }
    val micIcon = ToolbarIconView(this, ToolbarIconView.ICON_MIC).apply {
      activeColor = th.inkSoft
    }
    val micTimer = TextView(this).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      typeface = Typeface.MONOSPACE
      visibility = View.GONE
      setPadding(dp(3f), 0, 0, 0)
    }
    micBox.addView(micIcon, LinearLayout.LayoutParams(dp(24f), dp(24f)))
    micBox.addView(micTimer)
    micBtnContainer = micBox
    micIconView = micIcon
    micTimerText = micTimer
    mediaBar.addView(micBox)
    updateMicButtonUi()

    mediaBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    mediaBar.addView(TextView(this).apply {
      text = "右下角拖大小"
      setTextColor(hintColor)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
    })

    editorPage.addView(mediaBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    editorPage.addView(View(this).apply { setBackgroundColor(th.paperDeep) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f).coerceAtLeast(1)))

    // 3. 主体编辑区（weight=1f 随悬浮窗高度自由拉伸）
    val contentBox = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
    }

    val titleEdit = EditText(this).apply {
      hint = "标题（可选，默认取首行）"
      setText(draftTitle)
      setTextColor(th.ink)
      setHintTextColor(hintColor)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
      typeface = Typeface.DEFAULT_BOLD
      isSingleLine = true
      background = null
      setPadding(0, dp(2f), 0, dp(5f))
    }
    cardTitleInput = titleEdit
    contentBox.addView(titleEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    contentBox.addView(View(this).apply { setBackgroundColor(th.paperDeep) },
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f).coerceAtLeast(1)))

    // 打开含图片/录音的已有笔记时展示无损只读摘要卡，下方输入直接追加到笔记末尾
    val previewCard = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      visibility = View.GONE
      setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
      background = GradientDrawable().apply {
        setColor(th.paperWarm)
        cornerRadius = dp(10f).toFloat()
      }
    }
    val previewMeta = TextView(this).apply {
      setTextColor(th.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
      typeface = Typeface.DEFAULT_BOLD
    }
    val previewBody = TextView(this).apply {
      setTextColor(th.inkSoft)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      maxLines = 3
      setPadding(0, dp(3f), 0, 0)
    }
    previewCard.addView(previewMeta)
    previewCard.addView(previewBody)
    existingPreviewCard = previewCard
    existingPreviewMeta = previewMeta
    existingPreviewBody = previewBody
    contentBox.addView(
      previewCard,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(6f)
      },
    )

    val bodyEdit = EditText(this).apply {
      hint = "随手记录想法，不打断当前页面…"
      setText(draftBody)
      setTextColor(th.inkSoft)
      setHintTextColor(hintColor)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      gravity = Gravity.TOP or Gravity.START
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      isVerticalScrollBarEnabled = true
      background = null
      setPadding(0, dp(7f), 0, dp(6f))
    }
    cardBodyInput = bodyEdit
    contentBox.addView(bodyEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    // 三星 / Android 11+ 未开启或被系统休眠暂停无障碍快捷截屏时的友好引导条
    val shotStalled = FloralAccessibilityService.getState(this) == "stalled"
    val shotGuide = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      visibility = if (showShotGuide) View.VISIBLE else View.GONE
      setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
      background = GradientDrawable().apply {
        setColor(th.accentMist)
        cornerRadius = dp(10f).toFloat()
        setStroke(dp(1f).coerceAtLeast(1), th.paperDeep)
      }
    }
    shotGuide.addView(TextView(this).apply {
      text = if (shotStalled) {
        "「素记快捷截屏」系统开关已开但被系统休眠暂停：关闭再重开一次即可恢复（建议把素记电池设为不受限制），也可直接贴刚截的图。"
      } else {
        "免弹窗不黑屏截屏（兼容三星 S24U）：开启「素记快捷截屏」一次授权即可永久一键截屏，也可直接贴系统刚截的图。"
      }
      setTextColor(th.inkSoft)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
    })
    val guideBtns = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      setPadding(0, dp(6f), 0, 0)
    }
    fun makeGuidePill(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
      text = label
      setTextColor(if (primary) Color.WHITE else th.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
      background = GradientDrawable().apply {
        setColor(if (primary) th.accent else th.paperWarm)
        cornerRadius = dp(99f).toFloat()
      }
      setOnClickListener { onClick() }
    }
    guideBtns.addView(makeGuidePill(if (shotStalled) "恢复快捷截屏" else "开启无弹窗截屏", primary = true) {
      syncDraftFromCardInputs()
      dismissFloatingCard(restoreBubble = true)
      FloralAccessibilityService.openAccessibilitySettings(this)
    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
      rightMargin = dp(6f)
    })
    guideBtns.addView(makeGuidePill("贴剪贴板截图", primary = false) {
      pasteClipboardImageInCard()
    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
      rightMargin = dp(6f)
    })
    guideBtns.addView(makeGuidePill("关闭", primary = false) {
      shotGuide.visibility = View.GONE
    })
    shotGuide.addView(guideBtns)
    cardShotHintBar = shotGuide
    contentBox.addView(
      shotGuide,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(6f)
      },
    )

    // 附件缩略图 & 音频条（点击缩略图可直接编辑标注/裁剪图片！）
    val thumbRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    cardThumbContainer = thumbRow
    val thumbScroll = HorizontalScrollView(this).apply {
      isHorizontalScrollBarEnabled = false
      visibility = View.GONE
      addView(thumbRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    cardThumbScroll = thumbScroll
    contentBox.addView(
      thumbScroll,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(6f)
      },
    )

    // 输入法上方快捷编辑栏（仅获焦或软键盘可见时显示，绝不破坏中文 IME composition）
    val formatBar = FloatingNoteFormatBarController(this, th)
    cardFormatBar = formatBar
    contentBox.addView(
      formatBar.rootView,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(4f)
      },
    )

    // 底部操作栏：支持手指向右滑动直接返回找其他笔记！
    val footer = SwipeableFooterLayout(
      context = this,
      onSwipeRight = { switchCardPage(PAGE_LIST) },
    ).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(0, dp(2f), dp(14f), 0)
    }

    val footerRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }

    footerRow.addView(TextView(this).apply {
      text = "📸 截屏插图"
      setTextColor(th.accent)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(dp(11f), dp(7f), dp(11f), dp(7f))
      background = GradientDrawable().apply {
        setColor(th.accentMist)
        cornerRadius = dp(99f).toFloat()
      }
      setOnClickListener { triggerScreenshotCapture(fromCard = true) }
    })

    footerRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

    footerRow.addView(TextView(this).apply {
      text = "清空"
      setTextColor(hintColor)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      setPadding(dp(8f), dp(7f), dp(8f), dp(7f))
      setOnClickListener {
        if (isRecordingAudio) stopVoiceRecording(save = false)
        draftTitle = ""
        draftBody = ""
        draftImages.clear()
        draftImageOriginals.clear()
        draftAudios.clear()
        cardTitleInput?.setText("")
        cardBodyInput?.setText("")
        refreshAttachmentsStrip()
      }
    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
      rightMargin = dp(4f)
    })

    val onAccentFg = onAccentTextColor(th.accent)
    val saveBtn = TextView(this).apply {
      text = "保存笔记"
      setTextColor(onAccentFg)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
      background = GradientDrawable().apply {
        setColor(th.accent)
        cornerRadius = dp(99f).toFloat()
      }
      setOnClickListener { saveFloatingDraftInPlace() }
    }
    saveBtnText = saveBtn
    footerRow.addView(saveBtn)
    footer.addView(footerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    // 底部柔和手势指示条（提示单手右滑底部栏即可切去笔记列表）
    val swipeHint = TextView(this).apply {
      text = "→ 右滑底部栏找其他笔记"
      gravity = Gravity.CENTER
      setTextColor(Color.parseColor("#B5AFA2"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
      setPadding(0, dp(4f), 0, 0)
    }
    footer.addView(swipeHint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    contentBox.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    editorPage.addView(contentBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    card.addView(editorPage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    // ========= 页面 B：悬浮笔记列表页（找其他笔记 / 检索 / 点开编辑或追加） =========
    val listPage = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      visibility = View.GONE
      setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
    }
    listPageContainer = listPage

    val searchBox = EditText(this).apply {
      hint = "🔍 搜索其他笔记标题或内容…"
      setText(listSearchQuery)
      setTextColor(th.ink)
      setHintTextColor(hintColor)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      isSingleLine = true
      setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
      background = GradientDrawable().apply {
        setColor(th.paperWarm)
        cornerRadius = dp(10f).toFloat()
      }
      addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
          listSearchQuery = s?.toString() ?: ""
          renderLocalNotesList()
        }
      })
    }
    listSearchInput = searchBox
    listPage.addView(
      searchBox,
      LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(8f)
      },
    )

    val listItems = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    listItemsContainer = listItems
    val listScroll = ScrollView(this).apply {
      isVerticalScrollBarEnabled = true
      addView(listItems, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }
    listPage.addView(listScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

    val listFooter = SwipeableFooterLayout(
      context = this,
      onSwipeLeft = { switchCardPage(PAGE_EDITOR) },
    ).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(0, dp(6f), dp(14f), 0)
    }
    val listFooterRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    listFooterRow.addView(TextView(this).apply {
      text = "← 左滑返回编辑"
      setTextColor(Color.parseColor("#8A8A80"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      setPadding(dp(4f), dp(6f), dp(8f), dp(6f))
      setOnClickListener { switchCardPage(PAGE_EDITOR) }
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    listFooterRow.addView(TextView(this).apply {
      text = "+ 新建笔记"
      setTextColor(onAccentFg)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
      background = GradientDrawable().apply {
        setColor(th.accent)
        cornerRadius = dp(99f).toFloat()
      }
      setOnClickListener { startFreshNoteInCard() }
    })
    listFooter.addView(listFooterRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    listPage.addView(listFooter, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    card.addView(listPage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    cardFrame.addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

    // 4. 右下角拖拽调节高宽手柄
    val gripSize = dp(26f)
    val grip = ResizeGripView(this).apply {
      contentDescription = "拖动调节悬浮窗高宽"
    }
    var resizeDownX = 0f
    var resizeDownY = 0f
    var resizeStartW = 0
    var resizeStartH = 0
    var resizeDispW = 0
    var resizeDispH = 0
    grip.setOnTouchListener { _, ev ->
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          resizeDownX = ev.rawX
          resizeDownY = ev.rawY
          resizeStartW = cardParams.width
          resizeStartH = cardParams.height
          val (w, h) = realDisplaySize()
          resizeDispW = w
          resizeDispH = h
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val curMaxW = (resizeDispW - dp(12f)).coerceAtLeast(minW)
          val curMaxH = (resizeDispH * 0.82f).toInt().coerceAtLeast(minH)
          val nextW = (resizeStartW + (ev.rawX - resizeDownX).toInt()).coerceIn(minW, curMaxW)
          val nextH = (resizeStartH + (ev.rawY - resizeDownY).toInt()).coerceIn(minH, curMaxH)
          cardParams.width = nextW
          cardParams.height = nextH
          if (cardParams.x + nextW > resizeDispW) {
            cardParams.x = (resizeDispW - nextW).coerceAtLeast(0)
          }
          scheduleCardLayoutUpdate(cardFrame, cardParams)
          true
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          FloatingBubbleStore.saveCardSize(this, cardParams.width, cardParams.height)
          true
        }
        else -> false
      }
    }
    cardFrame.addView(
      grip,
      FrameLayout.LayoutParams(gripSize, gripSize).apply {
        gravity = Gravity.BOTTOM or Gravity.END
      },
    )

    try {
      wm.addView(cardFrame, cardParams)
      floatingCardView = cardFrame
      floatingCardParams = cardParams
      cardFormatBar?.attachToCard(cardFrame, titleEdit, bodyEdit) { cardPageMode == PAGE_EDITOR }
      refreshEditorModeUi()
      refreshAttachmentsStrip()
      applyCardPageVisibility()
      cardFrame.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(170L).setInterpolator(DecelerateInterpolator()).start()
      if (cardPageMode == PAGE_EDITOR) {
        bodyEdit.requestFocus()
        bodyEdit.setSelection(bodyEdit.text?.length ?: 0)
        if (!showShotGuide) {
          ui.postDelayed({
            try {
              val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
              imm?.showSoftInput(bodyEdit, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Throwable) {}
          }, 120L)
        }
      }
    } catch (err: Throwable) {
      NativeDiagLogger.error(this, TAG, "showFloatingNoteCard failed", err)
      bubbleView?.visibility = View.VISIBLE
    }
  }

  private fun switchCardPage(nextPage: Int) {
    if (nextPage == PAGE_LIST) {
      syncDraftFromCardInputs()
      floatingCardView?.requestFocus()
      cardTitleInput?.clearFocus()
      cardBodyInput?.clearFocus()
      cardFormatBar?.syncVisibility(forceHide = true)
      floatingCardView?.let { v ->
        try {
          val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
          imm?.hideSoftInputFromWindow(v.windowToken, 0)
        } catch (_: Throwable) {}
      }
    }
    cardPageMode = nextPage
    applyCardPageVisibility()
    if (nextPage == PAGE_EDITOR) {
      cardFormatBar?.syncVisibility(forceHide = false)
    }
  }

  private fun applyCardPageVisibility() {
    val isList = cardPageMode == PAGE_LIST
    editorPageContainer?.visibility = if (isList) View.GONE else View.VISIBLE
    listPageContainer?.visibility = if (isList) View.VISIBLE else View.GONE
    headerBackBtn?.visibility = if (isList) View.GONE else View.VISIBLE
    headerNewBtn?.visibility = if (isList) View.VISIBLE else View.GONE
    if (isList) {
      headerTitleText?.text = "全部笔记 (${cachedLocalNotes.size})"
      val gen = ++listQueryGen
      ioExec.execute {
        val loaded = FloatingLocalNoteReader.listNotes(this)
        synchronized(cachedNotePlainBodies) { cachedNotePlainBodies.clear() }
        ui.post {
          if (gen != listQueryGen) return@post
          cachedLocalNotes = loaded
          headerTitleText?.text = "全部笔记 (${cachedLocalNotes.size})"
          renderLocalNotesList()
        }
      }
    } else {
      refreshEditorModeUi()
    }
  }

  private fun refreshEditorModeUi() {
    val isAppend = editingNoteId != null && editingUpdateMode == "append"
    val isReplace = editingNoteId != null && editingUpdateMode == "replace"
    headerTitleText?.text = when {
      isAppend -> "追加到已有笔记"
      isReplace -> "编辑已有笔记"
      else -> "素记悬浮窗"
    }
    saveBtnText?.text = when {
      isAppend -> "追加保存"
      isReplace -> "保存修改"
      else -> "保存笔记"
    }
    when {
      isAppend -> {
        existingPreviewCard?.visibility = View.VISIBLE
        existingPreviewBody?.visibility = View.VISIBLE
        existingPreviewMeta?.text = if (editingNoteMasked) {
          "🔒 防窥追加模式 · 原文已遮蔽，保存将追加至末尾"
        } else {
          "📎 无损追加模式 · 已保留原正文与 $editingExistingMediaCount 个媒体"
        }
        existingPreviewBody?.text = editingExistingPreview.ifBlank { "（该笔记仅含图片/录音）" }
        cardBodyInput?.hint = "在末尾追加新文字、截图或录音…"
      }
      isReplace -> {
        existingPreviewCard?.visibility = View.VISIBLE
        existingPreviewBody?.visibility = View.GONE
        existingPreviewMeta?.text = if (isLoadingExistingNote) {
          "⏳ 正在加载原笔记正文…"
        } else {
          "✎ 全文编辑模式 · 直接修改正文，保存将覆盖原笔记"
        }
        cardBodyInput?.hint = if (isLoadingExistingNote) {
          "正在加载笔记正文…"
        } else {
          "原笔记正文为空，可直接输入内容（保存将更新原笔记）…"
        }
      }
      else -> {
        existingPreviewCard?.visibility = View.GONE
        existingPreviewBody?.visibility = View.VISIBLE
        cardBodyInput?.hint = "随手记录想法，不打断当前页面…"
      }
    }
  }

  private fun startFreshNoteInCard() {
    if (isRecordingAudio) stopVoiceRecording(save = true)
    openNoteGen++
    isLoadingExistingNote = false
    editingNoteId = null
    editingUpdateMode = null
    editingNoteMasked = false
    editingExistingPreview = ""
    editingExistingMediaCount = 0
    draftTitle = ""
    draftBody = ""
    draftImages.clear()
    draftImageOriginals.clear()
    draftAudios.clear()
    cardTitleInput?.setText("")
    cardBodyInput?.setText("")
    cardPageMode = PAGE_EDITOR
    applyCardPageVisibility()
    refreshAttachmentsStrip()
    cardBodyInput?.requestFocus()
  }

  private fun openExistingNoteInCard(note: FloatingLocalNote) {
    if (isRecordingAudio) stopVoiceRecording(save = true)
    val gen = ++openNoteGen
    editingNoteId = note.id
    editingNoteMasked = note.masked
    draftTitle = note.title
    draftImages.clear()
    draftImageOriginals.clear()
    draftAudios.clear()
    if (note.masked) {
      isLoadingExistingNote = false
      editingUpdateMode = "append"
      editingExistingPreview = "🔒 防窥笔记已遮蔽原文，可安全追加记录"
      editingExistingMediaCount = 0
      draftBody = ""
      cardTitleInput?.setText(draftTitle)
      cardBodyInput?.setText(draftBody)
      cardPageMode = PAGE_EDITOR
      applyCardPageVisibility()
      refreshAttachmentsStrip()
      cardBodyInput?.requestFocus()
      cardBodyInput?.setSelection(cardBodyInput?.text?.length ?: 0)
      return
    }

    isLoadingExistingNote = true
    editingUpdateMode = "replace"
    editingExistingPreview = ""
    editingExistingMediaCount = 0
    draftBody = ""
    cardTitleInput?.setText(draftTitle)
    cardBodyInput?.setText("")
    cardPageMode = PAGE_EDITOR
    applyCardPageVisibility()
    refreshAttachmentsStrip()

    ioExec.execute {
      val loaded = FloatingLocalNoteReader.readNoteBody(this, note)
      ui.post {
        if (gen != openNoteGen || floatingCardView == null || editingNoteId != note.id) return@post
        isLoadingExistingNote = false
        val resolvedTitle = loaded.resolvedTitle?.takeIf { it.isNotBlank() }
        if (resolvedTitle != null) {
          draftTitle = resolvedTitle
          cardTitleInput?.setText(draftTitle)
        }
        if (loaded.hasEmbeddedMedia) {
          editingUpdateMode = "append"
          editingExistingPreview = loaded.plainText
          editingExistingMediaCount = loaded.mediaCount
          draftBody = ""
        } else {
          editingUpdateMode = "replace"
          editingExistingPreview = ""
          editingExistingMediaCount = 0
          draftBody = loaded.plainText
        }
        cardBodyInput?.setText(draftBody)
        refreshEditorModeUi()
        cardBodyInput?.requestFocus()
        cardBodyInput?.setSelection(cardBodyInput?.text?.length ?: 0)
      }
    }
  }

  private fun renderLocalNotesList() {
    if (listItemsContainer == null) return
    val rawQ = listSearchQuery.trim().replace("\u3000", " ").lowercase(Locale.getDefault())
    val terms = rawQ.split(wsSplitRe).filter { it.isNotEmpty() }
    val snapshot = cachedLocalNotes
    if (terms.isEmpty()) {
      bindLocalNotesListUi(snapshot, emptyQuery = true)
      return
    }
    val gen = ++listQueryGen
    ioExec.execute {
      val filtered = snapshot.filter { note ->
        val metaHaystack = (note.title + " " + (if (note.masked) "" else note.preview) + " " + note.category)
          .replace("\u3000", " ")
          .lowercase(Locale.getDefault())
        if (terms.all { metaHaystack.contains(it) }) {
          true
        } else if (note.masked) {
          false
        } else {
          val body = synchronized(cachedNotePlainBodies) { cachedNotePlainBodies[note.id] }
            ?: FloatingLocalNoteReader.readNoteBody(this, note).plainText
              .replace("\u3000", " ")
              .lowercase(Locale.getDefault())
              .also { parsed -> synchronized(cachedNotePlainBodies) { cachedNotePlainBodies[note.id] = parsed } }
          val fullHaystack = metaHaystack + " " + body
          terms.all { fullHaystack.contains(it) }
        }
      }
      ui.post {
        if (gen == listQueryGen) bindLocalNotesListUi(filtered, emptyQuery = false)
      }
    }
  }

  private fun bindLocalNotesListUi(filtered: List<FloatingLocalNote>, emptyQuery: Boolean) {
    val container = listItemsContainer ?: return
    container.removeAllViews()
    if (filtered.isEmpty()) {
      container.addView(TextView(this).apply {
        text = if (emptyQuery) "还没有笔记，点右上角「+ 新建」开始记录" else "未找到匹配的笔记"
        gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#9C9A90"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(12f), dp(28f), dp(12f), dp(28f))
      })
      return
    }
    val th = FloatingBubbleStore.loadThemePalette(this)
    val itemBg = if (th.isDark) th.paperWarm else Color.WHITE
    val subColor = if (th.isDark) Color.parseColor("#9B958C") else Color.parseColor("#75736A")
    for (note in filtered) {
      val isSelected = note.id == editingNoteId
      val row = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(11f), dp(9f), dp(11f), dp(9f))
        background = GradientDrawable().apply {
          setColor(if (isSelected) th.accentMist else itemBg)
          cornerRadius = dp(11f).toFloat()
          setStroke(dp(1f).coerceAtLeast(1), if (isSelected) th.accent else th.paperDeep)
        }
        setOnClickListener { openExistingNoteInCard(note) }
      }
      val topRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
      }
      val baseTitle = note.title.ifBlank { note.preview.take(18).ifBlank { "无标题笔记" } }
      topRow.addView(TextView(this).apply {
        text = if (note.pinned) "📌 $baseTitle" else baseTitle
        setTextColor(th.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.DEFAULT_BOLD
        isSingleLine = true
      }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      val shortTime = if (note.updatedAt.length >= 16) note.updatedAt.substring(5, 16).replace("T", " ") else ""
      if (shortTime.isNotEmpty()) {
        topRow.addView(TextView(this).apply {
          text = shortTime
          setTextColor(subColor)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
          setPadding(dp(6f), 0, 0, 0)
        })
      }
      row.addView(topRow)

      if (note.category.isNotBlank()) {
        row.addView(TextView(this).apply {
          text = "📁 ${note.category}"
          setTextColor(th.accent)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
          setPadding(0, dp(2f), 0, 0)
          isSingleLine = true
        })
      }
      val previewLine = note.preview.trim()
      if (previewLine.isNotEmpty()) {
        row.addView(TextView(this).apply {
          text = previewLine
          setTextColor(subColor)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
          maxLines = 2
          setPadding(0, dp(3f), 0, 0)
        })
      }
      container.addView(
        row,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
          bottomMargin = dp(6f)
        },
      )
    }
  }

  private fun openFloatingImageEditor(imageIndex: Int) {
    if (imageIndex < 0 || imageIndex >= draftImages.size) return
    val path = draftImages[imageIndex]
    if (!File(path).isFile) {
      Toast.makeText(this, "无法读取该图片", Toast.LENGTH_SHORT).show()
      return
    }
    syncDraftFromCardInputs()
    floatingCardView?.visibility = View.GONE
    val originalPath = draftImageOriginals[path]?.takeIf { File(it).isFile }
    try {
      FloatingImageAnnotatorActivity.launch(this, imageIndex, path, originalPath)
    } catch (err: Throwable) {
      NativeDiagLogger.error(this, TAG, "launch FloatingImageAnnotatorActivity failed", err)
      floatingCardView?.visibility = View.VISIBLE
      Toast.makeText(this, "无法打开图片标注", Toast.LENGTH_SHORT).show()
    }
  }

  private fun handleImageAnnotated(imageIndex: Int, newPath: String, originalPath: String?) {
    ui.post {
      if (imageIndex in draftImages.indices) {
        val prevPath = draftImages[imageIndex]
        val trueOriginal = originalPath?.takeIf { File(it).isFile }
          ?: draftImageOriginals[prevPath]?.takeIf { File(it).isFile }
          ?: prevPath.takeIf { File(it).isFile }
        draftImages[imageIndex] = newPath
        draftImageOriginals.remove(prevPath)
        if (trueOriginal != null && trueOriginal != newPath) {
          draftImageOriginals[newPath] = trueOriginal
        }
        // 清理上一次中间产物（保留原始图以支持再次「恢复原图」）
        if (prevPath != newPath && prevPath != trueOriginal) {
          runCatching { File(prevPath).delete() }
        }
      }
      floatingCardView?.visibility = View.VISIBLE
      refreshAttachmentsStrip()
    }
  }

  private fun handleImageAnnotateCancelled() {
    ui.post {
      floatingCardView?.visibility = View.VISIBLE
    }
  }

  private fun dismissFloatingImageEditor() {
    FloatingImageAnnotatorActivity.finishIfActive()
  }

  private fun decodeThumbnail(path: String, reqSize: Int): Bitmap? {
    return try {
      val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(path, opts)
      var sample = 1
      while (opts.outWidth / sample > reqSize * 2 || opts.outHeight / sample > reqSize * 2) {
        sample *= 2
      }
      BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (_: Throwable) {
      null
    }
  }

  private fun refreshAttachmentsStrip() {
    val container = cardThumbContainer ?: return
    val scroll = cardThumbScroll ?: return
    container.removeAllViews()
    if (draftImages.isEmpty() && draftAudios.isEmpty()) {
      scroll.visibility = View.GONE
      return
    }
    scroll.visibility = View.VISIBLE

    val sizePx = dp(66f)
    for ((idx, path) in draftImages.toList().withIndex()) {
      val wrapper = FrameLayout(this).apply {
        background = GradientDrawable().apply {
          setColor(Color.parseColor("#ECE6D8"))
          cornerRadius = dp(10f).toFloat()
        }
        clipToOutline = true
        setOnClickListener { openFloatingImageEditor(idx) }
      }
      val img = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        tag = path
        val cached = thumbCache.get(path)?.takeIf { !it.isRecycled }
        if (cached != null) {
          setImageBitmap(cached)
        } else {
          ioExec.execute {
            val bmp = decodeThumbnail(path, sizePx) ?: return@execute
            thumbCache.put(path, bmp)
            ui.post { if (tag == path && !bmp.isRecycled) setImageBitmap(bmp) }
          }
        }
      }
      wrapper.addView(img, FrameLayout.LayoutParams(sizePx, sizePx))

      // 底部半透明「✎ 编辑」条，一目了然点击即可裁剪/画笔/箭头/马赛克标注
      val editStrip = TextView(this).apply {
        text = "✎ 编辑"
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        gravity = Gravity.CENTER
        setBackgroundColor(Color.parseColor("#A61A1A18"))
        setPadding(0, dp(2f), 0, dp(2f))
      }
      wrapper.addView(
        editStrip,
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
          gravity = Gravity.BOTTOM
        },
      )

      val badgeSize = dp(19f)
      wrapper.addView(
        TextView(this).apply {
          text = "×"
          setTextColor(Color.WHITE)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
          gravity = Gravity.CENTER
          background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#CC3B2B28"))
          }
          setOnClickListener {
            draftImages.remove(path)
            draftImageOriginals.remove(path)
            refreshAttachmentsStrip()
          }
        },
        FrameLayout.LayoutParams(badgeSize, badgeSize).apply {
          gravity = Gravity.TOP or Gravity.END
          topMargin = dp(3f)
          rightMargin = dp(3f)
        },
      )
      container.addView(
        wrapper,
        LinearLayout.LayoutParams(sizePx, sizePx).apply { rightMargin = dp(8f) },
      )
    }

    val audioTh = FloatingBubbleStore.loadThemePalette(this)
    for ((idx, path) in draftAudios.toList().withIndex()) {
      val chip = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10f), dp(6f), dp(8f), dp(6f))
        background = GradientDrawable().apply {
          setColor(audioTh.accentMist)
          cornerRadius = dp(12f).toFloat()
          setStroke(dp(1f).coerceAtLeast(1), audioTh.paperDeep)
        }
      }
      val name = File(path).name
      val label = if (name.startsWith("float_rec_")) "🎙️ 录音 ${idx + 1}" else "🎵 ${name.take(12)}"
      chip.addView(TextView(this).apply {
        text = label
        setTextColor(audioTh.accent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.DEFAULT_BOLD
      })
      chip.addView(TextView(this).apply {
        text = " ×"
        setTextColor(audioTh.inkSoft)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(dp(4f), 0, 0, 0)
        setOnClickListener {
          draftAudios.remove(path)
          refreshAttachmentsStrip()
        }
      })
      container.addView(
        chip,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
          rightMargin = dp(8f)
        },
      )
    }
  }

  private fun dismissFloatingCard(restoreBubble: Boolean) {
    openNoteGen++
    isLoadingExistingNote = false
    dismissFloatingImageEditor()
    cardFormatBar?.detach()
    cardFormatBar = null
    val view = floatingCardView
    if (view != null) {
      try {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
      } catch (_: Throwable) {}
      try { windowManager?.removeView(view) } catch (_: Throwable) {}
    }
    floatingCardView = null
    floatingCardParams = null
    cardTitleInput = null
    cardBodyInput = null
    cardThumbContainer = null
    cardThumbScroll = null
    cardShotHintBar = null
    micBtnContainer = null
    micIconView = null
    micTimerText = null
    headerBackBtn = null
    headerTitleText = null
    headerNewBtn = null
    editorPageContainer = null
    listPageContainer = null
    listItemsContainer = null
    listSearchInput = null
    existingPreviewCard = null
    existingPreviewMeta = null
    existingPreviewBody = null
    saveBtnText = null
    if (restoreBubble) {
      syncBubbleToCurrentOrientation(animate = false)
      bubbleView?.visibility = View.VISIBLE
      bubbleView?.alpha = 1f
      scheduleIdleDim()
    }
  }

  private fun saveFloatingDraftInPlace() {
    if (isLoadingExistingNote) {
      Toast.makeText(this, "笔记正文正在加载，请稍候", Toast.LENGTH_SHORT).show()
      return
    }
    if (isRecordingAudio) stopVoiceRecording(save = true)
    syncDraftFromCardInputs()
    val targetId = editingNoteId
    val mode = editingUpdateMode
    val title = draftTitle.trim()
    val body = draftBody.trim()
    val images = draftImages.filter { File(it).exists() }
    val originals = images.mapNotNull { p -> draftImageOriginals[p]?.takeIf { File(it).isFile }?.let { p to it } }.toMap()
    val audios = draftAudios.filter { File(it).exists() }
    if (targetId == null && title.isEmpty() && body.isEmpty() && images.isEmpty() && audios.isEmpty()) {
      Toast.makeText(this, "请先输入内容或添加图片/录音", Toast.LENGTH_SHORT).show()
      return
    }
    if (targetId != null && mode == "append" && body.isEmpty() && images.isEmpty() && audios.isEmpty() && title.isEmpty()) {
      Toast.makeText(this, "请先输入追加内容或添加图片/录音", Toast.LENGTH_SHORT).show()
      return
    }
    FloatingBubbleStore.enqueueQuickNote(
      context = this,
      targetNoteId = targetId,
      updateMode = mode,
      title = title,
      text = body,
      imagePaths = images,
      imageOriginals = originals,
      audioPaths = audios,
      openEditor = false,
    )
    clearCardDraftState()
    dismissFloatingCard(restoreBubble = true)
    drainAndNotifyInPlace(
      isUpdate = targetId != null,
      successToast = if (targetId != null) "已更新原笔记 ✓" else "已保存至素记 ✓",
    )
  }

  private fun clearCardDraftState() {
    editingNoteId = null
    editingUpdateMode = null
    editingNoteMasked = false
    isLoadingExistingNote = false
    editingExistingPreview = ""
    editingExistingMediaCount = 0
    draftTitle = ""
    draftBody = ""
    draftImages.clear()
    draftImageOriginals.clear()
    draftAudios.clear()
  }

  private fun drainAndNotifyInPlace(isUpdate: Boolean, successToast: String) {
    val appCtx = applicationContext
    QuickNoteIngestor.drainAsync(appCtx) { result ->
      MainActivity.onExternalQuickNoteDrained(result)
      ui.post { showDrainToast(result, isUpdate, successToast) }
    }
  }

  private fun showDrainToast(
    result: QuickNoteDrainResult,
    isUpdate: Boolean,
    successToast: String,
  ) {
    when {
      result.failedCount > 0 -> {
        val reason = result.lastError?.take(48).orEmpty().ifBlank { "请稍后重试" }
        Toast.makeText(this, "保存失败，草稿已保留：$reason", Toast.LENGTH_LONG).show()
      }
      isUpdate && result.missingTargetCount > 0 && !result.didIngest -> {
        Toast.makeText(this, "原笔记已不存在，未能更新", Toast.LENGTH_SHORT).show()
      }
      else -> {
        Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show()
      }
    }
  }

  private fun openSujiInFloatingOrLastScreen(fromCard: Boolean) {
    if (isRecordingAudio) stopVoiceRecording(save = true)
    dismissQuickMenu()
    dismissQuickVoicePill(restoreBubble = false)

    if (fromCard) {
      syncDraftFromCardInputs()
      val targetId = editingNoteId
      val mode = editingUpdateMode
      val title = draftTitle.trim()
      val body = draftBody.trim()
      val images = draftImages.filter { File(it).exists() }
      val originals = images.mapNotNull { p -> draftImageOriginals[p]?.takeIf { File(it).isFile }?.let { p to it } }.toMap()
      val audios = draftAudios.filter { File(it).exists() }
      val hasSubstantiveDraft =
        cardPageMode == PAGE_EDITOR &&
          (targetId != null || title.isNotEmpty() || body.isNotEmpty() || images.isNotEmpty() || audios.isNotEmpty())
      clearCardDraftState()
      dismissFloatingCard(restoreBubble = false)

      if (hasSubstantiveDraft) {
        val effectiveMode = if (targetId != null && body.isEmpty() && images.isEmpty() && audios.isEmpty()) "open" else mode
        FloatingBubbleStore.enqueueQuickNote(
          context = this,
          targetNoteId = targetId,
          updateMode = effectiveMode,
          title = title,
          text = body,
          imagePaths = images,
          imageOriginals = originals,
          audioPaths = audios,
          openEditor = true,
        )
        QuickNoteIngestor.drainAsync(applicationContext) { result ->
          MainActivity.onExternalQuickNoteDrained(result)
        }
      }
    } else {
      dismissFloatingCard(restoreBubble = false)
    }

    applyBubbleVisibility(false)
    val (screenW, screenH) = realDisplaySize()
    FloatingQuickLauncher.launchMainInFreeformOrFallback(this, screenW, screenH)
  }

  private fun isPointInTrashZone(cx: Float, cy: Float, screenW: Float, screenH: Float): Boolean {
    val landscape = screenW > screenH
    val targetX = screenW / 2f
    val targetY = screenH - dp(if (landscape) 64f else 84f)
    return hypot((cx - targetX).toDouble(), (cy - targetY).toDouble()) <= dp(92f).toDouble()
  }

  private fun showTrashZone() {
    if (trashView != null) return
    val wm = windowManager ?: return
    val (screenW, screenH) = realDisplaySize()
    val landscape = FloatingBubbleLayoutMath.isLandscape(screenW, screenH)
    val zone = TrashDropZoneView(this)
    zone.alpha = 0f
    zone.translationY = dp(24f).toFloat()
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      overlayWindowType(),
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
      y = dp(if (landscape) 20f else 44f)
    }
    try {
      wm.addView(zone, params)
      trashView = zone
      zone.animate().alpha(1f).translationY(0f).setDuration(160L).start()
    } catch (_: Throwable) {}
  }

  private fun hideTrashZone() {
    val zone = trashView ?: return
    trashView = null
    try { windowManager?.removeView(zone) } catch (_: Throwable) {}
  }

  private fun dismissTemporarilyByDrag() {
    FloatingBubbleStore.setTemporarilyDismissed(this, true)
    Toast.makeText(this, "已关闭悬浮球，下次打开素记时自动恢复", Toast.LENGTH_SHORT).show()
    stopSelf()
  }

  private fun snapToNearestEdge(view: View, params: WindowManager.LayoutParams, sizePx: Int) {
    val (width, height) = realDisplaySize()
    val placement = FloatingBubbleLayoutMath.resolveSnapAfterDrag(
      currentX = params.x,
      currentY = params.y,
      screenW = width,
      screenH = height,
      sizePx = sizePx,
      metrics = bubbleEdgeMetrics(),
    )
    currentPlacement = placement
    params.y = placement.y
    animateBubbleX(view, params, placement.activeX, durationMs = 220L)
    if (placement.landscape) {
      FloatingBubbleStore.saveLandscapePosition(this, placement.onRight, placement.y)
    } else {
      FloatingBubbleStore.savePosition(this, placement.activeX, placement.y)
    }
  }

  private fun cancelIdleDim() {
    idleDimRunnable?.let { ui.removeCallbacks(it); idleDimRunnable = null }
  }

  private fun scheduleIdleDim() {
    cancelIdleDim()
    val (screenW, screenH) = realDisplaySize()
    val placement = currentPlacement ?: computeCurrentPlacement(screenW, screenH, dp(54f)).also {
      currentPlacement = it
    }
    val runnable = Runnable {
      val v = bubbleView ?: return@Runnable
      val bp = bubbleParams ?: return@Runnable
      if (v.visibility != View.VISIBLE || quickMenuOverlay != null || floatingCardView != null || quickVoicePillView != null) {
        return@Runnable
      }
      v.animate().alpha(placement.idleAlpha).setDuration(260L).start()
      if (placement.landscape && bp.x != placement.idleX) {
        animateBubbleX(v, bp, placement.idleX, durationMs = 260L)
      }
    }
    idleDimRunnable = runnable
    ui.postDelayed(runnable, placement.idleDelayMs)
  }

  override fun onDestroy() {
    ui.removeCallbacksAndMessages(null)
    ioExec.shutdownNow()
    thumbCache.evictAll()
    orientationSyncRunnable = null
    if (activeService?.get() === this) {
      activeService = null
    }
    if (isRecordingAudio) stopVoiceRecording(save = false)
    cancelIdleDim()
    snapAnimator?.cancel()
    dismissQuickMenu()
    dismissQuickVoicePill(restoreBubble = false)
    dismissFloatingCard(restoreBubble = false)
    hideTrashZone()
    bubbleView?.let {
      try { windowManager?.removeView(it) } catch (_: Throwable) {}
    }
    bubbleView = null
    super.onDestroy()
  }

  companion object {
    private const val TAG = "FloralFloatingBubble"
    private const val CHANNEL_ID = "floral_quick_bubble"
    private const val NOTIFICATION_ID = 17322
    private const val ACTION_STOP = "com.suji.notes.ACTION_STOP_FLOATING"
    private const val EXTRA_SHOW_BUBBLE = "show_bubble"
    private const val PAGE_EDITOR = 0
    private const val PAGE_LIST = 1

    @Volatile
    private var activeService: WeakReference<FloatingBubbleService>? = null

    @Volatile
    var isAppInForeground: Boolean = false
      private set

    fun setAppInForeground(inFg: Boolean) {
      isAppInForeground = inFg
      if (inFg) {
        activeService?.get()?.applyBubbleVisibility(false)
      }
    }

    fun canDrawOverlays(context: Context): Boolean =
      Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun isEnabled(context: Context): Boolean = FloatingBubbleStore.isEnabled(context)

    fun setEnabledPref(context: Context, enabled: Boolean) {
      FloatingBubbleStore.setEnabled(context, enabled)
    }

    fun setBubbleVisible(visible: Boolean) {
      activeService?.get()?.applyBubbleVisibility(visible)
    }

    fun refreshTheme() {
      activeService?.get()?.applyThemeToBubble()
    }

    fun onScreenshotCaptured(filePath: String) {
      activeService?.get()?.handleScreenshotCaptured(filePath)
    }

    fun onScreenshotCancelled() {
      activeService?.get()?.handleScreenshotCancelled()
    }

    fun onImagesPicked(paths: List<String>) {
      activeService?.get()?.handleImagesPicked(paths)
    }

    fun onAudiosPicked(paths: List<String>) {
      activeService?.get()?.handleAudiosPicked(paths)
    }

    fun onMediaPickerCancelled() {
      activeService?.get()?.handleMediaPickerCancelled()
    }

    fun onMicPermissionResult(granted: Boolean) {
      activeService?.get()?.handleMicPermissionResult(granted)
    }

    fun onImageAnnotated(imageIndex: Int, newPath: String, originalPath: String?) {
      activeService?.get()?.handleImageAnnotated(imageIndex, newPath, originalPath)
    }

    fun onImageAnnotateCancelled() {
      activeService?.get()?.handleImageAnnotateCancelled()
    }

    fun start(context: Context, showBubble: Boolean = true) {
      if (!canDrawOverlays(context)) return
      val existing = activeService?.get()
      if (existing != null) {
        existing.applyBubbleVisibility(showBubble)
        return
      }
      val intent = Intent(context, FloatingBubbleService::class.java).apply {
        putExtra(EXTRA_SHOW_BUBBLE, showBubble)
      }
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (error: Throwable) {
        NativeDiagLogger.error(context, TAG, "start FloatingBubbleService failed", error)
      }
    }

    fun stop(context: Context) {
      try { context.stopService(Intent(context, FloatingBubbleService::class.java)) } catch (_: Throwable) {}
    }
  }
}
