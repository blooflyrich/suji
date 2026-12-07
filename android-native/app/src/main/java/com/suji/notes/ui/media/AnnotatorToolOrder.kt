package com.suji.notes.ui.media

import android.content.Context

/**
 * 图片标注工具使用频次持久化与排序助手：
 * - `AnnotatorTool.SELECT` 永远固定第一位且不计使用次数；
 * - 其余 8 个绘制工具按使用次数降序排列，同频次严格保留 `AnnotatorTool.entries` 默认顺序。
 */
internal object AnnotatorToolOrder {
    const val PREFS_NAME = "suji_annotator_prefs"
    const val KEY_PREFIX = "tool_usage_"

    val DEFAULT_ORDER: List<AnnotatorTool> = AnnotatorTool.entries

    fun storageKey(tool: AnnotatorTool): String = "$KEY_PREFIX${tool.name.lowercase()}"

    fun orderedTools(usage: Map<AnnotatorTool, Int>): List<AnnotatorTool> {
        val drawingTools = DEFAULT_ORDER
            .filter { it.isDrawingTool }
            .sortedWith(
                compareByDescending<AnnotatorTool> { (usage[it] ?: 0).coerceAtLeast(0) }
                    .thenBy { it.ordinal }
            )
        return buildList(DEFAULT_ORDER.size) {
            add(AnnotatorTool.SELECT)
            addAll(drawingTools)
        }
    }

    fun incrementUsage(usage: Map<AnnotatorTool, Int>, tool: AnnotatorTool): Map<AnnotatorTool, Int> {
        if (!tool.isDrawingTool) return usage
        val prev = (usage[tool] ?: 0).coerceAtLeast(0)
        val next = if (prev == Int.MAX_VALUE) Int.MAX_VALUE else prev + 1
        return usage + (tool to next)
    }

    fun parseRawCounts(raw: Map<String, *>): Map<AnnotatorTool, Int> {
        val clean = LinkedHashMap<AnnotatorTool, Int>()
        for (tool in DEFAULT_ORDER) {
            if (!tool.isDrawingTool) continue
            val value = (raw[storageKey(tool)] as? Number)?.toInt() ?: continue
            if (value > 0) {
                clean[tool] = value
            }
        }
        return clean
    }

    fun loadFromPrefs(context: Context): Map<AnnotatorTool, Int> =
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            parseRawCounts(prefs.all)
        }.getOrDefault(emptyMap())

    fun saveToolCount(context: Context, tool: AnnotatorTool, count: Int) {
        if (!tool.isDrawingTool || count <= 0) return
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(storageKey(tool), count)
                .apply()
        }
    }
}
