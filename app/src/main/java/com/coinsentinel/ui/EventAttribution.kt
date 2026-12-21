package com.coinsentinel.ui

import com.coinsentinel.data.EventStore
import com.coinsentinel.net.EventApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 告警详情「事件归因」：同一币种、同一时间窗内的相关事件摘要。
 *
 * 目的：让用户判断这次异动是不是公告/快讯驱动的（上新、下架、突发消息）。
 * 三条硬约束：
 *  1. **纯本地**：只读 `EventStore` 的本地 SQLite 缓存，不发任何网络请求（R4.4）——
 *     断网打开告警详情必须照常显示。
 *  2. **不阻塞 UI**：同步等库最多 [QUERY_TIMEOUT_MS]；超时/库未就绪都只当「没有可归因的事件」，
 *     正文照常渲染（R4.3）。
 *  3. **无命中不追加**：返回 null，调用方拼空串，正文与没有归因功能时逐字一致。
 *
 * 匹配只用币种（`event.symbols`），不依赖方程式的 `coin` 查询参数（R4.2）：
 * 方程式新闻多数条目没有该参数，靠标题里的币种也能命中。
 */
object EventAttribution {

    /** 归因时间窗：告警时刻左右各 30 分钟 */
    const val WINDOW_MIN = 30

    /** 详情里最多列几条。再多会盖过告警本身；`EventStore.aroundBlocking` 上限是 5 */
    const val MAX_EVENTS = 3

    /** 本地库同步读的上限：详情是同步渲染，不能因为一次慢查询卡住 UI */
    const val QUERY_TIMEOUT_MS = 200L

    /**
     * 整段归因文本的长度上限（UTF-16 字符数，含标题行）。
     *
     * 3 条正常标题远小于它，只有极端长标题（部分 RSS 标题会带整段摘要）才触发截断。
     */
    const val DEFAULT_MAX_LEN = 300

    /** 截断标记 */
    private const val ELLIPSIS = "…"

    /** 与 [EventsPage.sourceName] 同一口径：合规要求来源必须署名，未知来源不隐藏 */
    private const val SOURCE_UNKNOWN = "未知来源"

    /** 时间格式与 `EventsPage` 列表一致：`MM-dd HH:mm`，不显示年份以节省宽度 */
    private const val TIME_PATTERN = "MM-dd HH:mm"

    /** 标题里的换行/连续空白折叠成单个空格，保证「一行一条」 */
    private val whitespace = Regex("\\s+")

    /**
     * 查询并格式化为可直接拼进告警详情的片段。
     *
     * @param symbol 告警币种；空串直接返回 null（不查库）
     * @param tsMs 告警触发时刻（epoch ms）
     * @return `"\n\n相关事件（±30 分钟）：\n…"`，无命中返回 null
     */
    fun line(symbol: String, tsMs: Long): String? {
        val sym = symbol.trim()
        if (sym.isEmpty()) return null
        val events = EventStore.aroundBlocking(
            symbol = sym,
            tsMs = tsMs,
            windowMs = WINDOW_MIN * 60_000L,
            limit = MAX_EVENTS,
            timeoutMs = QUERY_TIMEOUT_MS
        )
        return format(events, DEFAULT_MAX_LEN, WINDOW_MIN)
    }

    /**
     * 纯函数（无 IO、无状态），供单测直接调用。
     *
     * 输出形如：
     * ```
     *
     * 相关事件（±30 分钟）：
     * 11-16 21:05 · 币安 · 将上线 XYZ (XYZ)
     * 11-16 20:40 · 方程式 · 价格监测：XYZUSDT 下跌 6.2%
     * ```
     * **不含事件 URL**：详情是纯文本 `setMessage`，链接不可点，展示由事件页承担。
     *
     * @param events 事件列表，按调用方给出的顺序渲染（`EventStore` 已按时间倒序返回）
     * @param maxLen 整段文本上限；超长时保留完整行，末尾补 [ELLIPSIS]
     * @param windowMin 标题里的窗口分钟数
     * @return 无事件、或 [maxLen] 连标题行都放不下时返回 null（不产生半截段落）
     */
    fun format(
        events: List<EventApi.Event>,
        maxLen: Int = DEFAULT_MAX_LEN,
        windowMin: Int = WINDOW_MIN
    ): String? {
        if (events.isEmpty()) return null
        if (maxLen <= 0) return null

        val win = if (windowMin > 0) windowMin else 0
        val head = "\n\n相关事件（±$win 分钟）：\n"
        // 只剩标题行没有正文，用户看到的是「相关事件」后面一片空白，不如不拼
        if (head.length >= maxLen) return null

        val body = events.joinToString("\n") { e ->
            timeLabel(e.publishedAt) + " · " + sourceName(e.source) + " · " + oneLine(e.title)
        }
        val full = head + body
        if (full.length <= maxLen) return full

        // 超长：按字符截断，避免切出半个代理对（emoji 标题），并去掉截断处的换行，
        // 免得留下一个空行看起来像「有事件但没内容」
        var cut = maxLen - ELLIPSIS.length
        if (cut <= 0) return null
        if (Character.isHighSurrogate(full[cut - 1])) cut--
        val kept = full.substring(0, cut).trimEnd('\n', ' ')
        val headOnly = head.trimEnd('\n')
        if (kept.length <= headOnly.length) return null
        return kept + ELLIPSIS
    }

    /** `MM-dd HH:mm`，默认时区（与告警详情里其它时间字段保持一致） */
    private fun timeLabel(ts: Long): String =
        SimpleDateFormat(TIME_PATTERN, Locale.US).format(Date(ts))

    /** 来源名映射：`binance→币安`、`eqn→方程式`、`cointelegraph→Cointelegraph`，其余原样 */
    private fun sourceName(source: String): String {
        val s = source.trim()
        return when (s.lowercase(Locale.US)) {
            "binance" -> "币安"
            "eqn" -> "方程式"
            "cointelegraph" -> "Cointelegraph"
            else -> s.ifEmpty { SOURCE_UNKNOWN }
        }
    }

    private fun oneLine(title: String): String = title.trim().replace(whitespace, " ")
}