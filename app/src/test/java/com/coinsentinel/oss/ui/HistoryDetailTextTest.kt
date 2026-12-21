package com.coinsentinel.oss.ui

import com.coinsentinel.oss.data.AlertHistory
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警详情正文。
 *
 * 用户反馈「从历史里查看，看不了完整的信息，有些内容它没有」——根因是
 * 通知正文（24h 涨跌 / 动量 / 量能 / 持仓 / 距高低点 / 主动买占比）从来没落库。
 * 这里锁住：正文必须原样出现在详情里，旧记录要明确说明而不是留白。
 */
class HistoryDetailTextTest {

    private val utc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun rec(
        note: String = "",
        detail: String = "",
        title: String = "价格向上突破 · 价格 ≥ 65000.00",
        kind: AlertHistory.Kind = AlertHistory.Kind.RULE,
        price: Double = 65_120.5
    ) = AlertHistory.Rec(
        at = 1_700_000_000_000L,   // 2023-11-14 22:13:20 UTC
        symbol = "BTCUSDT",
        title = title,
        price = price,
        kind = kind,
        detail = detail,
        note = note
    )

    private val note = "价格向上突破 · 价格 ≥ 65000.00\n" +
        "现价 65,120.5  ·  24h +3.42%\n" +
        "5 分钟 +0.82% · 量能 2.3× · 持仓 +1.9% · 距高点 0.40%"

    @Test
    fun `新记录的正文完整出现在详情里`() {
        val text = HistoryPage.detailText(rec(note = note), utc)
        assertTrue("缺 24h 涨跌", text.contains("24h +3.42%"))
        assertTrue("缺 5 分钟动量", text.contains("5 分钟 +0.82%"))
        assertTrue("缺量能", text.contains("量能 2.3×"))
        assertTrue("缺持仓变化", text.contains("持仓 +1.9%"))
        assertTrue("缺距高点", text.contains("距高点 0.40%"))
    }

    @Test
    fun `正文不会重复标题那一段`() {
        val text = HistoryPage.detailText(rec(note = note), utc)
        // 标题里已有「价格向上突破 · 价格 ≥ 65000.00」，正文第一行是同一句，
        // 只应作为上下文出现，不能被额外再拼一次标题
        val first = "价格向上突破 · 价格 ≥ 65000.00"
        assertTrue(text.indexOf(first) == text.lastIndexOf(first))
    }

    @Test
    fun `旧记录退回标题并说明没有上下文`() {
        val text = HistoryPage.detailText(rec(note = ""), utc)
        assertTrue(text.contains("价格向上突破"))
        assertTrue(text.contains("旧版本记录"))
    }


    @Test
    fun `没有价格时不显示价格行`() {
        val text = HistoryPage.detailText(rec(note = "x", price = 0.0), utc)
        assertFalse(text.contains("价格　"))
        assertTrue(text.contains("时间　"))
        assertTrue(text.contains("币种　BTCUSDT"))
    }


}
