package com.suji.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * 悬浮球一级菜单统一线性矢量图标（20×20dp 统一笔触、圆角端点），
 * 替代混用系统 Emoji 与细小字符，保持 4 项入口视觉密度与基线严格一致。
 */
internal class FloatingQuickMenuIconView(
  context: Context,
  private val iconType: Int,
  iconColor: Int = Color.BLACK,
) : View(context) {
  private val dp = context.resources.displayMetrics.density
  private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = iconColor
    style = Paint.Style.STROKE
    strokeWidth = 1.75f * dp
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = iconColor
    style = Paint.Style.FILL
  }
  private val rect = RectF()
  private val path = Path()

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val s = minOf(width, height).toFloat() * 0.80f
    val l = (width - s) / 2f
    val t = (height - s) / 2f
    val r = l + s
    val b = t + s

    when (iconType) {
      ICON_QUICK_NOTE -> {
        path.reset()
        path.moveTo(l + s * 0.72f, t + s * 0.14f)
        path.lineTo(l + s * 0.24f, t + s * 0.14f)
        path.quadTo(l + s * 0.12f, t + s * 0.14f, l + s * 0.12f, t + s * 0.26f)
        path.lineTo(l + s * 0.12f, b - s * 0.22f)
        path.quadTo(l + s * 0.12f, b - s * 0.10f, l + s * 0.24f, b - s * 0.10f)
        path.lineTo(r - s * 0.24f, b - s * 0.10f)
        path.quadTo(r - s * 0.12f, b - s * 0.10f, r - s * 0.12f, b - s * 0.22f)
        path.lineTo(r - s * 0.12f, t + s * 0.50f)
        canvas.drawPath(path, strokePaint)
        canvas.drawLine(l + s * 0.48f, b - s * 0.42f, r - s * 0.08f, t + s * 0.12f, strokePaint)
        canvas.drawLine(l + s * 0.28f, t + s * 0.44f, l + s * 0.48f, t + s * 0.44f, strokePaint)
        canvas.drawLine(l + s * 0.28f, t + s * 0.66f, l + s * 0.62f, t + s * 0.66f, strokePaint)
      }
      ICON_QUICK_VOICE -> {
        rect.set(l + s * 0.35f, t + s * 0.10f, r - s * 0.35f, t + s * 0.56f)
        canvas.drawRoundRect(rect, s * 0.15f, s * 0.15f, strokePaint)
        rect.set(l + s * 0.20f, t + s * 0.24f, r - s * 0.20f, t + s * 0.72f)
        canvas.drawArc(rect, 0f, 180f, false, strokePaint)
        canvas.drawLine(l + s * 0.50f, t + s * 0.72f, l + s * 0.50f, b - s * 0.10f, strokePaint)
        canvas.drawLine(l + s * 0.34f, b - s * 0.10f, r - s * 0.34f, b - s * 0.10f, strokePaint)
      }
      ICON_SCREENSHOT -> {
        val arm = s * 0.22f
        val x1 = l + s * 0.12f
        val y1 = t + s * 0.12f
        val x2 = r - s * 0.12f
        val y2 = b - s * 0.12f
        canvas.drawLine(x1, y1 + arm, x1, y1, strokePaint)
        canvas.drawLine(x1, y1, x1 + arm, y1, strokePaint)
        canvas.drawLine(x2 - arm, y1, x2, y1, strokePaint)
        canvas.drawLine(x2, y1, x2, y1 + arm, strokePaint)
        canvas.drawLine(x1, y2 - arm, x1, y2, strokePaint)
        canvas.drawLine(x1, y2, x1 + arm, y2, strokePaint)
        canvas.drawLine(x2 - arm, y2, x2, y2, strokePaint)
        canvas.drawLine(x2, y2, x2, y2 - arm, strokePaint)
        canvas.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.12f, strokePaint)
      }
      ICON_MINI_WINDOW -> {
        rect.set(l + s * 0.12f, t + s * 0.14f, r - s * 0.12f, b - s * 0.14f)
        canvas.drawRoundRect(rect, 2.4f * dp, 2.4f * dp, strokePaint)
        canvas.drawLine(l + s * 0.12f, t + s * 0.34f, r - s * 0.12f, t + s * 0.34f, strokePaint)
        rect.set(l + s * 0.44f, t + s * 0.46f, r - s * 0.22f, b - s * 0.24f)
        canvas.drawRoundRect(rect, 1.4f * dp, 1.4f * dp, strokePaint)
        canvas.drawCircle(l + s * 0.26f, t + s * 0.24f, 0.9f * dp, fillPaint)
      }
    }
  }

  companion object {
    const val ICON_QUICK_NOTE = 1
    const val ICON_QUICK_VOICE = 2
    const val ICON_SCREENSHOT = 3
    const val ICON_MINI_WINDOW = 4
  }
}
