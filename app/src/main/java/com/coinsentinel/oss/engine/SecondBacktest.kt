package com.coinsentinel.oss.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 秒级急变回测。
 *
 * 与线上 `tools/shock_trader/engine.py` 的撮合口径保持一致：
 *
 *  - 每根 1 秒 K 线只取**收盘价**做一次判断（线上是 1 秒轮询最新价，等价）；
 *    不读 high/low 去猜盘中先后顺序，否则同一根 K 线里止损和止盈谁先触发说不清，
 *    容易把结果做得好看。
 *  - 参考价 = 当前时间往前 [Params.windowSec] 秒之前的那一秒收盘价。
 *  - 触发后按 [Params.mode] 开反向（反转）或同向（顺势）仓位，仓位名义 =
 *    权益 × 保证金比例 × 杠杆，开仓价、平仓价都按 [Params.slippageBps] 计滑点。
 *  - 开仓手续费从现金扣除；平仓盈亏 = 毛利 − 平仓手续费，净盈亏再减开仓手续费。
 *  - 止损/止盈都按**触发时的收盘价**成交（跳空时不会假装能在 stopPx 成交）。
 *  - 回撤止盈先更新持仓期间最有利价，再判断回撤；止损优先于回撤。
 *  - 平仓后进入 [Params.cooldownSec] 冷却，冷却期内不再开仓。
 *
 * 该对象是纯函数（不碰 Android / 文件 / 网络），可直接单测，也可被页面后台线程调用。
 */
object SecondBacktest {

    enum class Mode(val label: String) { REVERSAL("反转"), MOMENTUM("顺势") }

    enum class ExitMode(val label: String) { FIXED("固定止盈"), TRAIL("回撤止盈") }

    /** 只做某一方向的信号：全部 / 只做急涨 / 只做急跌。 */
    enum class Direction(val label: String) { BOTH("全部"), UP("只做急涨"), DOWN("只做急跌") }

    /** 一根 1 秒 K 线。t 为毫秒时间戳。 */
    data class Bar(
        val t: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double = 0.0
    )

    data class Params(
        val windowSec: Int = 60,
        val triggerPct: Double = 0.005,
        val mode: Mode = Mode.REVERSAL,
        val exitMode: ExitMode = ExitMode.FIXED,
        val direction: Direction = Direction.BOTH,
        val stopLossPct: Double = 0.01,
        val takeProfitPct: Double = 0.02,
        val trailActivationPct: Double = 0.01,
        val trailRetracePct: Double = 0.005,
        val maxHoldingSec: Int = 900,
        val cooldownSec: Int = 600,
        val initialBalance: Double = 10_000.0,
        val marginFraction: Double = 0.10,
        val leverage: Double = 5.0,
        val feeRate: Double = 0.0005,
        val slippageBps: Double = 2.0
    ) {
        /** 返回中文错误提示；null 表示参数合法。页面直接展示这句话。 */
        fun validate(): String? = when {
            windowSec < 1 -> "窗口至少 1 秒"
            windowSec > 86_400 -> "窗口不能超过 24 小时"
            triggerPct <= 0.0 || triggerPct > 0.20 -> "触发幅度需在 0–20% 之间"
            stopLossPct <= 0.0 || stopLossPct > 0.50 -> "止损需在 0–50% 之间"
            takeProfitPct <= 0.0 || takeProfitPct > 1.00 -> "止盈需在 0–100% 之间"
            trailActivationPct <= 0.0 || trailActivationPct > 0.10 -> "回撤激活需在 0–10% 之间"
            trailRetracePct <= 0.0 || trailRetracePct >= trailActivationPct ->
                "回撤比例需大于 0 且小于激活比例"
            maxHoldingSec < 1 -> "最大持仓至少 1 秒"
            maxHoldingSec > 86_400 -> "最大持仓不能超过 24 小时"
            cooldownSec < 0 -> "冷却时间不能为负"
            cooldownSec > 86_400 -> "冷却时间不能超过 24 小时"
            initialBalance <= 0.0 -> "初始资金必须大于 0"
            marginFraction <= 0.0 || marginFraction > 1.0 -> "保证金比例需在 0–100% 之间"
            leverage < 1.0 || leverage > 100.0 -> "杠杆需在 1–100 倍之间"
            feeRate < 0.0 || feeRate > 0.01 -> "手续费率需在 0–1% 之间"
            slippageBps < 0.0 || slippageBps > 100.0 -> "滑点需在 0–100 bps 之间"
            else -> null
        }
    }

    data class Trade(
        val entryTs: Long,
        val exitTs: Long,
        val side: String,
        val entryPx: Double,
        val exitPx: Double,
        val qty: Double,
        val notional: Double,
        val margin: Double,
        val leverage: Double,
        val changePct: Double,
        val gross: Double,
        val feeEntry: Double,
        val feeExit: Double,
        /** 净盈亏：毛利 − 平仓手续费 − 开仓手续费（与线上 ledger 同口径）。 */
        val pnl: Double,
        val reason: String
    ) {
        val holdSec: Int get() = ((exitTs - entryTs) / 1000L).toInt()
        val returnOnMarginPct: Double get() = if (margin > 0) pnl / margin * 100.0 else 0.0
    }

    data class Stats(
        val bars: Int,
        val fromTs: Long,
        val toTs: Long,
        val spanSec: Int,
        val maxGapSec: Int,
        val trades: Int,
        val wins: Int,
        val losses: Int,
        val winRate: Double,
        val netPnl: Double,
        val totalReturnPct: Double,
        val profitFactor: Double,
        val maxDrawdownPct: Double,
        val avgHoldSec: Double,
        val maxHoldSec: Int,
        /** 触发条件成立的「段」数（同一段连续满足只算一次）。 */
        val signals: Int,
        /** 其中因为冷却被拦下的段数。 */
        val blocked: Int,
        val forceClosed: Boolean
    )

    data class Result(
        val params: Params,
        val trades: List<Trade>,
        /** 每根 K 线收盘后的账户权益，用于画曲线；长度与 bars 一致。 */
        val equity: List<Double>,
        val stats: Stats
    )

    private class OpenPos(
        val side: Int, // 1 = LONG, -1 = SHORT
        val entryTs: Long,
        val entryPx: Double,
        val qty: Double,
        val notional: Double,
        val margin: Double,
        val feeEntry: Double,
        val stopPx: Double,
        val takePx: Double,
        val changePct: Double,
        var extremePx: Double
    )

    fun run(input: List<Bar>, params: Params): Result {
        val bars = input
            .asSequence()
            .filter { it.t > 0L && it.close.isFinite() && it.close > 0.0 }
            .sortedBy { it.t }
            .toList()

        if (bars.size < 3 || params.validate() != null) {
            return Result(params, emptyList(), emptyList(), emptyStats(bars))
        }

        val slip = params.slippageBps / 10_000.0
        var cash = params.initialBalance
        var pos: OpenPos? = null
        var cooldownUntil = 0L

        val trades = ArrayList<Trade>()
        val equity = ArrayList<Double>(bars.size)
        var signals = 0
        var blocked = 0
        var inSignal = false
        var acted = false
        var blockedCounted = false
        var forced = false

        var peakEquity = cash
        var maxDrawdown = 0.0

        // 参考价指针：满足 bars[j].t <= bars[i].t - windowMs 的最后一根。
        var ref = 0
        val windowMs = params.windowSec * 1000L

        for (i in bars.indices) {
            val b = bars[i]

            // ---------- 1. 先处理已有持仓（与线上 step() 相同：持仓时不再开新仓） ----------
            var closedThisBar = false
            val p = pos
            if (p != null) {
                if (p.side == 1) {
                    p.extremePx = max(p.extremePx, b.close)
                } else {
                    p.extremePx = min(p.extremePx, b.close)
                }

                var reason: String? = null
                if (p.side == 1) {
                    if (b.close <= p.stopPx) {
                        reason = "STOP"
                    } else if (params.exitMode == ExitMode.FIXED && b.close >= p.takePx) {
                        reason = "TAKE"
                    } else if (params.exitMode == ExitMode.TRAIL) {
                        val profit = (p.extremePx - p.entryPx) / p.entryPx
                        val retrace = (p.extremePx - b.close) / p.extremePx
                        if (profit >= params.trailActivationPct && retrace >= params.trailRetracePct) {
                            reason = "TRAIL"
                        }
                    }
                } else {
                    if (b.close >= p.stopPx) {
                        reason = "STOP"
                    } else if (params.exitMode == ExitMode.FIXED && b.close <= p.takePx) {
                        reason = "TAKE"
                    } else if (params.exitMode == ExitMode.TRAIL) {
                        val profit = (p.entryPx - p.extremePx) / p.entryPx
                        val retrace = (b.close - p.extremePx) / p.extremePx
                        if (profit >= params.trailActivationPct && retrace >= params.trailRetracePct) {
                            reason = "TRAIL"
                        }
                    }
                }
                if (reason == null && b.t - p.entryTs >= params.maxHoldingSec * 1000L) {
                    reason = "TIMEOUT"
                }

                if (reason != null) {
                    val exitPx = if (p.side == 1) b.close * (1 - slip) else b.close * (1 + slip)
                    val gross = if (p.side == 1) {
                        (exitPx - p.entryPx) * p.qty
                    } else {
                        (p.entryPx - exitPx) * p.qty
                    }
                    val feeExit = p.notional * params.feeRate
                    val pnl = gross - feeExit - p.feeEntry
                    cash += gross - feeExit
                    trades.add(
                        Trade(
                            entryTs = p.entryTs, exitTs = b.t,
                            side = if (p.side == 1) "LONG" else "SHORT",
                            entryPx = p.entryPx, exitPx = exitPx, qty = p.qty,
                            notional = p.notional, margin = p.margin,
                            leverage = params.leverage, changePct = p.changePct,
                            gross = gross, feeEntry = p.feeEntry, feeExit = feeExit,
                            pnl = pnl, reason = reason
                        )
                    )
                    cooldownUntil = b.t + params.cooldownSec * 1000L
                    pos = null
                    closedThisBar = true
                    inSignal = false
                }
            }

            // ---------- 2. 空仓时判断是否开仓（本根刚平仓则等下一根，与线上一致） ----------
            if (!closedThisBar && pos == null) {
                while (ref + 1 < i && bars[ref + 1].t <= b.t - windowMs) ref++

                val refBar = bars[ref]
                // 参考价必须真的落在窗口之外再判断，且不能太旧（2 倍窗口内，否则视为数据断档）。
                // 旧写法只判了「不太旧」：数据刚开始不满一个窗口时 ref 还停在 bars[0]，
                // 等于拿不到 60 秒的窗口去比，前 60 秒会冒出线上根本不会有的信号
                // （线上 `_reference_price` 这时返回 None，干脆不判断）。
                val refFresh = refBar.t <= b.t - windowMs && refBar.t >= b.t - windowMs * 2
                if (refFresh) {
                    val change = (b.close - refBar.close) / refBar.close
                    val dirOk = when (params.direction) {
                        Direction.BOTH -> true
                        Direction.UP -> change > 0
                        Direction.DOWN -> change < 0
                    }
                    val hit = dirOk && abs(change) >= params.triggerPct
                    if (hit) {
                        if (!inSignal) {
                            signals++
                            inSignal = true
                            acted = false
                            blockedCounted = false
                        }
                        // 冷却期内的同一段信号不重复计数；冷却一结束、价格仍在阈值外时，
                        // 线上会在那一秒立刻开仓，这里必须同样补开，否则会漏掉真实交易。
                        if (!acted && b.t < cooldownUntil) {
                            if (!blockedCounted) {
                                blocked++
                                blockedCounted = true
                            }
                        } else if (!acted) {
                            val side = when (params.mode) {
                                Mode.REVERSAL -> if (change > 0) -1 else 1
                                Mode.MOMENTUM -> if (change > 0) 1 else -1
                            }
                            val equityNow = cash
                            val margin = equityNow * params.marginFraction
                            val notional = margin * params.leverage
                            if (margin > 0.0 && notional > 0.0) {
                                val entry = if (side == 1) b.close * (1 + slip) else b.close * (1 - slip)
                                val qty = notional / entry
                                val fee = notional * params.feeRate
                                cash -= fee
                                pos = OpenPos(
                                    side = side,
                                    entryTs = b.t,
                                    entryPx = entry,
                                    qty = qty,
                                    notional = notional,
                                    margin = margin,
                                    feeEntry = fee,
                                    stopPx = if (side == 1) entry * (1 - params.stopLossPct)
                                    else entry * (1 + params.stopLossPct),
                                    takePx = if (side == 1) entry * (1 + params.takeProfitPct)
                                    else entry * (1 - params.takeProfitPct),
                                    changePct = change,
                                    extremePx = entry
                                )
                                acted = true
                            }
                        }
                    } else {
                        inSignal = false
                        acted = false
                        blockedCounted = false
                    }
                } else {
                    inSignal = false
                }
            }

            // ---------- 3. 记权益 ----------
            val eq = cash + (pos?.let {
                val sign = if (it.side == 1) 1.0 else -1.0
                sign * it.qty * (b.close - it.entryPx)
            } ?: 0.0)
            equity.add(eq)
            if (eq > peakEquity) peakEquity = eq
            if (peakEquity > 0.0) {
                val dd = (peakEquity - eq) / peakEquity * 100.0
                if (dd > maxDrawdown) maxDrawdown = dd
            }
        }

        // 数据末尾仍持仓：按最后收盘价强制平仓，避免把浮盈当已实现收益。
        val last = bars.last()
        pos?.let { p ->
            val exitPx = if (p.side == 1) last.close * (1 - slip) else last.close * (1 + slip)
            val gross = if (p.side == 1) {
                (exitPx - p.entryPx) * p.qty
            } else {
                (p.entryPx - exitPx) * p.qty
            }
            val feeExit = p.notional * params.feeRate
            val pnl = gross - feeExit - p.feeEntry
            cash += gross - feeExit
            trades.add(
                Trade(
                    entryTs = p.entryTs, exitTs = last.t,
                    side = if (p.side == 1) "LONG" else "SHORT",
                    entryPx = p.entryPx, exitPx = exitPx, qty = p.qty,
                    notional = p.notional, margin = p.margin,
                    leverage = params.leverage, changePct = p.changePct,
                    gross = gross, feeEntry = p.feeEntry, feeExit = feeExit,
                    pnl = pnl, reason = "END"
                )
            )
            pos = null
            forced = true
            if (equity.isNotEmpty()) equity[equity.size - 1] = cash
        }

        val wins = trades.count { it.pnl > 0.0 }
        val losses = trades.count { it.pnl < 0.0 }
        val grossProfit = trades.filter { it.pnl > 0.0 }.sumOf { it.pnl }
        val grossLoss = -trades.filter { it.pnl < 0.0 }.sumOf { it.pnl }
        val net = trades.sumOf { it.pnl }
        val avgHold = if (trades.isEmpty()) 0.0 else trades.sumOf { (it.exitTs - it.entryTs).toDouble() } /
            trades.size / 1000.0
        val maxHold = trades.maxOfOrNull { ((it.exitTs - it.entryTs) / 1000L).toInt() } ?: 0
        var maxGap = 0
        for (i in 1 until bars.size) {
            val gap = ((bars[i].t - bars[i - 1].t) / 1000L).toInt()
            if (gap > maxGap) maxGap = gap
        }

        val stats = Stats(
            bars = bars.size,
            fromTs = bars.first().t,
            toTs = bars.last().t,
            spanSec = ((bars.last().t - bars.first().t) / 1000L).toInt(),
            maxGapSec = maxGap,
            trades = trades.size,
            wins = wins,
            losses = losses,
            winRate = if (trades.isEmpty()) 0.0 else wins.toDouble() / trades.size * 100.0,
            netPnl = net,
            totalReturnPct = net / params.initialBalance * 100.0,
            profitFactor = when {
                grossLoss > 0.0 -> grossProfit / grossLoss
                grossProfit > 0.0 -> Double.POSITIVE_INFINITY
                else -> 0.0
            },
            maxDrawdownPct = maxDrawdown,
            avgHoldSec = avgHold,
            maxHoldSec = maxHold,
            signals = signals,
            blocked = blocked,
            forceClosed = forced
        )
        return Result(params, trades, equity, stats)
    }

    private fun emptyStats(bars: List<Bar>): Stats = Stats(
        bars = bars.size,
        fromTs = bars.firstOrNull()?.t ?: 0L,
        toTs = bars.lastOrNull()?.t ?: 0L,
        spanSec = if (bars.size >= 2) ((bars.last().t - bars.first().t) / 1000L).toInt() else 0,
        maxGapSec = 0,
        trades = 0, wins = 0, losses = 0, winRate = 0.0,
        netPnl = 0.0, totalReturnPct = 0.0, profitFactor = 0.0,
        maxDrawdownPct = 0.0, avgHoldSec = 0.0, maxHoldSec = 0,
        signals = 0, blocked = 0, forceClosed = false
    )
}
