package com.suji.notes

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.crossfade
import com.suji.notes.core.SujiRepository
import com.suji.notes.ui.theme.SujiFontManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.noties.jlatexmath.JLatexMathAndroid

class SujiApplication : Application(), SingletonImageLoader.Factory {

    lateinit var repository: SujiRepository
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureSystemFollowingNightMode()
        // 1:1 v3.2.2：最早阶段注册全局未捕获异常诊断处理器，写入 crash.log / native-diag.log
        NativeDiagLogger.installUncaughtExceptionHandler(applicationContext)
        repository = SujiRepository(this)
        // 鸿蒙字体与 JLaTeXMath 引擎全在后台 IO 线程异步预热，主线程首帧严格零阻塞！
        SujiFontManager.prewarmAsync(this)
        appScope.launch {
            runCatching { JLatexMathAndroid.init(applicationContext) }
        }
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.22)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("coil3_image_cache"))
                    .maxSizeBytes(64L * 1024L * 1024L)
                    .build()
            }
            .crossfade(false) // 首帧直出配合 CoverMetaCache 锁高，彻底消灭瀑布流切回闪烁
            .build()
    }

    /**
     * 恢复系统级夜色跟随系统（覆盖旧版本曾按应用浅色纸张写入的 `MODE_NIGHT_NO`），
     * 确保 Android / 三星 One UI 自由小窗顶部系统标题栏严格跟随系统深浅色。
     */
    private fun ensureSystemFollowingNightMode() {
        if (FloatingBubbleStore.loadAppliedNightMode(this) == "system") return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val uiModeMgr = getSystemService(UI_MODE_SERVICE) as? UiModeManager
            runCatching { uiModeMgr?.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO) }
        } else {
            runCatching { AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) }
        }
        FloatingBubbleStore.saveAppliedNightMode(this, "system")
    }

    companion object {
        @Volatile
        lateinit var instance: SujiApplication
            private set
    }
}
