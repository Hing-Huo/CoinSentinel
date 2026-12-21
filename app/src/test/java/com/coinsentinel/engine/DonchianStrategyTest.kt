package com.coinsentinel.engine.strategy

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.ExtraCond
import com.coinsentinel.data.BarWindow
import com.coinsentinel.data.MarketHistoryCore
import com.coinsentinel.data.Ticker
import com.coinsentinel.data.RuleSpec
import com.coinsentinel.data.RuleType
import com.coinsentinel.data.RuleWindow
import com.coinsentinel.engine.Backtest
import com.coinsentinel.engine.RuleEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 唐奇安通道：判定、去重、回退、回测、窗口夹取。
 *
 * 这里钉住四个容易写错、而且错了不会报错只会「静默算成别的」的点：
 *  1. 通道**不含当前柱**（含了永远差一点，突破报不出来）；
 *  2. 同一根柱只判一次（否则盘中反复刺穿会连报）；
 *  3. 数据不足 N 根时闭嘴（不能拿更短的窗口凑一个更窄的通道）；
 *  4. 回测起点已经在线外时不算突破（多一个假样本会拉低胜率）。
 */
class DonchianStrategyTest {

    private class FakeView(
        override val price: Double,
        override val ts: Long,
        private val bars: List<BarWindow.Bar>
    ) : MarketView {
        override val changePercent = 0.0
        override val high24h = 0.0
        override val low24h = 0.0
        override val takerBuyRatio = 0.0
        override fun changePct(windowSec: Int) = 0.0
        override fun amplitudePct(windowSec: Int) = 0.0
        override fun volumeSurgeRatio(windowSec: Int) = 0.0
        override fun barsClosed(count: Int): List<BarWindow.Bar>? =
            if (bars.size < count) null else bars.takeLast(count)
    }

    private fun bar(ts: Long, high: Double, low: Double, close: Double) =
        BarWindow.Bar(ts, close, high, low, close)

    /** 20 根 99–101 的平盘，最后接一根收盘 [lastClose] 的柱子 */
    private fun bars(
        lastClose: Double,
        lastHigh: Double = lastClose,
        lastLow: Double = 100.0,
        lastTs: Long = 20 * 300_000L
    ): List<BarWindow.Bar> {
        val out = ArrayList<BarWindow.Bar>()
        for (i in 0 until 20) {
            val ts = i * 300_000L
            out.add(bar(ts, 101.0, 99.0, 100.0))
        }
        out.add(bar(lastTs, lastHigh, lastLow, lastClose))
        return out
    }

    private fun rule(threshold: Double = 0.0, dir: Int = 1, windowSec: Int = 20 * 300) =
        AlertRule(
            id = "d", symbol = "BTCUSDT", type = RuleType.DONCHIAN,
            threshold = threshold, windowSec = windowSec, dir = dir
        )

    @Test
    fun `收盘突破前 20 根高点命中`() {
        val r = rule()
        val v = DonchianStrategy.evaluate(FakeView(110.0, 20 * 300_000L, bars(110.0)), r)
        assertTrue("收盘 110 > 前 20 根最高 101，应命中", v.hit)
        assertEquals("要把这根柱的时间戳报给引擎", 20 * 300_000L, v.barTs)
        assertEquals(
            "策略自己不能写 lastBarTs：引擎还有附加条件/联动两道闸，提前记账会把这次突破吞掉",
            0L, r.lastBarTs
        )
    }

    @Test
    fun `通道不含当前柱`() {
        // 当前柱自己 high=120，如果被算进通道里，收盘 110 永远突破不了
        val r = rule()
        val v = DonchianStrategy.evaluate(
            FakeView(110.0, 20 * 300_000L, bars(110.0, lastHigh = 120.0)),
            r
        )
        assertTrue("当前柱的高点不能算进通道", v.hit)
    }

    @Test
    fun `突破缓冲按百分比生效`() {
        // 上轨 101，缓冲 0.5% → 需要 101.505
        val below = DonchianStrategy.evaluate(
            FakeView(101.5, 20 * 300_000L, bars(101.5)),
            rule(threshold = 0.5)
        )
        assertFalse("101.5 未超过 101×(1+0.5%)", below.hit)

        val above = DonchianStrategy.evaluate(
            FakeView(102.0, 20 * 300_000L, bars(102.0)),
            rule(threshold = 0.5)
        )
        assertTrue("102 超过缓冲线", above.hit)
    }

    @Test
    fun `双向规则下轨跌破也命中`() {
        val r = rule(dir = 0)
        val v = DonchianStrategy.evaluate(
            FakeView(95.0, 20 * 300_000L, bars(95.0, lastHigh = 100.0, lastLow = 95.0)),
            r
        )
        assertTrue("双向规则应报下轨跌破", v.hit)
    }

    @Test
    fun `同一根柱的判定结果稳定，去重交给引擎`() {
        // 去重的记账点是引擎的推送动作（Verdict.barTs），策略本身不写 lastBarTs。
        // 这样「命中但被附加条件挡下」时，条件满足后还能对同一根柱补报。
        val r = rule()
        val first = DonchianStrategy.evaluate(FakeView(110.0, 20 * 300_000L, bars(110.0)), r)
        val again = DonchianStrategy.evaluate(FakeView(110.5, 20 * 300_000L, bars(110.5)), r)
        assertTrue(first.hit && again.hit)
        assertEquals("两次都指向同一根柱", first.barTs, again.barTs)
        assertEquals(0L, r.lastBarTs)
    }

    @Test
    fun `柱数不足时不判也不消耗该柱`() {
        val r = rule()
        val short = ArrayList<BarWindow.Bar>()
        for (i in 0 until 10) short.add(bar(i * 300_000L, 101.0, 99.0, 110.0))
        val v = DonchianStrategy.evaluate(FakeView(110.0, 9 * 300_000L, short), r)
        assertFalse("10 根不够 20 根通道，不能判", v.hit)
        assertEquals("数据不足时不能记住这根柱，否则回填完成后会永久跳过", 0L, r.lastBarTs)
    }

    @Test
    fun `回到通道内才重新装填`() {
        val r = rule()
        assertTrue(DonchianStrategy.evaluate(FakeView(110.0, 20 * 300_000L, bars(110.0)), r).hit)
        r.armed = false

        // 贴在上轨外侧 0.05%：不能装填，否则贴着轨道抖就会反复报
        val sticky = DonchianStrategy.evaluate(
            FakeView(100.99, 21 * 300_000L, bars(100.99, lastTs = 21 * 300_000L)),
            r
        )
        assertFalse("贴着上轨不该重新装填", sticky.rearm)

        // 回到 100.5（低于 101×0.9985）才算回到通道内
        val back = DonchianStrategy.evaluate(
            FakeView(100.5, 22 * 300_000L, bars(100.5, lastTs = 22 * 300_000L)),
            r
        )
        assertTrue("回到通道内应重新装填", back.rearm)
    }

    @Test
    fun `回测按收盘突破统计且不重复计同一次突破`() {
        val cs = ArrayList<Backtest.Candle>()
        for (i in 0 until 20) cs.add(Backtest.Candle(i * 300_000L, 100.0, 101.0, 99.0))
        cs.add(Backtest.Candle(20 * 300_000L, 110.0, 110.0, 100.0))
        for (i in 21 until 26) cs.add(Backtest.Candle(i * 300_000L, 111.0, 112.0, 110.0))

        val r = Backtest.run(rule(), cs, horizonBars = 1, barSec = 300)
        assertEquals("一次突破只算一次命中", 1, r.hits)
        assertEquals("后续继续上涨，算方向正确", 1, r.good)
    }

    @Test
    fun `窗口按整根 5 分钟柱对齐`() {
        assertEquals(300, RuleWindow.clamp(RuleType.DONCHIAN, 300).windowSec)
        assertEquals("1000 秒四舍五入到 3 根 = 900 秒", 900, RuleWindow.clamp(RuleType.DONCHIAN, 1000).windowSec)
        assertNotNull("非整根要对齐并提示", RuleWindow.clamp(RuleType.DONCHIAN, 1000).hint)
        assertEquals(300, RuleWindow.clamp(RuleType.DONCHIAN, 0).windowSec)
        assertEquals(
            RuleSpec.MAX_BAR_WINDOW_SEC,
            RuleWindow.clamp(RuleType.DONCHIAN, 9_999_999).windowSec
        )
    }

    @Test
    fun `描述带通道根数与缓冲`() {
        val text = rule(threshold = 0.3).describe()
        assertTrue(text, text.contains("突破 20 根 5m 通道上轨"))
        assertTrue(text, text.contains("0.3%"))
    }

    @Test
    fun `JSON 往返保留 7 天窗口与 0 缓冲`() {
        val src = rule(threshold = 0.0, windowSec = RuleSpec.MAX_BAR_WINDOW_SEC, dir = 0)
        val back = AlertRule.fromJson(src.toJson())
        assertEquals(RuleType.DONCHIAN, back.type)
        assertEquals(RuleSpec.MAX_BAR_WINDOW_SEC, back.windowSec)
        assertEquals(0.0, back.threshold, 1e-9)
        assertEquals(0, back.dir)
    }

    @Test
    fun `引擎只在柱收盘时触发一次`() {
        BarWindow.clear()
        val base = 1_700_000_000_000L / 300_000L * 300_000L
        try {
            for (i in 0 until 20) {
                BarWindow.onClosed(
                    "BTCUSDT",
                    MarketHistoryCore.BarRow(
                        "BTCUSDT", "price", "5m", base + i * 300_000L,
                        100.0, 101.0, 99.0, 100.0
                    )
                )
            }
            BarWindow.onClosed(
                "BTCUSDT",
                MarketHistoryCore.BarRow(
                    "BTCUSDT", "price", "5m", base + 20 * 300_000L,
                    100.0, 110.0, 100.0, 110.0
                )
            )

            val engine = RuleEngine()
            val r = rule()
            val tick = Ticker(
                symbol = "BTCUSDT", price = 110.0, changePercent = 0.0,
                high = 110.0, low = 99.0, quoteVolume = 0.0, ts = base + 20 * 300_000L
            )
            assertEquals("柱子收盘突破应经引擎触发", 1, engine.onTicker(tick, listOf(r)).size)

            // 手动恢复装填，验证「同一根柱不再判」确实是 lastBarTs 挡住的，
            // 而不是 armed 顺带挡住的
            r.armed = true
            assertEquals("同一根柱不能重复触发", 0, engine.onTicker(tick.copy(), listOf(r)).size)
        } finally {
            BarWindow.clear()
        }
    }

    @Test
    fun `通道拉到上限 2016 根也能判定`() {
        // 判定要的是「前 N 根 + 刚收盘那根」= N+1 根。环只留 N 根时，
        // 用户把通道设成界面允许的最大值，规则会永远取不到数据、永远不响。
        BarWindow.clear()
        val base = 1_700_000_000_000L / 300_000L * 300_000L
        val n = RuleSpec.MAX_BARS
        try {
            for (i in 0 until n) {
                BarWindow.onClosed(
                    "ETHUSDT",
                    MarketHistoryCore.BarRow(
                        "ETHUSDT", "price", "5m", base + i * 300_000L,
                        100.0, 101.0, 99.0, 100.0
                    )
                )
            }
            BarWindow.onClosed(
                "ETHUSDT",
                MarketHistoryCore.BarRow(
                    "ETHUSDT", "price", "5m", base + n * 300_000L,
                    100.0, 110.0, 100.0, 110.0
                )
            )
            assertNotNull("环必须装得下 N+1 根", BarWindow.recent("ETHUSDT", n + 1))

            val r = AlertRule(
                id = "dmax", symbol = "ETHUSDT", type = RuleType.DONCHIAN,
                threshold = 0.0, windowSec = n * RuleSpec.BAR_SEC, dir = 1
            )
            val tick = Ticker(
                "ETHUSDT", 110.0, 0.0, 110.0, 99.0, 0.0, base + n * 300_000L
            )
            assertEquals("上限通道也应在柱收盘时触发", 1, RuleEngine().onTicker(tick, listOf(r)).size)
        } finally {
            BarWindow.clear()
        }
    }

    @Test
    fun `附加条件没满足时不消耗这根柱，条件到位后补报`() {
        BarWindow.clear()
        val base = 1_700_000_000_000L / 300_000L * 300_000L
        try {
            for (i in 0 until 20) {
                BarWindow.onClosed(
                    "BTCUSDT",
                    MarketHistoryCore.BarRow(
                        "BTCUSDT", "price", "5m", base + i * 300_000L,
                        100.0, 101.0, 99.0, 100.0
                    )
                )
            }
            BarWindow.onClosed(
                "BTCUSDT",
                MarketHistoryCore.BarRow(
                    "BTCUSDT", "price", "5m", base + 20 * 300_000L,
                    100.0, 110.0, 100.0, 110.0
                )
            )

            val r = AlertRule(
                id = "dx", symbol = "BTCUSDT", type = RuleType.DONCHIAN,
                threshold = 0.0, windowSec = 20 * RuleSpec.BAR_SEC, dir = 1,
                extra = ExtraCond.PRICE_ABOVE, extraValue = 999.0
            )
            val tick = Ticker(
                "BTCUSDT", 110.0, 0.0, 110.0, 99.0, 0.0, base + 20 * 300_000L
            )
            val engine = RuleEngine()
            assertEquals("附加条件不满足时不该推", 0, engine.onTicker(tick, listOf(r)).size)
            assertEquals("被挡下的突破不能记账", 0L, r.lastBarTs)

            r.extra = ExtraCond.NONE
            assertEquals(
                "同一根柱在条件满足后要能补报",
                1, engine.onTicker(tick.copy(), listOf(r)).size
            )
            assertEquals(base + 20 * 300_000L, r.lastBarTs)
        } finally {
            BarWindow.clear()
        }
    }
}
