package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警频率 → 成本估算的单测。
 *
 * 这段逻辑会直接显示在设置页上，算错就是给用户一个错误的量级判断，
 * 所以边界（空记录、窗口外、时钟回拨、样本不足）都要钉住。
 */
class AlertCostTest {

    private val day = 86_400_000L
    private val now = 1_800_000_000_000L

    @Test
    fun `没有告警时不给成本结论`() {
        val e = AlertCost.estimate(emptyList(), now, 8)
        assertEquals(0, e.alerts)
        assertEquals(0.0, e.perCoinWeek, 1e-9)
        assertEquals(0.0, e.annualCostHighPct, 1e-9)
        assertFalse(e.enough)
        assertTrue(e.text(), e.text().contains("还没有告警记录"))
    }

    /**
     * 样本不足时不要报频率。
     *
     * 实测：装好 50 分钟、43 条告警，设置页显示「每币每周约 37.6 次」，
     * 下一行又说「告警太少，还算不出成本」——两句话互相打脸，
     * 用户只会记住那个被外推出来的吓人数字。
     */
    @Test
    fun `样本不足时不外推每币每周`() {
        val times = List(5) { now - 10 * 60_000L }
        val e = AlertCost.estimate(times, now, 8, observedSince = now - 60 * 60_000L)
        assertFalse(e.enough)
        val text = e.text()
        assertTrue(text, !text.contains("每币每周"))
        assertTrue(text, text.contains("样本还不够"))
    }

    @Test
    fun `窗口之外的旧记录不计入`() {
        val times = listOf(
            now - 1 * day,          // 窗口内
            now - 6 * day,          // 窗口内
            now - 8 * day,          // 窗口外
            now - 30 * day          // 窗口外
        )
        val e = AlertCost.estimate(times, now, 8)
        assertEquals(2, e.alerts)
    }

    @Test
    fun `时钟回拨产生的未来时间戳不计入`() {
        val times = listOf(now + day, now - day, now - 2 * day)
        val e = AlertCost.estimate(times, now, 8)
        assertEquals(2, e.alerts)
    }

    @Test
    fun `每币每周与年成本按 8 币 7 天 24 条计算`() {
        // 24 条 / 8 币 / 1 周 = 3.0 次每币每周
        val times = List(24) { now - (it % 7) * day - 1000 }
        val e = AlertCost.estimate(times, now, 8)
        assertEquals(3.0, e.perCoinWeek, 1e-9)
        // 上限：每次告警都做一次往返 → 3 * 52 = 156 次/年
        assertEquals(156.0, e.roundTripsHigh, 1e-9)
        // 下限：两次告警凑一次往返
        assertEquals(78.0, e.roundTripsLow, 1e-9)
        // 156 * 0.14% = 21.84%
        assertEquals(21.84, e.annualCostHighPct, 1e-6)
        assertEquals(10.92, e.annualCostLowPct, 1e-6)
        assertTrue(e.enough)
    }

    @Test
    fun `成本上下限始终是两倍关系`() {
        val times = List(10) { now - 2 * day }
        val e = AlertCost.estimate(times, now, 4)
        assertEquals(e.roundTripsHigh, e.roundTripsLow * 2, 1e-9)
        assertEquals(e.annualCostHighPct, e.annualCostLowPct * 2, 1e-9)
    }

    @Test
    fun `三次告警才算样本足够`() {
        val two = List(2) { now - day }
        val three = List(3) { now - day }
        assertFalse(AlertCost.estimate(two, now, 8).enough)
        assertTrue(AlertCost.estimate(three, now, 8).enough)
    }

    @Test
    fun `币数为零时不会除零`() {
        val e = AlertCost.estimate(List(5) { now - day }, now, 0)
        assertTrue(e.perCoinWeek.isFinite())
        assertEquals(5.0, e.perCoinWeek, 1e-9)   // coins 兜底成 1
    }

    @Test
    fun `结论分档随成本升高而变严`() {
        // 每周 1 次/币 → 年成本 3.64%~7.28%，落在「不可忽略」档
        val lowFreq = List(8) { now - (it % 7) * day }
        val e1 = AlertCost.estimate(lowFreq, now, 8)
        assertTrue(e1.text(), e1.verdict().contains("不可忽略"))

        // 每周 6 次/币 → 下限 21.8%，落在「负期望」档
        val highFreq = List(48) { now - (it % 7) * day }
        val e2 = AlertCost.estimate(highFreq, now, 8)
        assertTrue(e2.text(), e2.verdict().contains("负期望"))
    }

    @Test
    fun `摘要里带上次数区间与成本区间`() {
        val times = List(24) { now - (it % 7) * day - 1000 }
        val t = AlertCost.estimate(times, now, 8).text()
        assertTrue(t, t.contains("近 7 天告警 24 条"))
        assertTrue(t, t.contains("每币每周约 3.0 次"))
        assertTrue(t, t.contains("78–156"))
        assertTrue(t, t.contains("10.9%–21.8%"))
    }

    // ---------------- 回测结果里的成本文案 ----------------

    @Test
    fun `回测每年次数按跨度折算`() {
        // 180 天命中 40 次 → 81.1 次/年 → 成本 81.1 × 0.14% = 11.4%/年
        val s = AlertCost.backtestCostLine(40, 180.0, 0.0, directional = false)
        assertTrue(s, s.contains("每年约 81 次"))
        assertTrue(s, s.contains("11.4%"))
    }

    @Test
    fun `单次幅度低于往返成本时标负期望`() {
        // 平均 0.08% < 0.14% → 结构性负期望
        val s = AlertCost.backtestCostLine(50, 90.0, 0.08, directional = true)
        assertTrue(s, s.contains("结构性负期望"))
        assertFalse(s, s.contains("="))
    }

    @Test
    fun `单次幅度高于成本时给出净值`() {
        val s = AlertCost.backtestCostLine(50, 90.0, 0.50, directional = true)
        assertTrue(s, s.contains("净 0.360%"))
    }

    @Test
    fun `无方向规则不算幅度比较`() {
        val s = AlertCost.backtestCostLine(50, 90.0, 0.80, directional = false)
        assertTrue(s, s.contains("成本约"))
        assertFalse("无方向规则不该比较单次幅度", s.contains("单次平均幅度"))
    }

    @Test
    fun `频率太低或没有命中时不输出`() {
        assertEquals("", AlertCost.backtestCostLine(0, 90.0, 0.5, true))
        // 一年不到 1 次 → 不输出，避免"每年约 0 次"这种废话
        assertEquals("", AlertCost.backtestCostLine(1, 800.0, 0.5, true))
        assertEquals("", AlertCost.backtestCostLine(10, 0.0, 0.5, true))
    }
}
