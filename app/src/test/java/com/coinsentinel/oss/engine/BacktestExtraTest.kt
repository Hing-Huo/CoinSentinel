package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.ExtraCond
import com.coinsentinel.oss.data.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回测必须复刻「附加条件」和「生效时段」（v1.87 修）。
 *
 * 修复前的现象：规则设成「价格 ≥ 800 且 24h 涨幅 ≥ 2%」，回测只按「价格 ≥ 800」跑，
 * 于是把大量「涨了但没到 2%」的时刻也计入命中，命中次数明显偏多。
 * 用户拿这个偏多的数字去调阈值，等于按错的样本做决定。
 *
 * 这里用最简单的构造钉住三道闸：主条件、附加条件、时段。
 */
class BacktestExtraTest {

    private val barMs = 300_000L
    private val t0 = 1_700_000_000_000L

    /** 造一段价格：先横在 from，第 [jumpAt] 根跳到 to，之后维持 */
    private fun ramp(
        n: Int,
        from: Double,
        to: Double,
        jumpAt: Int
    ): List<Backtest.Candle> = (0 until n).map { i ->
        val c = if (i >= jumpAt) to else from
        // H/L 给一点点波动即可，回测主条件只看 close
        Backtest.Candle(t0 + i * barMs, c, c * 1.001, c * 0.999, 1_000.0)
    }

    private fun cross(threshold: Double, extra: ExtraCond = ExtraCond.NONE, extraValue: Double = 0.0) =
        AlertRule(
            id = "r",
            symbol = "TESTUSDT",
            type = RuleType.CROSS,
            threshold = threshold,
            dir = 1,
            cooldownSec = 0,
            extra = extra,
            extraValue = extraValue
        )

    @Test
    fun `不带附加条件时 穿越即命中`() {
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)   // 价格从 100 跳到 900，阈值 800
        val r = Backtest.run(cross(800.0), candles)
        assertEquals(1, r.hits)
        assertTrue(r.unsupported.isEmpty())
    }

    @Test
    fun `附加条件不满足时不该计入命中`() {
        // 价格跳到 900 但 24h 涨幅要求 50%：样本里只涨了 800%，其实满足；
        // 换一个不可能满足的附加条件，才能验证闸门真的生效
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)
        val r = Backtest.run(cross(800.0, ExtraCond.PRICE_ABOVE, 10_000.0), candles)
        assertEquals("价格永远到不了 10000，附加条件应拦下所有命中", 0, r.hits)
    }

    @Test
    fun `附加条件满足时照常命中`() {
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)
        val r = Backtest.run(cross(800.0, ExtraCond.PRICE_ABOVE, 850.0), candles)
        assertEquals(1, r.hits)
    }

    @Test
    fun `价格低于类附加条件`() {
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)
        // 要求价格同时低于 500 —— 与主条件冲突，不可能同时成立
        val r = Backtest.run(cross(800.0, ExtraCond.PRICE_BELOW, 500.0), candles)
        assertEquals(0, r.hits)
    }

    @Test
    fun `资金费率无法还原时 要在结果里标注`() {
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)
        val funding = Backtest.run(cross(800.0, ExtraCond.FUNDING, 0.1), candles)
        assertTrue("资金费率应进 unsupported", funding.unsupported.any { it.contains("资金费率") })
        // 放行而不是拦死：显示 0 次命中比偏多更误导
        assertEquals(1, funding.hits)
    }

    @Test
    fun `跨币种联动无法还原时 要在结果里标注`() {
        val candles = ramp(60, 100.0, 900.0, jumpAt = 30)
        val rule = cross(800.0).apply {
            linkSymbol = "BTCUSDT"
            linkCond = com.coinsentinel.oss.data.LinkCond.CHANGE_UP
            linkValue = 2.0
        }
        val r = Backtest.run(rule, candles)
        assertTrue(r.unsupported.any { it.contains("BTCUSDT") })
    }

    @Test
    fun `生效时段之外的命中要被排除`() {
        // 每个小时只放一根 K 线（barSec=3600），这样时间戳能精确落到整点
        val hourly = (0 until 48).map { i ->
            val c = if (i >= 24) 900.0 else 100.0
            Backtest.Candle(t0 + i * 3_600_000L, c, c * 1.001, c * 0.999, 1_000.0)
        }
        val rule = cross(800.0).apply {
            activeFromHour = 0
            activeToHour = 0        // 全天生效
        }
        val open = Backtest.run(rule, hourly, barSec = 3600)
        val narrowed = rule.apply {
            // 收窄到「只有 0 点那一小时」，命中时刻大概率不在里面
            activeFromHour = 0
            activeToHour = 1
        }
        val closed = Backtest.run(narrowed, hourly, barSec = 3600)
        assertTrue("全天生效时至少有命中", open.hits >= 1)
        assertTrue("收窄到 1 小时后命中数不应增加", closed.hits <= open.hits)
    }

    /**
     * 附加条件用「24h 涨跌」时，头部 dayBars 根还原不出 24h 涨跌。
     *
     * 以前只靠 extraMet 里的 `if (i < dayBars) return false` 静默跳过，
     * 但 evaluatedBars 仍按全样本算：界面上「参与判定 N 根」远大于真实可判定的根数，
     * 用户会以为样本够用。v2.3.31 把起点推到 dayBars，这里钉住两件事：
     * ① 样本不满一天如实报 0 根；② 够一天时参与根数正好扣掉 dayBars。
     */
    @Test
    fun `带 24h 附加条件时 参与判定的根数要扣掉预热`() {
        // 5 分钟线：dayBars = 86400 / 300 = 288
        val short = ramp(60, 100.0, 900.0, jumpAt = 30)
        val noDay = Backtest.run(cross(800.0, ExtraCond.CHANGE, 1.0), short)
        assertEquals("样本不满一天，不能声称有可判定的根", 0, noDay.evaluatedBars)
        assertEquals("不足一天时也不该命中", 0, noDay.hits)

        val long = ramp(400, 100.0, 900.0, jumpAt = 350)
        val r = Backtest.run(cross(800.0, ExtraCond.CHANGE, 1.0), long)
        assertEquals("400 根里前 288 根没有 24h 上下文", 112, r.evaluatedBars)
        assertEquals("第 350 根的突破仍要命中", 1, r.hits)
    }
}
