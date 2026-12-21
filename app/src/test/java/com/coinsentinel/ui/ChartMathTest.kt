package com.coinsentinel.ui

import com.coinsentinel.engine.Backtest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K 线图的纯计算：通道、可视窗口、价格区间、突破标记、开盘价近似。
 *
 * 这些错误在真机上只能靠肉眼看出来（通道线少一截、拖到边界一片空白），
 * 放到纯函数里才能用单测钉住。
 */
class ChartMathTest {

    private fun c(t: Long, close: Double, high: Double = close, low: Double = close) =
        Backtest.Candle(t, close, high, low)

    private fun flat(n: Int, high: Double = 101.0, low: Double = 99.0) =
        (0 until n).map { c(it * 300_000L, 100.0, high, low) }

    @Test
    fun `通道不包含当前柱`() {
        // 当前柱自己冲到 130，如果算进通道，收盘永远突破不了
        val list = flat(20) + c(20 * 300_000L, 110.0, 130.0, 100.0)
        val ch = ChartMath.channel(list, 20)
        assertEquals("上轨应是前 20 根的最高价", 101.0, ch.upper[20], 1e-9)
        assertEquals("下轨应是前 20 根的最低价", 99.0, ch.lower[20], 1e-9)
    }

    @Test
    fun `不足 N 根的位置没有通道值`() {
        val ch = ChartMath.channel(flat(30), 20)
        for (i in 0 until 20) {
            assertFalse("第 $i 根不足 20 根历史，不能有通道", ch.valid(i))
        }
        assertTrue("第 20 根起才有效", ch.valid(20))
    }

    @Test
    fun `窗口根数为 0 时全零`() {
        val ch = ChartMath.channel(flat(10), 0)
        assertFalse(ch.valid(9))
        assertEquals(0.0, ch.upper[9], 1e-9)
    }

    @Test
    fun `可视窗口起点被夹在有效范围`() {
        assertEquals(450, ChartMath.visibleStart(500, 50, 999))
        assertEquals(0, ChartMath.visibleStart(500, 50, -10))
        assertEquals(0, ChartMath.visibleStart(30, 50, 10))
        assertEquals(0, ChartMath.visibleStart(0, 50, 5))
    }

    @Test
    fun `价格区间必须包含通道线`() {
        // 第 0 根有一根 300 的长上影，后面的通道上轨会停在 300，
        // 而可视区（从第 5 根起）的最高价只有 100 —— 只按 K 线算会把上轨切掉
        val list = (0 until 20).map {
            c(it * 300_000L, 100.0, if (it == 0) 300.0 else 100.0, 90.0)
        }
        val ch = ChartMath.channel(list, 5)
        val r = ChartMath.priceRange(list, 5, 19, ch)
        assertTrue("上边界要容得下 300 的上轨", r!!.max >= 300.0)
        assertTrue("下边界要留出余量", r.min < 90.0)
    }

    @Test
    fun `空数据没有价格区间`() {
        assertNull(ChartMath.priceRange(emptyList(), 0, 0, null))
    }

    @Test
    fun `突破判定分上下轨`() {
        val list = flat(10) + c(10 * 300_000L, 310.0, 310.0, 100.0)
        val ch = ChartMath.channel(list, 5)
        assertEquals("收盘 310 高于上轨 101", 1, ChartMath.breakout(list, ch, 10))
        val down = flat(10) + c(10 * 300_000L, 50.0, 100.0, 50.0)
        val ch2 = ChartMath.channel(down, 5)
        assertEquals("收盘 50 低于下轨 99", -1, ChartMath.breakout(down, ch2, 10))
        val inside = flat(12)
        val ch3 = ChartMath.channel(inside, 5)
        assertEquals("通道内不算突破", 0, ChartMath.breakout(inside, ch3, 10))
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
        val r = ChartMath.priceRange(list, 0, 9, null)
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
