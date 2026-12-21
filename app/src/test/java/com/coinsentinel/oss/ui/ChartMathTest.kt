package com.coinsentinel.oss.ui

import com.coinsentinel.oss.engine.Backtest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K 线图的纯计算：可视窗口、价格区间、开盘价近似、价格刻度。
 */
class ChartMathTest {

    private fun c(t: Long, close: Double, high: Double = close, low: Double = close) =
        Backtest.Candle(t, close, high, low)

    private fun flat(n: Int, high: Double = 101.0, low: Double = 99.0) =
        (0 until n).map { c(it * 300_000L, 100.0, high, low) }




    @Test
    fun `可视窗口起点被夹在有效范围`() {
        assertEquals(450, ChartMath.visibleStart(500, 50, 999))
        assertEquals(0, ChartMath.visibleStart(500, 50, -10))
        assertEquals(0, ChartMath.visibleStart(30, 50, 10))
        assertEquals(0, ChartMath.visibleStart(0, 50, 5))
    }


    @Test
    fun `空数据没有价格区间`() {
        assertNull(ChartMath.priceRange(emptyList(), 0, 0))
    }


    @Test
    fun `开盘价用前一根收盘`() {
        val list = listOf(
            c(0, 100.0),
            c(300_000L, 105.0),
            c(600_000L, 102.0)
        )
        assertEquals(100.0, ChartMath.openAt(list, 0), 1e-9)
        assertEquals("第二根的开盘 = 第一根收盘", 100.0, ChartMath.openAt(list, 1), 1e-9)
        assertEquals(105.0, ChartMath.openAt(list, 2), 1e-9)
    }

    @Test
    fun `价格全平时区间仍有高度`() {
        val list = (0 until 10).map { c(it * 300_000L, 100.0, 100.0, 100.0) }
        val r = ChartMath.priceRange(list, 0, 9)
        assertTrue("区间跨度为 0 时要补一个最小高度，不能除以零", r!!.span > 0.0)
    }

    @Test
    fun `价格刻度落在 1-2-5 的整数档`() {
        // 80000 附近 4 等分会得到 2,429.61 这种刻度；归一化后步长必须是 1/2/5×10^n
        val ticks = ChartMath.niceTicks(80_000.0, 80_400.0, 5)
        assertTrue("至少要有 3 个刻度", ticks.size >= 3)
        val step = ticks[1] - ticks[0]
        val lead = step / Math.pow(10.0, Math.floor(Math.log10(step)))
        assertTrue("步长前导位应为 1/2/5，实际 $step", abs(lead - 1) < 1e-9 || abs(lead - 2) < 1e-9 || abs(lead - 5) < 1e-9)
        for (t in ticks) {
            assertTrue("刻度 $t 不能超出区间", t >= 80_000.0 - 1e-6 && t <= 80_400.0 + 1e-6)
        }
        assertEquals("必须整除步长", 0.0, ticks[1] % step, 1e-9)
    }

    @Test
    fun `价格区间为 0 时不产生刻度`() {
        assertTrue(ChartMath.niceTicks(100.0, 100.0, 4).isEmpty())
        assertTrue(ChartMath.niceTicks(0.0, Double.NaN, 4).isEmpty())
    }

    @Test
    fun `小价格也能得到有效刻度`() {
        val ticks = ChartMath.niceTicks(0.0000123, 0.0000129, 4)
        assertTrue(ticks.size >= 2)
        assertTrue("刻度必须递增", ticks.zipWithNext().all { (a, b) -> b > a })
    }
}
