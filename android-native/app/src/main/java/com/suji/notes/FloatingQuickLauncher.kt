package com.suji.notes

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build

internal data class FreeformBoundsPx(
  val left: Int,
  val top: Int,
  val right: Int,
  val bottom: Int,
)

/**
 * 悬浮球「全屏素记 / ⤢ 全屏」拉起助手（方案 8A）：
 * - 不写入空草稿进队列，完整保留 `MainActivity` 存活时的退出前界面，被杀后台则冷启动主页；
 * - API 24+ 优先通过居中 `launchBounds` + 反射兼容 `WINDOWING_MODE_FREEFORM(5)` 以系统小窗拉起；
 * - 若 ROM 禁止第三方自由窗口抛出异常或拒绝，则自动无缝回退普通 `startActivity(intent)`。
 */
internal object FloatingQuickLauncher {
  const val WINDOWING_MODE_FREEFORM = 5

  fun computeCenteredFreeformBounds(
    screenW: Int,
    screenH: Int,
    density: Float,
  ): FreeformBoundsPx {
    val safeW = screenW.coerceAtLeast(320)
    val safeH = screenH.coerceAtLeast(320)
    val d = density.coerceAtLeast(1f)
    val landscape = safeW > safeH
    val maxW = ((if (landscape) 520f else 420f) * d).toInt()
    val minW = (280f * d).toInt().coerceAtMost(safeW)
    val targetW = ((safeW * (if (landscape) 0.62f else 0.86f)).toInt())
      .coerceAtMost(maxW)
      .coerceIn(minW, safeW)

    val minH = (320f * d).toInt().coerceAtMost(safeH)
    val targetH = ((safeH * (if (landscape) 0.84f else 0.72f)).toInt())
      .coerceIn(minH, safeH)

    val left = ((safeW - targetW) / 2).coerceAtLeast(0)
    val top = ((safeH - targetH) / 2).coerceAtLeast(0)
    val right = (left + targetW).coerceAtMost(safeW)
    val bottom = (top + targetH).coerceAtMost(safeH)
    return FreeformBoundsPx(left = left, top = top, right = right, bottom = bottom)
  }

  fun buildMainActivityIntent(context: Context): Intent {
    return Intent(context, MainActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
  }

  fun launchMainInFreeformOrFallback(
    context: Context,
    screenW: Int,
    screenH: Int,
  ) {
    val intent = buildMainActivityIntent(context)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
      context.startActivity(intent)
      return
    }
    val bounds = computeCenteredFreeformBounds(
      screenW = screenW,
      screenH = screenH,
      density = context.resources.displayMetrics.density,
    )
    val options = runCatching {
      ActivityOptions.makeBasic().apply {
        setLaunchBounds(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom))
        runCatching {
          val method = ActivityOptions::class.java.getMethod(
            "setLaunchWindowingMode",
            Int::class.javaPrimitiveType,
          )
          method.invoke(this, WINDOWING_MODE_FREEFORM)
        }
      }
    }.getOrNull()

    if (options != null) {
      val started = runCatching {
        context.startActivity(intent, options.toBundle())
      }
      if (started.isSuccess) return
      NativeDiagLogger.log(
        context,
        "FloatingQuickLauncher",
        "freeform launch failed, fallback to normal startActivity: ${started.exceptionOrNull()?.message}",
      )
    }
    context.startActivity(intent)
  }
}
