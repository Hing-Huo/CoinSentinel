package com.coinsentinel.oss.ui

/**
 * 模型测试的测试数据解析（纯函数，可单测）。
 *
 * 支持三种格式，按内容自动识别，不依赖扩展名：
 *  1. JSONL：每行 `{"title":"..","summary":"..","label":"high"}`（与盲测集 `blind.jsonl` 同构）；
 *  2. CSV：列序 `title,summary,label`，首行可为表头；支持双引号包裹的逗号与转义 `""`；
 *  3. 纯文本：每行一条，整行当作标题。
 *
 * 为什么要在客户端解析而不是把文件整个传服务器：
 *  - 手机端只需要发结构化 JSON，服务端不必实现多格式解析与编码探测；
 *  - 解析失败时能立刻告诉用户「第几行不对」，而不是等服务端返回 400。
 *
 * 上限 [MAX_ROWS] 与服务端 `MAX_BATCH` 对齐；超出部分截断并显式告知，不静默丢数据。
 */
object LabFileParser {

    const val MAX_ROWS = 200

    data class Row(val title: String, val summary: String, val label: String?)

    /**
     * @param rows 解析出的条目（最多 [MAX_ROWS]）
     * @param skipped 非空但无法解析的行数
     * @param truncated 是否因超过上限被截断
     * @param format 识别到的格式：`jsonl` / `csv` / `text` / `empty`
     */
    data class Parsed(
        val rows: List<Row>,
        val skipped: Int,
        val truncated: Boolean,
        val format: String
    )

    fun parse(text: String, fileName: String = ""): Parsed {
        val clean = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val lines = clean.split('\n').map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return Parsed(emptyList(), 0, false, "empty")

        val format = when {
            lines.first().trimStart().startsWith("{") -> "jsonl"
            fileName.lowercase().endsWith(".csv") || looksLikeCsv(lines.first()) -> "csv"
            else -> "text"
        }
        val rows = when (format) {
            "jsonl" -> parseJsonl(lines)
            "csv" -> parseCsv(lines)
            else -> lines.map { Row(it.trim(), "", null) }.filter { it.title.isNotEmpty() }
        }
        val truncated = rows.size > MAX_ROWS
        return Parsed(
            rows = if (truncated) rows.take(MAX_ROWS) else rows,
            skipped = if (format == "jsonl") lines.size - rows.size else 0,
            truncated = truncated,
            format = format
        )
    }

    private fun looksLikeCsv(line: String): Boolean {
        if (!line.contains(',')) return false
        val head = line.split(',').take(3).map { it.trim().lowercase() }
        return head.any { it == "title" || it == "标题" }
    }

    private fun parseJsonl(lines: List<String>): List<Row> = lines.mapNotNull { line ->
        val o = try {
            org.json.JSONObject(line)
        } catch (e: Exception) {
            return@mapNotNull null
        }
        val title = o.optString("title").trim()
        val summary = o.optString("summary").trim()
        if (title.isEmpty() && summary.isEmpty()) return@mapNotNull null
        val label = normLabel(
            o.optString("label").ifBlank { o.optString("importance_label") }
        )
        Row(title, summary, label)
    }

    private fun parseCsv(lines: List<String>): List<Row> {
        val head = splitCsv(lines.first()).map { it.trim().lowercase() }
        val hasHeader = head.any { it == "title" || it == "标题" }
        val idxTitle = head.indexOfFirst { it == "title" || it == "标题" }.let { if (it < 0) 0 else it }
        val idxSummary = head.indexOfFirst { it == "summary" || it == "摘要" }
        val idxLabel = head.indexOfFirst { it == "label" || it == "importance" || it == "标注" }

        return lines.drop(if (hasHeader) 1 else 0).mapNotNull { line ->
            val cells = splitCsv(line)
            val title = cells.getOrNull(idxTitle)?.trim().orEmpty()
            val summary = if (idxSummary >= 0) cells.getOrNull(idxSummary)?.trim().orEmpty() else ""
            if (title.isEmpty() && summary.isEmpty()) return@mapNotNull null
            val label = if (idxLabel >= 0) normLabel(cells.getOrNull(idxLabel)) else null
            Row(title, summary, label)
        }
    }

    /** CSV 单行切分：支持 `"a,b"` 与 `""` 转义 */
    internal fun splitCsv(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inQuote = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQuote && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuote = !inQuote
                    }
                }
                c == ',' && !inQuote -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    /** 标注归一：英文/中文/大小写混写都收；无法识别返回 null（表示「未标注」，不猜） */
    internal fun normLabel(v: String?): String? = when (v?.trim()?.lowercase()) {
        "low", "低", "l" -> "low"
        "medium", "mid", "中", "m" -> "medium"
        "high", "高", "h" -> "high"
        else -> null
    }
}
