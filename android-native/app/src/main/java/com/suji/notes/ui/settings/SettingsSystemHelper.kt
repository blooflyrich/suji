package com.suji.notes.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.suji.notes.core.SujiRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

data class UnusedImageCleanResult(
    val scannedNotes: Int,
    val removedCount: Int,
    val removedOrphanDirs: Int = 0
)

sealed interface UpdateCheckResult {
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult
    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseNotes: String,
        val releaseUrl: String,
        val apkDownloadUrl: String?
    ) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * 设置页与关于页共用的 Android 系统能力、文件 IO 与 GitHub 应用内更新检测工具层。
 */
object SettingsSystemHelper {
    const val GITHUB_REPO = "blooflyrich/suji"
    const val GITHUB_RELEASES_API = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    const val GITHUB_REPO_URL = "https://github.com/$GITHUB_REPO"
    const val GITHUB_RELEASES_URL = "$GITHUB_REPO_URL/releases"
    const val GITHUB_ISSUES_URL = "$GITHUB_REPO_URL/issues"
    const val GITHUB_LICENSE_URL = "$GITHUB_REPO_URL/blob/main/LICENSE"
    const val UPSTREAM_REPO_URL = "https://github.com/Achilng/floral-notepaper"
    const val QQ_COMMUNITY_GROUP_ID = "1093040272"

    private const val MAX_BG_IMAGE_BYTES = 20L * 1024L * 1024L
    private val looseJson = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            } else {
                true
            }
        }.getOrDefault(false)
    }

    fun openBatteryOptimizationSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val opened = runCatching {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                Toast.makeText(
                    context,
                    "找到「素记」并设为「不限制 / 不优化」即可稳固悬浮球与快捷截屏",
                    Toast.LENGTH_LONG
                ).show()
                true
            }.getOrDefault(false)
            if (opened) return
        }
        runCatching {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }

    fun openOverlayPermissionSettings(context: Context) {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }

    fun openExternalUrl(context: Context, url: String, onError: (String) -> Unit) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            onError("无法打开链接：${it.message ?: url}")
        }
    }

    suspend fun copyBackgroundImageFromUri(
        context: Context,
        dataDirPath: String,
        oldBgPath: String,
        uri: Uri
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val displayName = queryUriDisplayName(context, uri)
            val mime = context.contentResolver.getType(uri).orEmpty().lowercase(Locale.US)
            val extFromName = displayName.substringAfterLast('.', "").lowercase(Locale.US)
                .takeIf { it in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp") }
            val ext = extFromName ?: when {
                mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                mime.contains("webp") -> "webp"
                mime.contains("gif") -> "gif"
                mime.contains("bmp") -> "bmp"
                else -> "png"
            }

            val dir = File(dataDirPath, "backgrounds").apply { mkdirs() }
            if (oldBgPath.isNotBlank()) {
                runCatching {
                    val oldFile = File(oldBgPath).canonicalFile
                    if (oldFile.path.startsWith(dir.canonicalPath) && oldFile.isFile) {
                        oldFile.delete()
                    }
                }
            }

            val dest = File(dir, "bg-${UUID.randomUUID()}.$ext")
            var written = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        written += n
                        if (written > MAX_BG_IMAGE_BYTES) {
                            dest.delete()
                            error("背景图片过大（上限 20 MB）")
                        }
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            } ?: error("无法读取所选背景图片")
            if (written <= 0L) {
                dest.delete()
                error("背景图片内容为空")
            }
            dest.absolutePath to displayName.ifBlank { dest.name }
        }
    }

    private fun queryUriDisplayName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx).orEmpty() else ""
            }.orEmpty()
        }.getOrDefault("")
    }

    fun shareBackupZipFile(context: Context, filePath: String): Result<Unit> = runCatching {
        val file = File(filePath)
        require(file.exists() && file.length() > 0L) { "备份文件不存在" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "保存或分享素记全量备份").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    suspend fun cleanAllNotesUnusedImages(repo: SujiRepository): Result<UnusedImageCleanResult> =
        repo.cleanAllUnusedImages().map { res ->
            UnusedImageCleanResult(
                scannedNotes = res.scannedNotes,
                removedCount = res.removedCount,
                removedOrphanDirs = res.removedOrphanDirs
            )
        }

    fun formatByteSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return if (mb < 1024.0) String.format(Locale.US, "%.2f MB", mb)
        else String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    suspend fun checkLatestRelease(currentVersion: String): UpdateCheckResult = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(GITHUB_RELEASES_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 9_000
                readTimeout = 9_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Suji-Android/$currentVersion")
            }
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                return@withContext UpdateCheckResult.Error("GitHub API 频率受限，请稍后重试")
            }
            if (code !in 200..299) {
                return@withContext UpdateCheckResult.Error("检查更新失败（HTTP $code）")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parseReleaseJson(body, currentVersion)
        } catch (err: Throwable) {
            UpdateCheckResult.Error("网络请求失败：${err.message ?: "请检查网络连接"}")
        } finally {
            conn?.disconnect()
        }
    }

    fun parseReleaseJson(rawJson: String, currentVersion: String): UpdateCheckResult {
        return runCatching {
            val root = looseJson.parseToJsonElement(rawJson).jsonObject
            val tag = root["tag_name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (tag.isBlank()) {
                return UpdateCheckResult.Error("未解析到发布版本号")
            }
            val htmlUrl = root["html_url"]?.jsonPrimitive?.content?.trim()
                ?.takeIf { it.startsWith("https://") } ?: GITHUB_RELEASES_URL
            val notes = root["body"]?.jsonPrimitive?.content?.trim().orEmpty()
            val assets = root["assets"]?.jsonArray.orEmpty()
            val apkUrl = assets.asSequence()
                .mapNotNull { runCatching { it.jsonObject }.getOrNull() }
                .firstOrNull { obj ->
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty().lowercase(Locale.US)
                    name.endsWith(".apk")
                }
                ?.get("browser_download_url")?.jsonPrimitive?.content
                ?.takeIf { it.startsWith("https://") }

            val cleanCurrent = currentVersion.trim().removePrefix("v").removePrefix("V")
            val cleanLatest = tag.removePrefix("v").removePrefix("V")
            if (compareSemVer(cleanCurrent, cleanLatest) < 0) {
                UpdateCheckResult.UpdateAvailable(
                    currentVersion = cleanCurrent,
                    latestVersion = cleanLatest,
                    releaseNotes = notes,
                    releaseUrl = htmlUrl,
                    apkDownloadUrl = apkUrl
                )
            } else {
                UpdateCheckResult.UpToDate(currentVersion = cleanCurrent, latestVersion = cleanLatest)
            }
        }.getOrElse {
            UpdateCheckResult.Error("解析版本信息失败：${it.message ?: "格式异常"}")
        }
    }

    /** 比较两个语义化版本号：返回负数表示 current < latest，0 表示相等，正数表示 current > latest。 */
    fun compareSemVer(current: String, latest: String): Int {
        fun splitParts(raw: String): Pair<List<Int>, String> {
            val cleaned = raw.trim().removePrefix("v").removePrefix("V")
            val core = cleaned.substringBefore('-').substringBefore('+')
            val pre = cleaned.substringAfter('-', "").substringBefore('+')
            val nums = core.split('.').map { it.toIntOrNull() ?: 0 }
            return nums to pre
        }
        val (aNums, aPre) = splitParts(current)
        val (bNums, bPre) = splitParts(latest)
        val maxLen = maxOf(aNums.size, bNums.size, 3)
        for (i in 0 until maxLen) {
            val av = aNums.getOrElse(i) { 0 }
            val bv = bNums.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        if (aPre.isEmpty() && bPre.isNotEmpty()) return 1
        if (aPre.isNotEmpty() && bPre.isEmpty()) return -1
        return aPre.compareTo(bPre, ignoreCase = true)
    }
}
