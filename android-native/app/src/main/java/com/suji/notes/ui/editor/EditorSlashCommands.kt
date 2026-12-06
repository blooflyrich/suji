package com.suji.notes.ui.editor

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.ui.design.SujiGlassSurface
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import dev.chrisbanes.haze.HazeState
import org.json.JSONObject

@Immutable
data class SlashTrigger(
    val start: Int,
    val end: Int,
    val query: String
)

enum class SlashCommandScope(val key: String) {
    MARKDOWN("markdown"),
    PLAIN("plain")
}

@Immutable
data class SlashCommandItem(
    val id: String,
    val icon: String,
    val label: String,
    val hint: String,
    val keywords: String
)

@Immutable
data class SlashUsageEntry(
    val count: Int,
    val lastUsedAt: Long
)

/**
 * 1:1 复刻 `src/features/editor/slashCommands.ts`：
 * 行首或空白后输入 `/` 触发快捷插入，自动排除 URL (`https://`)、日期 (`2026/12/04`)、相对路径 (`images/...`)，
 * 并按「个人使用频次降序 → 最近使用时间降序 → 默认顺序」动态置顶常用命令。
 */
object SlashCommandEngine {

    private val QUERY_RE = Regex("""^[\w\u4e00-\u9fa5-]{0,20}$""")

    val MARKDOWN_COMMANDS: List<SlashCommandItem> = listOf(
        SlashCommandItem("image", "图", "插入图片", "从本地相册选择图片", "image img pic photo 图 图片 相册"),
        SlashCommandItem("pasteImage", "贴", "粘贴剪贴板图片", "直接粘贴刚复制的截图", "paste clipboard screenshot 粘贴 截图 剪贴板"),
        SlashCommandItem("audio", "录", "插入语音录音", "现场录制语音并插入正文", "audio voice mic record 录音 语音 麦克风"),
        SlashCommandItem("todo", "☑", "待办清单", "- [ ] 可勾选任务项", "todo task check 待办 清单 任务"),
        SlashCommandItem("tip", "💡", "提示块 (TIP)", "柔和竹青提示卡片", "tip callout alert note 提示 卡片 备注"),
        SlashCommandItem("warning", "⚠", "注意块 (WARNING)", "醒目警示说明卡片", "warning warn caution 注意 警告 提醒"),
        SlashCommandItem("table", "表", "Markdown 表格", "插入 2×2 标准表格模板", "table grid 表格"),
        SlashCommandItem("code", "<>", "代码块", "插入围栏代码区块", "code fence snippet 代码"),
        SlashCommandItem("math", "∫", "块级公式", "插入 LaTeX 数学公式块", "math latex formula 公式 数学"),
        SlashCommandItem("hr", "—", "分割线", "插入柔和宣纸分隔横线", "hr divider line 分割线 横线")
    )

    val PLAIN_COMMANDS: List<SlashCommandItem> = listOf(
        SlashCommandItem("image", "图", "插入图片", "从本地相册选择图片", "image img pic photo 图 图片 相册"),
        SlashCommandItem("pasteImage", "贴", "粘贴剪贴板图片", "直接粘贴刚复制的截图", "paste clipboard screenshot 粘贴 截图 剪贴板"),
        SlashCommandItem("audio", "录", "插入语音录音", "现场录制语音并插入正文", "audio voice mic record 录音 语音 麦克风"),
        SlashCommandItem("h2", "H", "小节标题", "将本段切换为标题", "heading title h2 标题"),
        SlashCommandItem("quote", "❝", "引用块", "插入竹青竖线引用", "quote blockquote 引用"),
        SlashCommandItem("ul", "•", "项目符号列表", "插入无序要点列表", "list bullet ul 列表 要点"),
        SlashCommandItem("ol", "1.", "有序编号列表", "插入数字编号列表", "list ordered ol 编号 有序"),
        SlashCommandItem("link", "链", "插入超链接", "插入可点击网页链接", "link url href 链接 网址"),
        SlashCommandItem("hr", "—", "分割线", "插入水平分隔线", "hr divider line 分割线 横线")
    )

    fun detectTrigger(text: String, caret: Int): SlashTrigger? {
        if (caret <= 0 || caret > text.length) return null
        val searchStart = (caret - 22).coerceAtLeast(0)
        var slashPos = -1
        for (i in caret - 1 downTo searchStart) {
            val ch = text[i]
            if (ch == '/') {
                slashPos = i
                break
            }
            if (ch.isWhitespace()) return null
        }
        if (slashPos < 0) return null
        if (slashPos > 0 && !text[slashPos - 1].isWhitespace()) return null
        val query = text.substring(slashPos + 1, caret)
        if (!QUERY_RE.matches(query)) return null
        return SlashTrigger(start = slashPos, end = caret, query = query)
    }

    fun applyUsage(
        prev: Map<String, SlashUsageEntry>,
        id: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Map<String, SlashUsageEntry> {
        val next = LinkedHashMap(prev)
        val existing = prev[id]
        next[id] = SlashUsageEntry(count = (existing?.count ?: 0) + 1, lastUsedAt = nowMillis)
        return next
    }

    fun sortByUsage(
        commands: List<SlashCommandItem>,
        usage: Map<String, SlashUsageEntry>
    ): List<SlashCommandItem> {
        if (usage.isEmpty()) return commands
        return commands.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<SlashCommandItem>> { usage[it.value.id]?.count ?: 0 }
                    .thenByDescending { usage[it.value.id]?.lastUsedAt ?: 0L }
                    .thenBy { it.index }
            )
            .map { it.value }
    }

    fun filterCommands(
        scope: SlashCommandScope,
        query: String,
        usage: Map<String, SlashUsageEntry> = emptyMap()
    ): List<SlashCommandItem> {
        val base = if (scope == SlashCommandScope.MARKDOWN) MARKDOWN_COMMANDS else PLAIN_COMMANDS
        val q = query.trim().lowercase()
        val matched = if (q.isEmpty()) {
            base
        } else {
            base.filter { item ->
                item.label.lowercase().contains(q) ||
                    item.hint.lowercase().contains(q) ||
                    item.keywords.lowercase().contains(q) ||
                    item.id.lowercase().contains(q)
            }
        }
        return sortByUsage(matched, usage)
    }
}

object SlashUsageStore {
    private const val PREFS_NAME = "suji_slash_usage_v1"

    fun load(context: Context, scope: SlashCommandScope): Map<String, SlashUsageEntry> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(scope.key, null)
            .orEmpty()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, SlashUsageEntry>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val item = obj.optJSONObject(id) ?: continue
                val count = item.optInt("count", 0)
                if (count > 0) {
                    map[id] = SlashUsageEntry(count = count, lastUsedAt = item.optLong("lastUsedAt", 0L))
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    fun record(
        context: Context,
        scope: SlashCommandScope,
        id: String,
        prev: Map<String, SlashUsageEntry>
    ): Map<String, SlashUsageEntry> {
        val next = SlashCommandEngine.applyUsage(prev, id)
        val root = JSONObject()
        next.forEach { (k, v) ->
            root.put(k, JSONObject().put("count", v.count).put("lastUsedAt", v.lastUsedAt))
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(scope.key, root.toString())
            .apply()
        return next
    }
}

/**
 * `/` 斜杠快捷插入液态玻璃浮窗（纯净雾面玻璃 `enablePrism = false`，高频项自动展示「常用」微标）。
 */
@Composable
fun SlashCommandPopup(
    items: List<SlashCommandItem>,
    usage: Map<String, SlashUsageEntry>,
    dockHaze: HazeState,
    onSelect: (SlashCommandItem) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val colors = LocalSujiColors.current

    SujiGlassSurface(
        hazeState = dockHaze,
        shape = RoundedCornerShape(18.dp),
        enablePrism = false,
        elevation = 10.dp,
        modifier = modifier.widthIn(min = 236.dp, max = 272.dp)
    ) {
        Column(modifier = Modifier.padding(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val fontFamily = LocalSujiFontFamily.current
                Text(
                    text = "快捷插入",
                    style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 11.sp, colors.inkGhost),
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = "收起",
                    style = sujiTightTextStyle(fontFamily, 10.sp, 11.sp, colors.inkFaint),
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 224.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items.forEachIndexed { idx, item ->
                    val isFrequent = (usage[item.id]?.count ?: 0) > 0 && idx < 2
                    SlashCommandRow(item = item, isFrequent = isFrequent, onClick = { onSelect(item) })
                }
            }
        }
    }
}

@Composable
private fun SlashCommandRow(
    item: SlashCommandItem,
    isFrequent: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalSujiColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.paperWarm)
                .border(0.6.dp, colors.paperDeep.copy(alpha = 0.55f), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = item.icon,
                style = sujiTightTextStyle(FontFamily.Monospace, 11.5.sp, 12.sp, colors.accent),
                maxLines = 1,
                softWrap = false
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = item.label,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isFrequent) {
                    SujiPill(text = "常用", height = 17.dp, tinted = true)
                }
            }
            Text(
                text = item.hint,
                fontSize = 10.sp,
                color = colors.inkGhost,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
