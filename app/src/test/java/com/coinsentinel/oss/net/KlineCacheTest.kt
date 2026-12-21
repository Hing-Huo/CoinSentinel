package com.coinsentinel.oss.net

import com.coinsentinel.oss.engine.Backtest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K 线缓存的合并逻辑。
 *
 * 这块全是纯函数，但错了会让回测**悄悄**用上不完整或重复的数据——
 * 用户看到的胜率是错的，却没有任何报错提示。所以每条都得钉住。
 */
class KlineCacheTest {

    private val barMs = 900_000L                       // 15 分钟
    private val t0 = 1_700_000_000_000L

    private fun c(i: Int, close: Double = 100.0) =
        Backtest.Candle(t0 + i * barMs, close, close + 1, close - 1, 1000.0)

    @Test
    fun `未收盘的最后一根要被丢掉`() {
        val bars = listOf(c(0), c(1), c(2))
        // 现在刚好在第 3 根刚开始的时候：第 3 根还没收盘
        val now = bars[2].t + barMs / 2
        val merged = KlineCache.merge(emptyList(), bars, 100, barMs, now)

        assertEquals(2, merged.size)
        assertTrue("未收盘的不能进结果", merged.none { it.t == bars[2].t })
    }

    @Test
    fun `刚好收盘的那一根要保留`() {
        val bars = listOf(c(0), c(1), c(2))
        val now = bars[2].t + barMs      // 边界：正好收盘
        val merged = KlineCache.merge(emptyList(), bars, 100, barMs, now)
        assertEquals(3, merged.size)
    }

    @Test
    fun `重叠的一根不会被算两次`() {
        // 增量补拉时会从最后一根开始（故意重叠一根，防止两段之间有缝）
        val old = listOf(c(0), c(1), c(2))
        val fresh = listOf(c(2), c(3))
        val merged = KlineCache.merge(old, fresh, 100, barMs, t0 + 10 * barMs)

        assertEquals(4, merged.size)
        assertEquals("时间必须严格递增", merged.map { it.t }.distinct().size, merged.size)
    }

    @Test
    fun `超过目标根数时只留最近的`() {
        val bars = (0 until 100).map { c(it) }
        val merged = KlineCache.merge(emptyList(), bars, 30, barMs, t0 + 1000 * barMs)

        assertEquals(30, merged.size)
        assertEquals("留的必须是最新那批", bars[70].t, merged.first().t)
        assertEquals(bars[99].t, merged.last().t)
    }

    @Test
    fun `坏数据被过滤掉`() {
        val bars = listOf(
            c(0),
            Backtest.Candle(0L, 100.0, 101.0, 99.0, 1.0),      // 时间戳为 0
            Backtest.Candle(t0 + barMs, 0.0, 1.0, 1.0, 1.0),   // 收盘价为 0
            c(2)
        )
        val merged = KlineCache.merge(emptyList(), bars, 100, barMs, t0 + 10 * barMs)
        assertEquals(2, merged.size)
    }

    @Test
    fun `乱序输入也会按时间排好`() {
        val bars = listOf(c(2), c(0), c(1))
        val merged = KlineCache.merge(emptyList(), bars, 100, barMs, t0 + 10 * barMs)
        assertEquals(listOf(c(0).t, c(1).t, c(2).t), merged.map { it.t })
    }

    @Test
    fun `空输入不会崩`() {
        assertTrue(KlineCache.merge(emptyList(), emptyList(), 100, barMs, t0).isEmpty())
    }

    @Test
    fun `微盘币的价格精度不能丢`() {
        // 用 %.8f 会把这两个价位写成同一个字符串，导致回测价格错乱
        assertEquals("0.000012341", KlineCache.fmt(0.000012341))
        assertEquals("0.000012342", KlineCache.fmt(0.000012342))
        assertTrue(KlineCache.fmt(0.000012341) != KlineCache.fmt(0.000012342))
    }

    @Test
    fun `整数价格不写成 80000_0`() {
        assertEquals("80000", KlineCache.fmt(80_000.0))
        assertEquals("1", KlineCache.fmt(1.0))
    }

    @Test
    fun `大额成交额保留完整精度`() {
        assertEquals("1234567890", KlineCache.fmt(1_234_567_890.0))
        assertTrue(KlineCache.fmt(1234.5678).startsWith("1234.5678"))
    }
}
