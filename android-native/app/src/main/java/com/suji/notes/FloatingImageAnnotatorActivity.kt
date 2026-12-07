package com.suji.notes

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.suji.notes.core.ProvideSujiLocale
import com.suji.notes.ui.media.StandaloneImageAnnotatorStudio
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.SujiTheme
import com.suji.notes.ui.theme.migrateLegacyAppearance
import java.io.File
import java.lang.ref.WeakReference

/**
 * 悬浮球截图/图片编辑专用独立宿主 Activity（独立 taskAffinity、不进最近任务、不拉起主界面）：
 * 直接复用与笔记详情页 100% 一致的 Compose 暗室标注工作台（`StandaloneImageAnnotatorStudio`），
 * 彻底统一悬浮球截图编辑与笔记图片标注两套系统，并支持原图备份跟随与原地恢复原图。
 */
class FloatingImageAnnotatorActivity : AppCompatActivity() {

    private var deliveredResult = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        activeInstance = WeakReference(this)

        window.decorView.setBackgroundColor(Color.parseColor("#0E100F"))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val imageIndex = intent?.getIntExtra(EXTRA_IMAGE_INDEX, -1) ?: -1
        val imagePath = intent?.getStringExtra(EXTRA_IMAGE_PATH).orEmpty()
        val originalPath = intent?.getStringExtra(EXTRA_ORIGINAL_PATH)?.takeIf { it.isNotBlank() }
        val sourceFile = File(imagePath)
        if (imageIndex < 0 || imagePath.isBlank() || !sourceFile.isFile) {
            deliverCancelAndFinish()
            return
        }

        val repo = SujiApplication.instance.repository
        val localeTag = repo.getLocale()
        val themeMode = repo.getThemeMode()
        val migrated = migrateLegacyAppearance(
            paperThemeId = repo.getPaperThemeId(),
            themeMode = themeMode,
            accentMode = repo.getAccentMode(),
            monetTintPaper = repo.getMonetTintPaper(),
            systemDark = false
        )
        val monetSeedHex = repo.getManualMonetSeedHex() ?: repo.getCachedWallpaperSeedHex() ?: MonetEngine.DEFAULT_SEED_HEX
        val paperTexture = repo.getPaperTexture()
        val liquidGlass = repo.getLiquidGlassCards()
        val fontChoice = repo.getFontChoice()
        val originalFile = originalPath?.let(::File)?.takeIf { it.isFile && it.absolutePath != sourceFile.absolutePath }

        setContent {
            ProvideSujiLocale(localeTag = localeTag) {
                SujiTheme(
                    paperThemeId = migrated.paperThemeId,
                    themeMode = themeMode,
                    monetSeedHex = monetSeedHex,
                    paperTexture = paperTexture,
                    liquidGlass = liquidGlass,
                    fontChoice = fontChoice,
                    accentMode = migrated.accentMode,
                    monetTintPaper = migrated.monetTintPaper
                ) {
                    StandaloneImageAnnotatorStudio(
                        sourceFile = sourceFile,
                        originalFile = originalFile,
                        outputDir = cacheDir,
                        onSavedFile = { savedPath, origPath ->
                            if (!deliveredResult) {
                                deliveredResult = true
                                FloatingBubbleService.onImageAnnotated(imageIndex, savedPath, origPath)
                            }
                        },
                        onDismiss = {
                            if (deliveredResult) {
                                finishNoAnim()
                            } else {
                                deliverCancelAndFinish()
                            }
                        },
                        onToast = { msg ->
                            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        if (!deliveredResult && isFinishing) {
            deliveredResult = true
            FloatingBubbleService.onImageAnnotateCancelled()
        }
        super.onDestroy()
    }

    private fun deliverCancelAndFinish() {
        if (!deliveredResult) {
            deliveredResult = true
            FloatingBubbleService.onImageAnnotateCancelled()
        }
        finishNoAnim()
    }

    private fun finishNoAnim() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_IMAGE_INDEX = "image_index"
        private const val EXTRA_IMAGE_PATH = "image_path"
        private const val EXTRA_ORIGINAL_PATH = "original_path"

        @Volatile
        private var activeInstance: WeakReference<FloatingImageAnnotatorActivity>? = null

        fun launch(context: Context, imageIndex: Int, imagePath: String, originalPath: String?) {
            val intent = Intent(context, FloatingImageAnnotatorActivity::class.java).apply {
                putExtra(EXTRA_IMAGE_INDEX, imageIndex)
                putExtra(EXTRA_IMAGE_PATH, imagePath)
                if (!originalPath.isNullOrBlank()) {
                    putExtra(EXTRA_ORIGINAL_PATH, originalPath)
                }
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            context.startActivity(intent)
        }

        fun finishIfActive() {
            val act = activeInstance?.get() ?: return
            act.runOnUiThread {
                act.deliveredResult = true
                act.finishNoAnim()
            }
        }
    }
}
