package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 报警上下文：没有数据的项要跳过，不能显示成 0 */
class AlertContextTest {

    @Test
    fun `全是空数据时不产生文案`() {
        val s = AlertContext.Snapshot()
        assertFalse(AlertContext.hasData(s))
        assertEquals("", AlertContext.line(s))
    }

    @Test
    fun `只有动量时只输出动量`() {
        val s = AlertContext.Snapshot(chg5mPct = 0.82)
        assertEquals("5 分钟 +0.82%", AlertContext.line(s))
    }

    @Test
    fun `明显放量才展示倍数`() {
        assertEquals(
            "5 分钟 +1.00% · 量能 2.3×",
            AlertContext.line(AlertContext.Snapshot(chg5mPct = 1.0, volRatio = 2.3))
        )
        // 0.95 倍属于正常波动，不占位置
        assertEquals(
            "5 分钟 +1.00%",
            AlertContext.line(AlertContext.Snapshot(chg5mPct = 1.0, volRatio = 0.95))
        )
        // 明显缩量用百分比表达
        assertTrue(
            AlertContext.line(AlertContext.Snapshot(volRatio = 0.5)).contains("量能 50%")
        )
    }

    @Test
    fun `距高点和距低点只取更近的一侧`() {
        val s = AlertContext.Snapshot(distHighPct = 0.4, distLowPct = 12.0)
        assertTrue(AlertContext.line(s).contains("距高点 0.40%"))
        assertFalse(AlertContext.line(s).contains("距低点"))

        val s2 = AlertContext.Snapshot(distHighPct = 9.0, distLowPct = 0.3)
        assertTrue(AlertContext.line(s2).contains("距低点 0.30%"))
    }

    @Test
    fun `持仓数据参与展示`() {
        val line = AlertContext.line(AlertContext.Snapshot(oiPct = -1.9))
        assertTrue(line.contains("持仓 -1.90%"))
    }

    @Test
    fun `持仓项带上来源与窗口`() {
        val line = AlertContext.line(
            AlertContext.Snapshot(oiPct = 1.9, oiNote = "全市场 · 15 分钟")
        )
        assertTrue(line.contains("持仓 +1.90%（全市场 · 15 分钟）"))
    }

    @Test
    fun `距高低点计算与零值保护`() {
        assertEquals(2.0, AlertContext.distToHigh(98.0, 100.0), 1e-9)
        assertEquals(4.0, AlertContext.distToLow(104.0, 100.0), 1e-9)
        assertTrue(AlertContext.distToHigh(98.0, 0.0).isNaN())
        assertTrue(AlertContext.distToLow(0.0, 100.0).isNaN())
    }

    @Test
    fun `跌破低点时距离钳到零而不是负数`() {
        // 行情源的 24h low 是滚动值，砸盘瞬间可能还停在 price 上方。
        // 不钳零会让通知里出现「距低点 -0.05%」这种自相矛盾的说法
        assertEquals(0.0, AlertContext.distToLow(99.0, 100.0), 1e-9)
        assertEquals(0.0, AlertContext.distToHigh(102.0, 100.0), 1e-9)
        // 钳零后展示成 0.00%，不是「—」（那表示没数据）
        assertTrue(AlertContext.line(AlertContext.Snapshot(distLowPct = 0.0)).contains("距低点 0.00%"))
    }

    @Test
    fun `NaN 不会渲染成数字`() {
        assertEquals("—", AlertContext.pct(Double.NaN))
        assertEquals("+1.23%", AlertContext.pct(1.234))
    }
}
