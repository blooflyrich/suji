package com.suji.notes

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

data class FloatingLocalNote(
  val id: String,
  val title: String,
  val preview: String,
  val category: String,
  val updatedAt: String,
  val kind: String,
  val fileName: String,
  val pinned: Boolean = false,
  val masked: Boolean = false,
)

data class FloatingLoadedNoteBody(
  val plainText: String,
  val hasEmbeddedMedia: Boolean,
  val mediaCount: Int,
  val resolvedTitle: String? = null,
  val preservedMediaTags: Map<String, String> = emptyMap(),
)

/**
 * 悬浮窗本地只读笔记读取助手：
 * - 优先通过 `SujiApplication.instance.repository` 权威读盘与列举；
 * - 未初始化或未命中时无缝回退读取本地 `metadata.json` 与 `notes/` 文件（兼容 `${id}.md` 与跨平台分隔符）。
 */
object FloatingLocalNoteReader {
  private val IMG_TAG_RE = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
  private val AUDIO_TAG_RE = Regex("""<audio\b[^>]*>[\s\S]*?</audio>|<audio\b[^>]*>""", RegexOption.IGNORE_CASE)
  private val MD_IMG_RE = Regex("""!\[[^\]]*\]\([^)]+\)""")
  private val BR_TAG_RE = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
  private val BLOCK_END_TAG_RE = Regex("""</(div|p|li|h[1-6]|blockquote)>""", RegexOption.IGNORE_CASE)
  private val ANY_HTML_TAG_RE = Regex("""<[^>]+>""")
  private val MULTI_NEWLINE_RE = Regex("""\n{3,}""")

  private fun dataDir(context: Context): File {
    val path = context.applicationContext.applicationInfo?.dataDir
    if (!path.isNullOrBlank()) {
      val f = File(path)
      if (f.exists()) return f
    }
    return context.applicationContext.filesDir
  }

  private fun stripBom(raw: String): String =
    if (raw.startsWith("\uFEFF")) raw.substring(1) else raw

  private fun normalizeRelativePath(raw: String): String =
    raw.trim()
      .replace('/', File.separatorChar)
      .replace('\\', File.separatorChar)
      .trim(File.separatorChar)

  fun listNotes(context: Context): List<FloatingLocalNote> {
    val repoNotes = runCatching {
      runBlocking { SujiApplication.instance.repository.listNotes().getOrNull() }
    }.getOrNull()
    if (repoNotes != null) {
      return repoNotes
        .asSequence()
        .filter { it.privacy != "vault" }
        .distinctBy { it.id }
        .map { meta ->
          val masked = meta.privacy == "masked"
          FloatingLocalNote(
            id = meta.id,
            title = meta.title,
            preview = if (masked) "私密内容已隐藏" else meta.preview,
            category = meta.category,
            updatedAt = meta.updatedAt,
            kind = meta.kind.ifBlank { "markdown" },
            fileName = meta.fileName,
            pinned = meta.pinned,
            masked = masked,
          )
        }
        .sortedWith(compareByDescending<FloatingLocalNote> { it.pinned }.thenByDescending { it.updatedAt })
        .toList()
    }
    return listNotesFromDisk(context)
  }

  private fun listNotesFromDisk(context: Context): List<FloatingLocalNote> {
    return try {
      val metaFile = File(dataDir(context), "metadata.json")
      if (!metaFile.exists()) return emptyList()
      val raw = stripBom(metaFile.readText(Charsets.UTF_8))
      val root = JSONObject(raw)
      val arr = root.optJSONArray("notes") ?: return emptyList()
      val seen = HashSet<String>()
      val out = ArrayList<FloatingLocalNote>(arr.length())
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val deletedAt = obj.optString("deletedAt", "")
        if (deletedAt.isNotBlank() && deletedAt != "null") continue
        // 悬浮窗内笔记列表严禁暴露暗匣笔记，防窥遮罩笔记隐藏正文摘要
        val privacy = obj.optString("privacy", "").trim()
        if (privacy == "vault") continue
        val id = obj.optString("id", "").trim()
        if (id.isEmpty() || !seen.add(id)) continue
        out.add(
          FloatingLocalNote(
            id = id,
            title = obj.optString("title", ""),
            preview = if (privacy == "masked") "私密内容已隐藏" else obj.optString("preview", ""),
            category = obj.optString("category", ""),
            updatedAt = obj.optString("updatedAt", ""),
            kind = obj.optString("kind", "markdown").ifBlank { "markdown" },
            fileName = obj.optString("fileName", ""),
            pinned = obj.optBoolean("pinned", false),
            masked = privacy == "masked",
          )
        )
      }
      out.sortWith(compareByDescending<FloatingLocalNote> { it.pinned }.thenByDescending { it.updatedAt })
      out
    } catch (_: Throwable) {
      emptyList()
    }
  }

  internal fun findNoteFile(notesRoot: File, note: FloatingLocalNote): File? {
    val normCategory = normalizeRelativePath(note.category)
    val normFileName = normalizeRelativePath(note.fileName)
    val catDir = if (normCategory.isNotEmpty()) File(notesRoot, normCategory) else null

    if (normFileName.isNotEmpty()) {
      if (catDir != null) {
        val inCat = File(catDir, normFileName)
        if (inCat.isFile) return inCat
      }
      val direct = File(notesRoot, normFileName)
      if (direct.isFile) return direct
    }

    val cleanId = note.id.trim()
    if (cleanId.isNotEmpty()) {
      val exactName = "$cleanId.md"
      if (catDir != null) {
        val idInCat = File(catDir, exactName)
        if (idInCat.isFile) return idInCat
      }
      val idAtRoot = File(notesRoot, exactName)
      if (idAtRoot.isFile) return idAtRoot

      val prefix = "${cleanId}_"
      fun scan(dir: File): File? {
        val children = dir.listFiles() ?: return null
        for (child in children) {
          if (child.isDirectory) {
            scan(child)?.let { return it }
          } else if (child.name == exactName || (child.name.startsWith(prefix) && child.name.endsWith(".md"))) {
            return child
          }
        }
        return null
      }
      return scan(notesRoot)
    }
    return null
  }

  internal fun parseRawNoteBody(
    rawInput: String,
    kind: String,
    resolvedTitle: String? = null,
  ): FloatingLoadedNoteBody {
    val raw = stripBom(rawInput)
    val mediaCount = IMG_TAG_RE.findAll(raw).count() +
      AUDIO_TAG_RE.findAll(raw).count() +
      MD_IMG_RE.findAll(raw).count()
    val hasMedia = mediaCount > 0

    if (kind != "plain") {
      return FloatingLoadedNoteBody(
        plainText = raw.trim(),
        hasEmbeddedMedia = hasMedia,
        mediaCount = mediaCount,
        resolvedTitle = resolvedTitle,
        preservedMediaTags = emptyMap(),
      )
    }

    val preserved = LinkedHashMap<String, String>()
    var imgIndex = 0
    var audioIndex = 0
    val withImgPlaceholders = IMG_TAG_RE.replace(raw) { match ->
      val key = "【图片${++imgIndex}】"
      preserved[key] = match.value
      "\n$key\n"
    }
    val withMediaPlaceholders = AUDIO_TAG_RE.replace(withImgPlaceholders) { match ->
      val key = "【录音${++audioIndex}】"
      preserved[key] = match.value
      "\n$key\n"
    }

    val plain = withMediaPlaceholders
      .replace(BR_TAG_RE, "\n")
      .replace(BLOCK_END_TAG_RE, "\n")
      .replace(ANY_HTML_TAG_RE, "")
      .replace("&nbsp;", " ")
      .replace("&amp;", "&")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace(MULTI_NEWLINE_RE, "\n\n")
      .trim()
    return FloatingLoadedNoteBody(
      plainText = plain,
      hasEmbeddedMedia = hasMedia,
      mediaCount = mediaCount,
      resolvedTitle = resolvedTitle,
      preservedMediaTags = preserved,
    )
  }

  fun readNoteBody(
    context: Context,
    note: FloatingLocalNote,
    preferRepository: Boolean = true,
  ): FloatingLoadedNoteBody {
    if (preferRepository) {
      val authNote = runCatching {
        runBlocking { SujiApplication.instance.repository.getNote(note.id).getOrNull() }
      }.getOrNull()
      if (authNote != null) {
        return parseRawNoteBody(
          rawInput = authNote.content,
          kind = authNote.kind.ifBlank { note.kind },
          resolvedTitle = authNote.title,
        )
      }
    }
    return try {
      val notesRoot = File(dataDir(context), "notes")
      val file = findNoteFile(notesRoot, note) ?: return FloatingLoadedNoteBody("", false, 0)
      parseRawNoteBody(file.readText(Charsets.UTF_8), note.kind)
    } catch (_: Throwable) {
      FloatingLoadedNoteBody("", false, 0)
    }
  }
}
