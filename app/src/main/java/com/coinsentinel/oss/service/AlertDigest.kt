package com.coinsentinel.oss.service

/**
 * 远程推送的聚合与重试参数。
 *
 * 为什么需要：去掉「同币种 60 秒节流」之后，本地通知不再丢，代价是**远程推送条数也涨了**。
 * Telegram 单聊天大约 1 条/秒，一波行情里几条告警同时发出去就会撞 429；
 * 而原来的失败处理只是打一行日志，等于用户以为收到了、其实没有。
 *
 * 这里只放纯逻辑，便于单测：
 *   - [AlertDigest.merge] 把 2 秒窗口内的多条告警压成一条消息（本地通知仍逐条保留）；
 *   - [AlertDigest.retryAfterSec] 从 Telegram 的 429 响应里取 `retry_after`。
 */
object AlertDigest {

    /** 聚合窗口：太短等于没聚合，太长会让推送延迟到失去意义 */
    const val WINDOW_MS = 2_000L

    /** 一条推送最多列多少条明细，超出折成「另 N 条」 */
    const val MAX_LINES = 8

    /** 429 最多重试几次 */
    const val MAX_RETRY = 2

    /** retry_after 的下限/上限（秒），防止服务端给个离谱的值把线程挂死 */
    const val MIN_RETRY_SEC = 1L
    const val MAX_RETRY_SEC = 60L

    data class Item(val title: String, val body: String)

    /**
     * 把一批告警合并成一条推送。
     *
     * 只有 1 条时**原样返回**——单条告警的文案和以前完全一致，
     * 不能因为加了聚合就让最常见的情况变得奇怪。
     */
    fun merge(items: List<Item>): Pair<String, String>? {
        if (items.isEmpty()) return null
        if (items.size == 1) return items[0].title to items[0].body

        // 同标题合并计数：同一币种同一条件连响两次，没必要占两行
        val counts = LinkedHashMap<String, Int>()
        for (it in items) counts[it.title] = (counts[it.title] ?: 0) + 1

        val lines = ArrayList<String>(counts.size)
        for ((title, n) in counts) {
            lines.add(if (n > 1) "· $title（×$n）" else "· $title")
        }
        val shown = if (lines.size > MAX_LINES) lines.subList(0, MAX_LINES) else lines
        val sb = StringBuilder()
        shown.forEach { 
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(it)
        }
        val rest = lines.size - shown.size
        if (rest > 0) sb.append("\n…另有 ").append(rest).append(" 条，见 App 告警历史")

        // 正文用最后一条的明细做补充：用户点开时至少能看到"现价"这类上下文
        val tail = items.last().body.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }
        if (tail != null) sb.append("\n\n最新：").append(tail)

        return "行情哨兵 · ${items.size} 条告警" to sb.toString()
    }

    /**
     * 解析 Telegram 429 的 `retry_after`。
     *
     * 响应形如 `{"ok":false,"error_code":429,"parameters":{"retry_after":12}}`；
     * 解析不出来就按最小值退避，宁可早一点重试也不要放弃。
     */
    fun retryAfterSec(body: String?): Long {
        if (body.isNullOrBlank()) return MIN_RETRY_SEC
        return try {
            val o = org.json.JSONObject(body)
            val params = o.optJSONObject("parameters")
            val raw = params?.optLong("retry_after", 0L) ?: 0L
            if (raw <= 0L) MIN_RETRY_SEC else raw.coerceIn(MIN_RETRY_SEC, MAX_RETRY_SEC)
        } catch (e: Exception) {
            MIN_RETRY_SEC
        }
    }
}
