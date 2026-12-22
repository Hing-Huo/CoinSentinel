package com.coinsentinel.oss.data

import org.json.JSONObject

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
    private val ID_RE = Regex("[A-Za-z0-9_-]{1,64}")

    fun isValidId(id: String): Boolean = ID_RE.matches(id)

    fun parse(raw: String, now: Long = System.currentTimeMillis()): List<Announcement> {
        if (raw.isBlank()) return emptyList()
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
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

        val title = (obj.opt("title") as? String)?.trim() ?: return null
        if (title.isEmpty() || title.length > MAX_TITLE) return null

        val bodyRaw = (obj.opt("body") as? String)?.trim() ?: return null
        if (bodyRaw.isEmpty()) return null
        // 服务端正文上限 4000，客户端只展示前 2000 字
        val body = if (bodyRaw.length > MAX_BODY) bodyRaw.substring(0, MAX_BODY) else bodyRaw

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
}

/** 已读记录最多保留 100 个 id */
const val MAX_SEEN_IDS = 100

/** 过滤出未读公告，保持原顺序 */
fun unread(list: List<Announcement>, seenIds: Set<String>): List<Announcement> =
    list.filter { it.id !in seenIds }

/**
 * 标记一批公告已读。
 *
 * 返回新的 [LinkedHashSet]，最新标记的排在末尾；超过 [limit] 时从头部淘汰最旧记录。
 * 已存在的 id 会被移到末尾，避免刚展示过的公告被优先淘汰。
 */
fun markSeen(seen: Set<String>, list: List<Announcement>, limit: Int = MAX_SEEN_IDS): Set<String> {
    val out = LinkedHashSet<String>(seen)
    for (a in list) {
        out.remove(a.id)
        out.add(a.id)
    }
    val it = out.iterator()
    while (out.size > limit && it.hasNext()) {
        it.next()
        it.remove()
    }
    return out
}

/** 已读 id 编码为按行分隔的字符串（id 只含安全字符，不含换行） */
fun encodeSeen(seen: Set<String>): String = seen.joinToString("\n")

/** 解码已读 id：丢弃非法行与重复项，最多保留最近 [MAX_SEEN_IDS] 个 */
fun decodeSeen(raw: String?): LinkedHashSet<String> {
    val out = LinkedHashSet<String>()
    if (raw.isNullOrEmpty()) return out
    for (line in raw.split('\n')) {
        val id = line.trim()
        if (!AnnouncementParser.isValidId(id)) continue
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

    /**
     * 合并多条未读公告：每条 `【重要/提醒/通知】标题\n正文`，之间空行；
     * 最多展示前 [maxShown] 条并注明剩余条数，总长度不超过 [maxChars]。
     */
    fun formatDialogMessage(
        list: List<Announcement>,
        maxShown: Int = MAX_SHOWN,
        maxChars: Int = MAX_MESSAGE_CHARS
    ): String {
        if (list.isEmpty() || maxChars <= 0) return ""
        val shown = list.take(maxShown.coerceAtLeast(0))
        val sb = StringBuilder()
        for (a in shown) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("【").append(label(a.severity)).append("】")
                .append(a.title).append("\n").append(a.body)
        }
        val rest = list.size - shown.size
        if (rest > 0) sb.append("\n\n还有 ").append(rest).append(" 条公告未显示")
        if (sb.length <= maxChars) return sb.toString()
        return if (maxChars == 1) "…" else sb.substring(0, maxChars - 1) + "…"
    }
}
