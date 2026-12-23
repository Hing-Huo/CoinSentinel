package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 秒级急变回测的回归用例。
 *
 * 这些用例锁定的是「与线上 ShockEngine 同口径」的撮合规则：
 * 单持仓、止损/止盈/回撤/超时优先级、平仓后冷却、手续费与滑点方向。
 */
class SecondBacktestTest {

    private val base = 1_700_000_000_000L

    private fun bars(closes: List<Double>): List<SecondBacktest.Bar> = closes.mapIndexed { i, c ->
        SecondBacktest.Bar(
            t = base + i * 1000L,
            open = c,
            high = c * 1.001,
            low = c * 0.999,
            close = c,
            volume = 1.0
        )
    }

    private fun params(
        mode: SecondBacktest.Mode = SecondBacktest.Mode.REVERSAL,
        exitMode: SecondBacktest.ExitMode = SecondBacktest.ExitMode.FIXED,
        direction: SecondBacktest.Direction = SecondBacktest.Direction.BOTH,
        trigger: Double = 0.04,
        stop: Double = 0.01,
        take: Double = 0.02,
        trailAct: Double = 0.01,
        trailRet: Double = 0.005,
        hold: Int = 900,
        cooldown: Int = 600
    ) = SecondBacktest.Params(
        windowSec = 60,
        triggerPct = trigger,
        mode = mode,
        exitMode = exitMode,
        direction = direction,
        stopLossPct = stop,
        takeProfitPct = take,
        trailActivationPct = trailAct,
        trailRetracePct = trailRet,
        maxHoldingSec = hold,
        cooldownSec = cooldown
    )

    private fun crashThen(stable: Double, tail: Double, size: Int = 300): List<Double> {
        val closes = MutableList(size) { 100.0 }
        for (i in 60 until 120) closes[i] = stable
        for (i in 120 until size) closes[i] = tail
        return closes
    }

    @Test
    fun `数据不足时返回空结果`() {
        val r = SecondBacktest.run(bars(listOf(100.0, 101.0)), params())
        assertEquals(0, r.trades.size)
        assertEquals(0, r.stats.trades)
        assertEquals(0.0, r.stats.netPnl, 1e-9)
    }

    @Test
    fun `参数非法时返回空结果`() {
        val bad = params().copy(windowSec = 0)
        val r = SecondBacktest.run(bars(crashThen(95.0, 98.0)), bad)
        assertEquals(0, r.trades.size)
    }

    @Test
    fun `急跌反转做多并止盈`() {
        val r = SecondBacktest.run(bars(crashThen(95.0, 98.0)), params())
        assertEquals(1, r.trades.size)
        val t = r.trades[0]
        assertEquals("LONG", t.side)
        assertEquals("TAKE", t.reason)
        assertTrue("止盈应盈利", t.pnl > 0.0)
        assertEquals(60, t.holdSec)
        assertTrue("净盈亏应小于毛利（含双边手续费）", t.pnl < t.gross)
        assertTrue(t.feeEntry > 0.0)
        assertTrue(t.feeExit > 0.0)
        assertEquals(1, r.stats.wins)
        assertEquals(100.0, r.stats.winRate, 1e-9)
    }

    @Test
    fun `急跌顺势做空并止盈`() {
        val r = SecondBacktest.run(
            bars(crashThen(95.0, 91.0)),
            params(mode = SecondBacktest.Mode.MOMENTUM)
        )
        assertEquals(1, r.trades.size)
        assertEquals("SHORT", r.trades[0].side)
        assertEquals("TAKE", r.trades[0].reason)
        assertTrue(r.trades[0].pnl > 0.0)
    }

    @Test
    fun `止损按触发秒收盘价成交`() {
        val closes = MutableList(300) { 100.0 }
        for (i in 60 until 61) closes[i] = 95.0
        for (i in 61 until 62) closes[i] = 93.5
        for (i in 62 until 300) closes[i] = 99.0
        val r = SecondBacktest.run(bars(closes), params())
        assertEquals(1, r.trades.size)
        assertEquals("STOP", r.trades[0].reason)
        assertTrue(r.trades[0].pnl < 0.0)
    }

    @Test
    fun `回撤止盈先激活再回落才平仓`() {
        val closes = MutableList(300) { 100.0 }
        for (i in 60 until 120) closes[i] = 95.0
        for (i in 120 until 130) closes[i] = 95.0
        for (i in 130 until 140) closes[i] = 96.2
        for (i in 140 until 300) closes[i] = 95.5
        val r = SecondBacktest.run(
            bars(closes),
            params(exitMode = SecondBacktest.ExitMode.TRAIL, take = 0.50)
        )
        assertEquals(1, r.trades.size)
        assertEquals("TRAIL", r.trades[0].reason)
    }

    @Test
    fun `超时平仓`() {
        val closes = MutableList(300) { 100.0 }
        for (i in 60 until 71) closes[i] = 95.0
        for (i in 71 until 300) closes[i] = 99.0
        val r = SecondBacktest.run(
            bars(closes),
            params(hold = 10, take = 0.50)
        )
        assertEquals(1, r.trades.size)
        assertEquals("TIMEOUT", r.trades[0].reason)
        assertEquals(10, r.trades[0].holdSec)
    }

    @Test
    fun `平仓后冷却期内不再开仓`() {
        val closes = MutableList(300) { 100.0 }
        for (i in 60 until 120) closes[i] = 95.0
        for (i in 120 until 130) closes[i] = 98.0
        for (i in 130 until 300) closes[i] = 102.0
        val r = SecondBacktest.run(bars(closes), params())
        assertEquals(1, r.trades.size)
        assertEquals("TAKE", r.trades[0].reason)
        assertEquals(1, r.stats.blocked)
        assertTrue(r.stats.signals >= 2)
    }

    @Test
    fun `只做急涨时忽略急跌信号`() {
        val r = SecondBacktest.run(
            bars(crashThen(95.0, 98.0)),
            params(direction = SecondBacktest.Direction.UP)
        )
        assertEquals(0, r.trades.size)
        assertEquals(0, r.stats.signals)
    }

    @Test
    fun `数据末尾强制平仓并计入净盈亏`() {
        val closes = MutableList(200) { 100.0 }
        for (i in 60 until 200) closes[i] = 95.0
        val r = SecondBacktest.run(bars(closes), params())
        assertEquals(1, r.trades.size)
        assertEquals("END", r.trades[0].reason)
        assertTrue(r.stats.forceClosed)
        assertEquals(10_000.0 + r.stats.netPnl, r.equity.last(), 1e-6)
    }

    @Test
    fun `参数校验覆盖越界杠杆与手续费`() {
        assertTrue(params().copy(leverage = 0.5).validate() != null)
        assertTrue(params().copy(leverage = 101.0).validate() != null)
        assertTrue(params().copy(feeRate = 0.02).validate() != null)
        assertTrue(params().copy(trailRetracePct = 0.02).validate() != null)
        assertEquals(null, params().validate())
    }
}
