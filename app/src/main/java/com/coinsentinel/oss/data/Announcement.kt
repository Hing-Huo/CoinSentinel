package com.coinsentinel.oss.data

import org.json.JSONObject
import java.security.MessageDigest

/** 单条公告（纯文本，不解析 HTML、不解析链接）。 */
data class Announcement(
    val id: String,
    val title: String,
    val body: String,
    val severity: Severity,
    val publishedAt: Long,
    val expiresAt: Long,
    val updatedAt: Long
) {
    /** 公告级别；未知值一律回退 [INFO]。 */
    enum class Severity { INFO, WARNING, CRITICAL }
}

/**
 * 公告解析：纯 Kotlin/JVM + org.json，不依赖 Android，便于单测。
 *
 * 规则（见 docs/ANNOUNCEMENTS.md）：
 * - 最多 20 条，按 publishedAt 降序，同 id 去重（保留先出现的）；
 * - id 匹配 `[A-Za-z0-9_-]{1,64}`；title trim 后 1..120；body trim 后 1..2000（超长截断）；
 * - severity 未知回退 INFO；
 * - publishedAt > 0 且不超过 now + 5 分钟；expiresAt 为 0 或 > now；
 * - 非法/空数组/坏 JSON 一律返回空列表，不抛异常。
 */
object AnnouncementParser {
    const val MAX_COUNT = 20
    const val MAX_TITLE = 120
    const val MAX_BODY = 2000
    private const val FUTURE_SKEW_MS = 5 * 60 * 1000L
    private const val MAX_JSON_DEPTH = 16
    private val ID_RE = Regex("[A-Za-z0-9_-]{1,64}")
    // 控制字符、双向文字覆盖符、零宽空格等会伪造标签/隐藏内容；标题与正文先清洗再展示。
    private val UNSAFE_TEXT = Regex(
        "[\\u0000-\\u0009\\u000B-\\u001F\\u007F-\\u009F\\u061C\\u200B\\u200E\\u200F" +
            "\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]"
    )

    fun isValidId(id: String): Boolean = ID_RE.matches(id)

    fun parse(raw: String, now: Long = System.currentTimeMillis()): List<Announcement> {
        if (raw.isBlank() || hasExcessiveNesting(raw)) return emptyList()
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return emptyList()
        } catch (e: StackOverflowError) {
            // 预扫已挡住常规深层输入；这里再兜一层，坏中继绝不能把前台进程打崩。
            return emptyList()
        }
        // 服务端失败响应（ok:false）直接丢弃；缺少 ok 字段时按成功处理以兼容旧中继
        if (root.has("ok") && !root.optBoolean("ok", false)) return emptyList()
        val arr = root.optJSONArray("announcements") ?: return emptyList()

        val out = ArrayList<Announcement>()
        val ids = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val item = parseOne(obj, now) ?: continue
            if (ids.add(item.id)) out.add(item)
        }
        return out
            .sortedWith(compareByDescending<Announcement> { it.publishedAt }.thenBy { it.id })
            .take(MAX_COUNT)
    }

    private fun parseOne(obj: JSONObject, now: Long): Announcement? {
        val id = obj.opt("id") as? String ?: return null
        if (!isValidId(id)) return null

        val titleRaw = obj.opt("title") as? String ?: return null
        val title = cleanTitle(titleRaw)
        if (title.isEmpty() || title.length > MAX_TITLE) return null

        val bodyRaw = (obj.opt("body") as? String) ?: return null
        val bodyClean = cleanBody(bodyRaw)
        if (bodyClean.isEmpty()) return null
        // 服务端正文上限 4000，客户端只展示前 2000 字
        val body = if (bodyClean.length > MAX_BODY) bodyClean.substring(0, MAX_BODY) else bodyClean

        val severity = when ((obj.opt("severity") as? String)?.trim()?.lowercase()) {
            "warning" -> Announcement.Severity.WARNING
            "critical" -> Announcement.Severity.CRITICAL
            else -> Announcement.Severity.INFO
        }

        val publishedRaw = obj.opt("publishedAt") as? Number ?: return null
        val publishedAt = publishedRaw.toLong()
        if (publishedAt <= 0L) return null
        if (publishedAt > now + FUTURE_SKEW_MS) return null

        val expiresRaw = obj.opt("expiresAt")
        if (expiresRaw != null && expiresRaw !is Number) return null
        val expiresAt = (expiresRaw as? Number)?.toLong() ?: 0L
        if (expiresAt != 0L && expiresAt <= now) return null

        val updatedAt = (obj.opt("updatedAt") as? Number)?.toLong() ?: 0L
        return Announcement(id, title, body, severity, publishedAt, expiresAt, updatedAt)
    }

    private fun cleanTitle(raw: String): String = UNSAFE_TEXT.replace(
        raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' '),
        " "
    ).trim()

    private fun cleanBody(raw: String): String = UNSAFE_TEXT.replace(
        raw.replace("\r\n", "\n").replace('\r', '\n'),
        ""
    ).trim()

    /**
     * 迭代预扫 JSON 嵌套深度（忽略字符串里的括号和转义）。org.json 递归解析深层数组会
     * 抛 StackOverflowError（Error，不是 Exception），在 OkHttp 回调线程上会弄崩进程。
     */
    private fun hasExcessiveNesting(raw: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in raw) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> {
                        depth++
                        if (depth > MAX_JSON_DEPTH) return true
                    }
                    '}', ']' -> if (depth > 0) depth--
                }
            }
        }
        return false
    }
}

/** 已读记录最多保留 100 个 id */
const val MAX_SEEN_IDS = 100

/**
 * 已读键包含内容版本。公告支持同 id 更新（updatedAt/正文/级别可能变化），
 * 只记 id 会把“紧急更正”永远当已读。100 个版本键足以覆盖活跃公告。
 */
fun seenKey(a: Announcement): String {
    val material = listOf(
        a.id, a.title, a.body, a.severity.name,
        a.publishedAt.toString(), a.expiresAt.toString(), a.updatedAt.toString()
    ).joinToString("\u001f")
    val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
    val tag = buildString(32) {
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xff
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 15])
        }
    }
    return "v2-${a.id}-$tag"
}

/** 过滤出未读公告，保持原顺序 */
fun unread(list: List<Announcement>, seenIds: Set<String>): List<Announcement> =
    list.filter { it.id !in seenIds && seenKey(it) !in seenIds }

/**
 * 标记一批公告已读。
 *
 * 返回新的 [LinkedHashSet]，最新标记的排在末尾；超过 [limit] 时从头部淘汰最旧记录。
 * 已存在的 id 会被移到末尾，避免刚展示过的公告被优先淘汰。
 */
fun markSeen(seen: Set<String>, list: List<Announcement>, limit: Int = MAX_SEEN_IDS): Set<String> {
    val out = LinkedHashSet<String>(seen)
    for (a in list) {
        val key = seenKey(a)
        out.remove(key)
        out.add(key)
    }
    val it = out.iterator()
    while (out.size > limit && it.hasNext()) {
        it.next()
        it.remove()
    }
    return out
}

/** 已读键编码为按行分隔的字符串（键只含安全字符，不含换行） */
fun encodeSeen(seen: Set<String>): String = seen.joinToString("\n")

private val SEEN_KEY_RE = Regex("[A-Za-z0-9_:-]{1,128}")

/** 解码已读键：丢弃非法行与重复项，最多保留最近 [MAX_SEEN_IDS] 个 */
fun decodeSeen(raw: String?): LinkedHashSet<String> {
    val out = LinkedHashSet<String>()
    if (raw.isNullOrEmpty()) return out
    for (line in raw.split('\n')) {
        val id = line.trim()
        if (!SEEN_KEY_RE.matches(id)) continue
        out.remove(id)
        out.add(id)
    }
    val it = out.iterator()
    while (out.size > MAX_SEEN_IDS && it.hasNext()) {
        it.next()
        it.remove()
    }
    return out
}

/** 公告展示文案：纯文本拼接，不渲染 HTML。 */
object AnnouncementPolicy {
    const val MAX_SHOWN = 3
    const val MAX_MESSAGE_CHARS = 3000

    fun label(severity: Announcement.Severity): String = when (severity) {
        Announcement.Severity.CRITICAL -> "重要"
        Announcement.Severity.WARNING -> "提醒"
        Announcement.Severity.INFO -> "通知"
    }

    /** 实际弹窗内容与完整展示的公告子集；只有 included 里的公告才能标记已读。 */
    data class DialogRender(val message: String, val included: List<Announcement>)

    private fun block(a: Announcement): String =
        "【${label(a.severity)}】${a.title}\n${a.body}"

    /**
     * 合并多条未读公告：每条 `【重要/提醒/通知】标题\n正文`，之间空行；
     * 最多展示前 [maxShown] 条并注明剩余条数，总长度不超过 [maxChars]。
     */
    fun formatDialogMessage(
        list: List<Announcement>,
        maxShown: Int = MAX_SHOWN,
        maxChars: Int = MAX_MESSAGE_CHARS
    ): String = renderDialog(list, maxShown, maxChars).message

    /**
     * 逐条完整装入，放不下的公告留给下次；被截断/未展示的公告绝不能写入已读集合。
     * 默认上限下单条最长（120 标题 + 2000 正文）仍完整可读；只有调用方给极小上限时
     * 才退化为截断预览，此时 included 为空（持续未读，不会静默吞掉）。
     */
    fun renderDialog(
        list: List<Announcement>,
        maxShown: Int = MAX_SHOWN,
        maxChars: Int = MAX_MESSAGE_CHARS
    ): DialogRender {
        if (list.isEmpty() || maxChars <= 0) return DialogRender("", emptyList())
        val shown = list.take(maxShown.coerceAtLeast(0))
        if (shown.isEmpty()) return DialogRender("", emptyList())
        val included = ArrayList<Announcement>(shown.size)
        val sb = StringBuilder()
        for (a in shown) {
            val b = block(a)
            val sep = if (sb.isEmpty()) "" else "\n\n"
            val restAfter = list.size - (included.size + 1)
            val reserve = if (restAfter > 0) "\n\n还有 $restAfter 条公告未显示".length else 0
            if (sb.length + sep.length + b.length + reserve > maxChars) break
            sb.append(sep).append(b)
            included.add(a)
        }
        if (included.isNotEmpty()) {
            val rest = list.size - included.size
            if (rest > 0) sb.append("\n\n还有 ").append(rest).append(" 条公告未显示")
            return DialogRender(sb.toString(), included)
        }
        // 第一条都放不下：只给截断预览，included 为空 → 用户点“知道了”也不会错误标已读。
        val full = StringBuilder()
        for ((i, a) in shown.withIndex()) {
            if (i > 0) full.append("\n\n")
            full.append(block(a))
        }
        val rest = list.size - shown.size
        if (rest > 0) full.append("\n\n还有 ").append(rest).append(" 条公告未显示")
        val source = full.toString()
        val message = if (source.length <= maxChars) source
            else if (maxChars == 1) "…" else source.substring(0, maxChars - 1) + "…"
        return DialogRender(message, emptyList())
    }
}
