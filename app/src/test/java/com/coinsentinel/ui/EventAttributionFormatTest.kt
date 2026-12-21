package com.coinsentinel.ui

import com.coinsentinel.net.EventApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警详情归因的纯函数部分。
 *
 * 锁住四件事：
 *  1. 「1 条命中」「3 条命中」的逐字格式（含固定时区，避免不同机器时区导致断言漂移）；
 *  2. 来源名映射（合规要求：币安 / 方程式 / Cointelegraph 必须署名）；
 *  3. 空表返回 null —— 调用方拼空串，正文与改动前逐字一致，不出现空段落；
 *  4. 超长截断：总长不超过上限、以省略号收尾、不产生空行。
 */
class EventAttributionFormatTest {

    /** 2023-11-14 22:13:20 UTC；具体值不重要，只要格式断言与它自洽 */
    private val base = 1_700_000_000_000L

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    private fun label(ts: Long): String = timeFmt.format(Date(ts))

    private val head = "\n\n相关事件（±30 分钟）：\n"

    private fun ev(
        source: String,
        title: String,
        at: Long,
        id: String = "e-$at-$source"
    ) = EventApi.Event(
        id = id,
        source = source,
        channel = "listing",
        title = title,
        summary = "摘要不进详情",
        url = "https://example.test/events/$id",
        publishedAt = at,
        symbols = listOf("XYZ"),
        importance = 1
    )

    @Test
    fun `一条命中时输出标题行加时间来源标题`() {
        val out = EventAttribution.format(
            listOf(ev("binance", "将上线 XYZ (XYZ)", base)),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )
        assertEquals(
            head + label(base) + " · 币安 · 将上线 XYZ (XYZ)",
            out
        )
    }

    @Test
    fun `三条命中时按传入顺序逐行输出且来源名全部映射`() {
        val e1 = ev("binance", "将上线 XYZ (XYZ)", base)
        val e2 = ev("eqn", "价格监测：XYZUSDT 下跌 6.2%", base - 25 * 60_000L)
        val e3 = ev("cointelegraph", "Exchange listing roundup", base - 40 * 60_000L)
        val out = EventAttribution.format(
            listOf(e1, e2, e3),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )

        val expected = head +
            label(e1.publishedAt) + " · 币安 · 将上线 XYZ (XYZ)\n" +
            label(e2.publishedAt) + " · 方程式 · 价格监测：XYZUSDT 下跌 6.2%\n" +
            label(e3.publishedAt) + " · Cointelegraph · Exchange listing roundup"
        assertEquals(expected, out)
        // 三条事件 => 三行正文，不能多出空行
        assertEquals(3, out!!.removePrefix(head).split("\n").size)
    }

    @Test
    fun `未知来源原样显示而不是隐藏`() {
        val out = EventAttribution.format(
            listOf(ev("someblog", "hello XYZ", base)),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )
        assertTrue(out!!.contains(" · someblog · hello XYZ"))
    }

    @Test
    fun `空表返回null`() {
        assertNull(EventAttribution.format(emptyList(), EventAttribution.DEFAULT_MAX_LEN))
    }

    @Test
    fun `时间格式为 MM-dd HH-mm（月日 时分）`() {
        val out = EventAttribution.format(
            listOf(ev("binance", "将上线 XYZ (XYZ)", base)),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )!!
        val firstLine = out.removePrefix(head)
        // 前 11 个字符必须是「MM-dd HH:mm」，后面才是分隔符
        assertTrue(
            "时间格式不对：$firstLine",
            Regex("^\\d{2}-\\d{2} \\d{2}:\\d{2} · 币安 · ").containsMatchIn(firstLine)
        )
        assertEquals(label(base), firstLine.substring(0, 11))
    }

    @Test
    fun `标题里的换行被折叠成一行`() {
        val out = EventAttribution.format(
            listOf(ev("eqn", "第一行\n第二行", base)),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )!!
        assertEquals(1, out.removePrefix(head).split("\n").size)
        assertTrue(out.endsWith("第一行 第二行"))
    }

    @Test
    fun `超长时截断且总长不超过上限`() {
        val long = "上线公告 " + "X".repeat(400)
        val out = EventAttribution.format(listOf(ev("binance", long, base)), maxLen = 80)!!
        assertTrue("超出上限：${out.length}", out.length <= 80)
        assertTrue("缺少省略号", out.endsWith("…"))
        // 截断不能把标题行切出一个空行（看起来像有事件没内容）
        assertFalse(out.endsWith("\n…"))
        assertTrue(out.startsWith("\n\n相关事件（±30 分钟）："))
    }

    @Test
    fun `上限连标题行都放不下时返回null`() {
        assertNull(EventAttribution.format(listOf(ev("binance", "t", base)), maxLen = 5))
        assertNull(EventAttribution.format(listOf(ev("binance", "t", base)), maxLen = 0))
    }

    @Test
    fun `归因文本不含事件URL`() {
        val out = EventAttribution.format(
            listOf(ev("cointelegraph", "XYZ news", base)),
            maxLen = EventAttribution.DEFAULT_MAX_LEN
        )!!
        assertFalse("详情是纯文本，不能出现链接", out.contains("http"))
    }

    @Test
    fun `空币种不查库直接返回null`() {
        // 空串分支在调用 EventStore 之前返回，JVM 单测里不需要 Android 运行时
        assertNull(EventAttribution.line("", base))
        assertNull(EventAttribution.line("   ", base))
    }
}