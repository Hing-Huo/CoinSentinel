package com.coinsentinel.oss.data

import com.coinsentinel.oss.data.MarketHistoryCore.BarRow
import com.coinsentinel.oss.data.MarketHistoryCore.M5
import com.coinsentinel.oss.data.MarketHistoryCore.H1
import com.coinsentinel.oss.data.MarketHistoryCore.D1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史数据落库的纯逻辑测试。
 *
 * 这里专门盯三类最容易静默出错的点：
 *  - 时间桶差一根（5m 桶对齐到 299999 还是 300000）
 *  - OHLC 的 open/close 取反、high/low 用了末值
 *  - CSV 里的逗号/引号把列冲散
 */
class MarketHistoryCoreTest {

    @Test
    fun bucketAlignsDownForFiveMinutes() {
        assertEquals(0L, MarketHistoryCore.bucket(0L, M5))
        assertEquals(0L, MarketHistoryCore.bucket(1L, M5))
        assertEquals(0L, MarketHistoryCore.bucket(299_999L, M5))
        assertEquals(300_000L, MarketHistoryCore.bucket(300_000L, M5))
        assertEquals(300_000L, MarketHistoryCore.bucket(599_999L, M5))
        assertEquals(600_000L, MarketHistoryCore.bucket(600_000L, M5))
    }

    @Test
    fun bucketAlignsForHourAndDay() {
        val t = 1_700_123_456_789L
        val h = MarketHistoryCore.bucket(t, H1)
        assertEquals(0L, h % H1)
        assertTrue(h <= t && t - h < H1)

        val d = MarketHistoryCore.bucket(t, D1)
        assertEquals(0L, d % D1)
        assertTrue(d <= t && t - d < D1)
    }

    @Test
    fun aggKeepsFirstOpenLastCloseAndExtremes() {
        val a = MarketHistoryCore.Agg(0L, 100.0, 100.0, 100.0, 100.0)
        a.offer(105.0)
        a.offer(95.0)
        a.offer(102.0)
        val b = a.toBar("BTCUSDT", "price", "5m")
        assertEquals(100.0, b.o, 0.0)
        assertEquals(105.0, b.h, 0.0)
        assertEquals(95.0, b.l, 0.0)
        assertEquals(102.0, b.c, 0.0)
        assertEquals("BTCUSDT", b.symbol)
        assertEquals("5m", b.interval)
    }

    @Test
    fun aggSinglePriceIsFlatBar() {
        val a = MarketHistoryCore.Agg(300_000L, 50.0, 50.0, 50.0, 50.0)
        val b = a.toBar("ETHUSDT", "price", "5m")
        assertEquals(50.0, b.o, 0.0)
        assertEquals(50.0, b.h, 0.0)
        assertEquals(50.0, b.l, 0.0)
        assertEquals(50.0, b.c, 0.0)
    }

    @Test
    fun cutoffIsStrictlyBefore() {
        assertEquals(500L, MarketHistoryCore.cutoff(1_000L, 500L))
        assertEquals(-500L, MarketHistoryCore.cutoff(0L, 500L))
    }

    @Test
    fun csvEscapesCommaQuoteAndNewline() {
        assertEquals("abc", MarketHistoryCore.csvEscape("abc"))
        assertEquals("\"a,b\"", MarketHistoryCore.csvEscape("a,b"))
        assertEquals("\"a\"\"b\"", MarketHistoryCore.csvEscape("a\"b"))
        assertEquals("\"a\nb\"", MarketHistoryCore.csvEscape("a\nb"))
        assertEquals("\"a\rb\"", MarketHistoryCore.csvEscape("a\rb"))
        assertEquals("'=1+1", MarketHistoryCore.csvEscape("=1+1"))
        assertEquals("'+1", MarketHistoryCore.csvEscape("+1"))
        assertEquals("'-1", MarketHistoryCore.csvEscape("-1"))
        assertEquals("'@SUM(A1:A2)", MarketHistoryCore.csvEscape("@SUM(A1:A2)"))
        assertEquals("'\t=1+1", MarketHistoryCore.csvEscape("\t=1+1"))
        assertEquals("\"'=a,b\"", MarketHistoryCore.csvEscape("=a,b"))
    }

    @Test
    fun csvLineWritesEmptyForNonFinite() {
        val line = MarketHistoryCore.csvLine("x", Double.NaN, 1.5, Double.POSITIVE_INFINITY)
        assertEquals("x,,1.5,", line)
    }

    @Test
    fun barRowCarriesAllFields() {
        val b = BarRow("SOLUSDT", "oi", "1h", 3_600_000L, 1.0, 2.0, 0.5, 1.5)
        assertEquals("SOLUSDT", b.symbol)
        assertEquals("oi", b.metric)
        assertEquals("1h", b.interval)
        assertEquals(3_600_000L, b.ts)
        assertEquals(1.0, b.o, 0.0)
        assertEquals(2.0, b.h, 0.0)
        assertEquals(0.5, b.l, 0.0)
        assertEquals(1.5, b.c, 0.0)
    }

    /**
     * 压缩边界回归：cut 落在整点桶中间时，第二轮只拿到该桶的后半段。
     * 必须「保留旧 open / high 取并集 / low 取并集 / 用新 close」，
     * 否则前半段会被 REPLACE 冲掉（曾实测 10:00 柱从 100/110 变成 111/111）。
     */
    @Test
    fun mergeBarKeepsEarlierOpenAndLaterClose() {
        val early = BarRow("BTCUSDT", "oi_gate", "1h", 0L, 100.0, 110.0, 100.0, 110.0)
        val late = BarRow("BTCUSDT", "oi_gate", "1h", 0L, 111.0, 111.0, 111.0, 111.0)
        val m = MarketHistoryCore.mergeBar(early, late)
        assertEquals(100.0, m.o, 0.0)
        assertEquals(111.0, m.h, 0.0)
        assertEquals(100.0, m.l, 0.0)
        assertEquals(111.0, m.c, 0.0)
    }

    @Test
    fun mergeBarTakesWiderExtremesFromEitherSide() {
        val early = BarRow("BTCUSDT", "price", "1h", 0L, 100.0, 120.0, 90.0, 105.0)
        val late = BarRow("BTCUSDT", "price", "1h", 0L, 105.0, 110.0, 80.0, 85.0)
        val m = MarketHistoryCore.mergeBar(early, late)
        assertEquals(100.0, m.o, 0.0)
        assertEquals(120.0, m.h, 0.0)
        assertEquals(80.0, m.l, 0.0)
        assertEquals(85.0, m.c, 0.0)
        // 合并后再合并同一段，结果不变（压缩重试必须幂等）
        val again = MarketHistoryCore.mergeBar(m, late)
        assertEquals(m, again)
    }

    /**
     * 成交量：24h 累计成交额只能靠差分，负值（24h 窗口回卷）必须丢弃。
     *
     * 把负增量当成交额累加，会让一根 5m 柱的成交量变成负数或天文数字，
     * 而 OHLC 完全正常——这种错在图上根本看不出来。
     */
    @Test
    fun `成交额增量只累加正数`() {
        val a = MarketHistoryCore.Agg(0L, 100.0, 100.0, 100.0, 100.0)
        a.addVolume(1_000.0)
        a.addVolume(500.0)
        assertEquals(1_500.0, a.v, 0.0)
        a.addVolume(-800.0)          // 24h 窗口回卷 → 丢
        a.addVolume(Double.NaN)      // 坏值 → 丢
        assertEquals(1_500.0, a.v, 0.0)
    }

    @Test
    fun `聚合结果带上成交量`() {
        val a = MarketHistoryCore.Agg(300_000L, 1.0, 2.0, 0.5, 1.5)
        a.addVolume(42.0)
        val b = a.toBar("BTCUSDT", "price", "5m")
        assertEquals(42.0, b.v, 0.0)
    }

    /** 压缩边界合并时两段成交量要相加，否则 1h 柱的量和 5m 柱加起来对不上 */
    @Test
    fun `合并同一根桶时成交量相加`() {
        val early = BarRow("BTCUSDT", "price", "1h", 0L, 100.0, 110.0, 100.0, 110.0, 60.0)
        val late = BarRow("BTCUSDT", "price", "1h", 0L, 111.0, 111.0, 111.0, 111.0, 40.0)
        val m = MarketHistoryCore.mergeBar(early, late)
        assertEquals(100.0, m.v, 0.0)
    }

    /**
     * 币安与 Gate 的持仓量不是同一条曲线（同一时刻约 7.5B vs 2.26B），
     * 只要有一个 Gate 指标用回币安的名字，导入 bars.db 就会出现断崖。
     */
    @Test
    fun gateMetricsNeverCollideWithBinanceNames() {
        val gate = listOf(
            MarketHistoryCore.METRIC_OI_GATE,
            MarketHistoryCore.METRIC_OI_COIN_GATE,
            MarketHistoryCore.METRIC_MARK_GATE,
            MarketHistoryCore.METRIC_LS_ALL_GATE,
            MarketHistoryCore.METRIC_LS_TOP_GATE,
            MarketHistoryCore.METRIC_TAKER_GATE
        )
        val binance = listOf("oi", "oi_coin", "mark", "ls_all", "ls_all_acc", "ls_top", "taker")
        for (g in gate) {
            assertTrue("$g 必须带 _gate 后缀", g.endsWith("_gate"))
            assertTrue("$g 与币安指标重名", g !in binance)
        }
        assertEquals("oi_gate", MarketHistoryCore.METRIC_OI_GATE)
        // 同源的两个指标保持与 PC 端一致
        assertEquals("price", MarketHistoryCore.METRIC_PRICE)
        assertEquals("funding", MarketHistoryCore.METRIC_FUNDING)
    }

    /**
     * OI 采样按来源分流：聚合写 `_agg`，Gate 兜底写 `_gate`。
     *
     * 这是 v2.x 最容易悄悄坏掉的一条：`OiPoller.emit()` 被两条路径共用，
     * 只要 `onOi` 忘了看 source，聚合挂掉时 Gate 单所就会污染全市场序列，
     * 导入 bars.db 时出现一个数量级的断崖。
     */
    @Test
    fun oiMetricNamesRouteBySource() {
        val agg = MarketHistoryCore.oiMetricNames(aggregated = true)
        assertEquals("oi_agg", agg.first)
        assertEquals("oi_coin_agg", agg.second)
        assertEquals("mark_agg", agg.third)

        val gate = MarketHistoryCore.oiMetricNames(aggregated = false)
        assertEquals("oi_gate", gate.first)
        assertEquals("oi_coin_gate", gate.second)
        assertEquals("mark_gate", gate.third)

        // 两组绝不能有任何一列同名
        assertTrue(agg.first != gate.first)
        assertTrue(agg.second != gate.second)
        assertTrue(agg.third != gate.third)
    }
}
