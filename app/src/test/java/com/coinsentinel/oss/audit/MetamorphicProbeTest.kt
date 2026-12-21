package com.coinsentinel.oss.audit

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.engine.Backtest
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 变形关系探针（metamorphic testing）。
 *
 * 方法来源：SetDroid (ICSE'21) / GUIMut 的 metamorphic relation 思路，
 * 以及 property-based testing 分类学里的 metamorphic 一类——
 * **当「正确答案」说不出来时，改一个输入、断言输出按已知方向变化**。
 *
 * 这里用的是「更严格的条件不可能命中更多次」这条关系：
 * - CROSS 阈值提高 → 上穿次数不该变多
 * - WICK_SPIKE 影线阈值提高 → 命中不该变多
 * - 生效时段收窄成子集 → 命中不该变多
 *
 * 之所以值得测：这三条在**无状态**判定下显然成立，但引擎带 armed / cooldown /
 * 回退重装填这些状态，一旦某个状态机的转移写得不对称，
 * 「阈值调高反而更吵」就会出现——而这正是用户最不能接受的那种行为
 * （v1.94 修的穿越抖动就是这个家族）。
 */
class MetamorphicProbeTest {

    /** 确定性随机游走：带趋势段 + 震荡段，覆盖两种市场状态。 */
    private fun series(n: Int, seed: Long, start: Double = 100.0): List<Backtest.Candle> {
        var s = seed
        fun rnd(): Double {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 11).toDouble() / (1L shl 53).toDouble())
        }
        val out = ArrayList<Backtest.Candle>(n)
        var p = start
        var vol = 0.004
        for (i in 0 until n) {
            // 每 300 根换一次波动率与漂移，制造不同的行情段落
            if (i % 300 == 0) {
                vol = 0.002 + rnd() * 0.010
            }
            val drift = if ((i / 300) % 2 == 0) 0.00012 else -0.00008
            val r = drift + (rnd() - 0.5) * 2.0 * vol
            val open = p
            p *= (1.0 + r)
            val hi = maxOf(open, p) * (1.0 + rnd() * vol * 0.6)
            val lo = minOf(open, p) * (1.0 - rnd() * vol * 0.6)
            out.add(
                Backtest.Candle(
                    t = i * 7_200_000L,
                    close = p,
                    high = hi,
                    low = lo,
                    qv = 1_000_000.0 * (1.0 + rnd())
                )
            )
        }
        return out
    }

    private class Report(val name: String) {
        val bad = ArrayList<String>()
        fun fail(m: String) {
            if (bad.size < 5) bad.add(m)
        }
        fun check() = assertTrue("$name 失败：$bad", bad.isEmpty())
    }

    /**
     * M1 曾经写成「阈值越高命中越少」，实测**不成立也不算 bug**：
     * 阈值越靠近价格中位，价格来回穿越得越频繁，命中数本来就会变多。
     * 跨次数不是阈值的单调函数——这条关系不能当 oracle（记为方法教训）。
     *
     * 换成两条真正成立的关系：
     *  ① **尺度不变性**：价格与阈值同时乘同一个常数，命中数必须完全一致。
     *     它能抓「相对量与绝对量混用」这类错（v1.94 的 CROSS_REARM_PCT 就是相对量，
     *     一旦有人改成固定金额，这条会立刻红）。
     *  ② **越界归零**：阈值高于全段最高价时，上穿不可能发生，命中必须为 0。
     */
    @Test
    fun `M1 CROSS 尺度不变性与越界归零`() {
        val r = Report("CROSS 尺度不变性")
        for (seed in longArrayOf(11L, 22L, 33L, 44L)) {
            val base = series(2000, seed)
            val thr = base.map { it.close }.sorted()[base.size / 3]

            fun runWith(scale: Double): Int {
                val scaled = base.map {
                    Backtest.Candle(
                        t = it.t,
                        close = it.close * scale,
                        high = it.high * scale,
                        low = it.low * scale,
                        qv = it.qv
                    )
                }
                val rule = AlertRule(
                    id = "m1", symbol = "S", type = RuleType.CROSS,
                    threshold = thr * scale, dir = 1, cooldownSec = 30
                )
                return Backtest.run(rule, scaled, horizonBars = 3, barSec = 7200).hits
            }

            val ref = runWith(1.0)
            for (k in doubleArrayOf(0.01, 0.5, 100.0, 65_000.0)) {
                val got = runWith(k)
                if (got != ref) {
                    r.fail("seed=$seed 缩放 ×$k 后命中从 $ref 变成 $got（尺度不变性被破坏）")
                }
            }
            // 越界归零
            val maxHigh = base.maxOf { it.high }
            val above = AlertRule(
                id = "m1z", symbol = "S", type = RuleType.CROSS,
                threshold = maxHigh * 1.10, dir = 1, cooldownSec = 30
            )
            val z = Backtest.run(above, base, horizonBars = 3, barSec = 7200).hits
            if (z != 0) r.fail("seed=$seed 阈值高于全段最高价仍有 $z 次命中")
        }
        r.check()
    }

    @Test
    fun `M2 WICK_SPIKE 影线阈值越高，命中次数不该增加`() {
        val r = Report("WICK_SPIKE 阈值单调性")
        val candles = series(2400, 777L)
        val hits = ArrayList<Pair<Double, Int>>()
        for (thr in doubleArrayOf(0.3, 0.5, 1.0, 2.0, 4.0)) {
            val rule = AlertRule(
                id = "m2", symbol = "S", type = RuleType.WICK_SPIKE,
                threshold = thr, cooldownSec = 30
            )
            hits.add(thr to Backtest.run(rule, candles, horizonBars = 3, barSec = 7200).hits)
        }
        for (i in 1 until hits.size) {
            if (hits[i].second > hits[i - 1].second) {
                r.fail("阈值 ${hits[i].first}% 命中 ${hits[i].second} 次，多于 ${hits[i - 1].first}% 的 ${hits[i - 1].second} 次")
            }
        }
        println("  M2 结果：$hits")
        r.check()
    }

    @Test
    fun `M3 生效时段收窄成子集，命中不该增加`() {
        val r = Report("生效时段子集单调性")
        val candles = series(2400, 909L)
        // 全天的命中
        val allDay = AlertRule(
            id = "m3", symbol = "S", type = RuleType.CROSS,
            threshold = candles.map { it.close }.sorted()[candles.size / 2],
            dir = 1, cooldownSec = 30, activeFromHour = 0, activeToHour = 0
        )
        val base = Backtest.run(allDay, candles, horizonBars = 3, barSec = 7200).hits
        // 只留 8:00-12:00（是全天时段的子集）
        val narrow = allDay.copy(id = "m3b", activeFromHour = 8, activeToHour = 12)
        val sub = Backtest.run(narrow, candles, horizonBars = 3, barSec = 7200).hits
        println("  M3 全天 $base 次 → 8-12 点 $sub 次")
        if (sub > base) r.fail("收窄时段后命中变多：$base → $sub")
        r.check()
    }

    @Test
    fun `M4 回测不应受 armed 初值影响方向（结果可复现）`() {
        val r = Report("同一输入重复回测结果一致")
        val candles = series(1500, 123L)
        val rule = AlertRule(
            id = "m4", symbol = "S", type = RuleType.CROSS,
            threshold = candles.map { it.close }.sorted()[candles.size / 3],
            dir = 1, cooldownSec = 60
        )
        val a = Backtest.run(rule, candles, horizonBars = 3, barSec = 7200).hits
        val b = Backtest.run(rule, candles, horizonBars = 3, barSec = 7200).hits
        println("  M4 两次运行：$a / $b")
        if (a != b) r.fail("同一输入两次回测命中数不同：$a vs $b（说明回测污染了规则状态）")
        if (abs(a - b) != 0) r.fail("不一致")
        r.check()
    }
}
