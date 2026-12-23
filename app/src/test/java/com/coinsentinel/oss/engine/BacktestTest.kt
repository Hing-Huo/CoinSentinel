package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 规则回测：穿越语义、命中后表现统计、样本不足的处理 */
class BacktestTest {

    private fun candles(closes: List<Double>): List<Backtest.Candle> =
        closes.mapIndexed { i, c ->
            Backtest.Candle(
                t = 1_700_000_000_000L + i * 300_000L,
                close = c,
                high = c * 1.001,
                low = c * 0.999
            )
        }

    private fun upCross(threshold: Double) = AlertRule(
        id = "b", symbol = "BTCUSDT", type = RuleType.CROSS, threshold = threshold
    )

    private fun downCross(threshold: Double) = AlertRule(
        id = "b", symbol = "BTCUSDT", type = RuleType.CROSS, threshold = threshold, dir = -1
    )

    @Test
    fun `样本不足时直接返回空结果`() {
        val r = Backtest.run(upCross(100.0), candles(listOf(100.0, 101.0, 102.0)))
        assertEquals(0, r.hits)
        assertEquals(0.0, r.winRate, 1e-9)
    }

    @Test
    fun `向上突破按回退重新装填`() {
        // 100 → 99 → 101(穿越) → 103 → 105 → 100(回退) → 99 → 101(再穿越) → 99 → 100
        val cs = candles(listOf(100.0, 99.0, 101.0, 103.0, 105.0, 100.0, 99.0, 101.0, 99.0, 100.0))
        val r = Backtest.run(upCross(100.5), cs, horizonBars = 2)
        assertEquals(2, r.hits)
    }

    @Test
    fun `命中后继续走高才算有效`() {
        val cs = candles(listOf(100.0, 99.0, 101.0, 103.0, 105.0, 100.0, 99.0, 101.0, 99.0, 100.0))
        val r = Backtest.run(upCross(100.5), cs, horizonBars = 2)
        // 101 之后是 105（对）；101 之后是 100（错）
        assertEquals(1, r.good)
        assertEquals(50.0, r.winRate, 0.01)
    }

    @Test
    fun `向下跌破方向相反`() {
        // 100 → 101 → 99(跌破) → 98 → 97 → 101(回抽) → 100 → 98(再跌破) → 96 → 95
        val cs = candles(listOf(100.0, 101.0, 99.0, 98.0, 97.0, 101.0, 100.0, 98.0, 96.0, 95.0))
        val r = Backtest.run(downCross(99.5), cs, horizonBars = 2)
        assertEquals(2, r.hits)
        // 两次跌破之后都继续跌
        assertEquals(2, r.good)
    }

    @Test
    fun `末尾附近的命中不计入统计`() {
        // 最后一根才穿越，之后没有 K 线可判断
        val cs = candles(listOf(100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 120.0))
        val r = Backtest.run(upCross(110.0), cs, horizonBars = 6)
        assertEquals(0, r.hits)
    }

    @Test
    fun `急涨规则按窗口涨跌幅判定`() {
        // 5 分钟一根，窗口 300 秒 = 1 根：第五根从 100 跳到 110
        val cs = candles(listOf(100.0, 100.0, 100.0, 100.0, 110.0, 111.0, 112.0, 112.0, 112.0, 112.0))
        val rule = AlertRule(
            id = "s", symbol = "BTCUSDT", type = RuleType.CHANGE,
            threshold = 5.0, windowSec = 300
        )
        val r = Backtest.run(rule, cs, horizonBars = 2)
        assertTrue("应至少命中一次", r.hits >= 1)
    }

    @Test
    fun `窗口小于K线粒度时仍能命中并标注近似`() {
        // 回归用例：旧实现在 windowSec=60、K 线 300 秒时恒算 0%，回测永远 0 命中。
        val cs = candles(listOf(100.0, 100.0, 100.0, 100.0, 110.0, 111.0, 112.0, 112.0, 112.0, 112.0))
        val rule = AlertRule(
            id = "s", symbol = "BTCUSDT", type = RuleType.CHANGE,
            threshold = 5.0, windowSec = 60
        )
        val r = Backtest.run(rule, cs, horizonBars = 2)
        assertTrue("60 秒窗口不应算出 0 命中", r.hits >= 1)
        assertTrue("窗口比 K 线粒度小，应标注近似", r.windowApproximated)
    }

    @Test
    fun `未命中的规则返回零次`() {
        val cs = candles(listOf(10.0, 11.0, 12.0, 13.0, 14.0, 15.0, 16.0, 17.0, 18.0, 19.0, 20.0))
        val r = Backtest.run(upCross(999.0), cs)
        assertEquals(0, r.hits)
        assertEquals(0, r.good)
    }

    @Test
    fun `样本起点已在阈值上方不算一次穿越`() {
        // 20 根全在 110，阈值 100：这不是「穿越」，是「本来就在上面」。
        // 旧实现把 armed 一律设 true，会在这里虚报一次命中，
        // 让胜率的分母凭空多一个假样本
        val cs = candles(List(20) { 110.0 })
        val r = Backtest.run(upCross(100.0), cs)
        assertEquals("起点已在阈值上方，不该算穿越", 0, r.hits)
    }

    @Test
    fun `真正的穿越仍然计数`() {
        // 前 10 根 95，后 10 根 110：第 10 根正好上穿
        val cs = candles(List(10) { 95.0 } + List(10) { 110.0 })
        val r = Backtest.run(upCross(100.0), cs)
        assertEquals(1, r.hits)
    }

    @Test
    fun `样本不足一天时 24 小时类规则明确返回零样本`() {
        // 10 根 5 分钟 K 线只有 50 分钟，算不出「24 小时高点」
        val cs = candles(List(10) { 100.0 + it })
        val rule = AlertRule(
            id = "n", symbol = "BTCUSDT", type = RuleType.NEAR_EXTREME, threshold = 1.0
        )
        val r = Backtest.run(rule, cs, horizonBars = 2)
        assertEquals("不应给出命中", 0, r.hits)
        assertEquals("必须标成 0 样本，界面据此区分「没数据」和「没触发」", 0, r.evaluatedBars)
    }

    /**
     * 平均收益按「预期方向」折算：对了记正、错了记负。
     *
     * 光看胜率会误导——大量规则都落在 42–51%，只有幅度能分出谁有微弱优势。
     * 这里用同一组数据核对：101→105 赚 3.96%，101→100 亏 0.99%，净 +1.485%。
     */
    @Test
    fun `平均收益按预期方向折算`() {
        val cs = candles(listOf(100.0, 99.0, 101.0, 103.0, 105.0, 100.0, 99.0, 101.0, 99.0, 100.0))
        val r = Backtest.run(upCross(100.5), cs, horizonBars = 2)
        assertEquals(2, r.hits)
        assertEquals(1.485, r.avgMove, 0.01)
    }

    @Test
    fun `没有命中时平均收益为零`() {
        val cs = candles(listOf(100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0, 100.0))
        val r = Backtest.run(upCross(110.0), cs, horizonBars = 2)
        assertEquals(0, r.hits)
        assertEquals(0.0, r.avgMove, 0.0)
    }

    @Test
    fun `全对时平均收益等于平均涨幅`() {
        // 100 → 101(突破) → 103 → 105：单次命中，涨 3.96%
        val cs = candles(listOf(99.0, 99.0, 100.0, 101.0, 103.0, 105.0, 105.0, 105.0, 105.0, 105.0))
        val r = Backtest.run(upCross(100.5), cs, horizonBars = 2)
        assertEquals(1, r.hits)
        assertEquals(1, r.good)
        assertEquals(100.0, r.winRate, 0.01)
        assertEquals(3.96, r.avgMove, 0.01)
    }

    // ---------- 多时间窗 ----------

    /** 100 根 5 分钟 K 线，锯齿走势：每 4 根上穿一次阈值 */
    private fun zigzag(n: Int = 100) = candles((0 until n).map { if (it % 4 < 2) 100.0 else 102.0 })

    @Test
    fun `按 30 分钟 1 小时 6 小时 1 天 3 天分窗统计`() {
        val r = Backtest.run(upCross(101.0), zigzag(), horizonBars = 6)
        assertEquals("五个窗口都要有", 5, r.horizons.size)
        assertEquals(listOf(30, 60, 360, 1_440, 4_320), r.horizons.map { it.minutes })
        // 5 分钟粒度换算：30m=6 根、1h=12 根、6h=72 根、1d=288 根、3d=864 根
        assertEquals(listOf(6, 12, 72, 288, 864), r.horizons.map { it.bars })
    }

    @Test
    fun `窗口越长能算的样本越少`() {
        val r = Backtest.run(upCross(101.0), zigzag(), horizonBars = 6)
        val byMin = r.horizons.associateBy { it.minutes }
        val n30 = byMin.getValue(30).n
        val n60 = byMin.getValue(60).n
        val n6h = byMin.getValue(360).n

        assertTrue("30 分钟窗口样本最多", n30 > 0)
        assertTrue("$n30 vs $n60", n30 >= n60)
        assertTrue("$n60 vs $n6h", n60 >= n6h)
        // 100 根里 1 天需要 288 根后续，根本走不完
        assertEquals("1 天窗口在 100 根样本里应当没有样本", 0, byMin.getValue(1_440).n)
        assertEquals(0, byMin.getValue(4_320).n)
    }

    @Test
    fun `末尾凑不满主窗口的命中不计入`() {
        // 17 根，第 15 根才穿上去，后面只剩 1 根——不足 6 根的观察期。
        // 旧版会把"只有 1 根"当成完整窗口算进去，等于偷偷用了不足的数据
        val closes = MutableList(17) { 100.0 }
        closes[15] = 200.0
        val r = Backtest.run(upCross(150.0), candles(closes), horizonBars = 6)
        assertEquals(0, r.hits)
    }

    @Test
    fun `无方向规则也给原始涨跌幅`() {
        // 放量/插针没有"预期方向"，但用户同样想知道之后价格怎么走
        val rule = AlertRule(
            id = "w", symbol = "BTCUSDT", type = RuleType.WICK_SPIKE,
            threshold = 0.1, windowSec = 60
        )
        val cs = candles((0 until 100).map { 100.0 + it * 0.2 })
        val r = Backtest.run(rule, cs, horizonBars = 6)
        assertTrue("这种数据每根都插针", r.hits > 0)
        assertTrue("原始涨跌幅应当为正（一路上涨）", r.horizons[0].avgRaw > 0.0)
    }

    /**
     * 双向涨跌（dir = 0）在回测里必须**逐次按当次触发方向**评估。
     *
     * 拿一个统一方向去算，会让反方向那次命中永远判错：
     * 涨上去的命中按"之后要跌"判、跌下来的按"之后要涨"判，
     * 胜率直接失真，用户据此调阈值就是错的。
     */
    @Test
    fun `双向涨跌回测按当次方向评估`() {
        val cs = candles(
            listOf(
                100.0, 100.0,
                110.0,   // +10% → 向上命中，之后 112（对）
                112.0, 112.0,
                100.0,   // −10.7% → 向下命中，之后 101（错）
                101.0, 101.0,
                90.0,    // −10.9% → 向下命中，之后 88（对）
                88.0, 88.0, 88.0
            )
        )
        val rule = AlertRule(
            id = "c", symbol = "BTCUSDT", type = RuleType.CHANGE,
            threshold = 8.0, windowSec = 300, dir = 0
        )
        val r = Backtest.run(rule, cs, horizonBars = 1)
        assertEquals("涨跌两边都要算命中", 3, r.hits)
        assertEquals("两次顺着当次方向、一次反着", 2, r.good)
    }

    @Test
    fun `插针回测的冷却至少覆盖一个窗口`() {
        // 线上 WickSpikeStrategy.gapMs = max(cooldown, window)。回测原来只取
        // cooldownSec，30 分钟窗口、5 分钟冷却时会在同一段插针里每根都算一次，
        // 命中数虚高 6 倍，用户会据此把阈值调高到再也不响。
        val cs = (0 until 40).map { i ->
            Backtest.Candle(
                t = 1_700_000_000_000L + i * 300_000L,
                close = 100.5,
                high = 101.0,
                low = 100.0
            )
        }
        val rule = AlertRule(
            id = "w", symbol = "BTCUSDT", type = RuleType.WICK_SPIKE,
            threshold = 0.5, windowSec = 1_800, cooldownSec = 300
        )
        val r = Backtest.run(rule, cs, horizonBars = 1)
        // 40 根里从第 2 根起判，每 6 根才允许一次 → 2,8,14,20,26,32,38 共 7 次
        assertEquals("冷却应按 30 分钟窗口算，而不是 5 分钟", 7, r.hits)
    }
}
