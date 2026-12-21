package com.coinsentinel.engine.strategy

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.BarWindow
import com.coinsentinel.data.RuleType
import com.coinsentinel.engine.Backtest

/**
 * 策略看到的**全部**市场信息。
 *
 * 刻意做成只读接口，而不是把 `RuleEngine` 传进来：策略只能读数据、不能改引擎状态，
 * 否则加一个新策略就可能顺手把 `armed`/历史队列搞乱，排查成本极高。
 *
 * 判定本身是**纯读**的：策略不改 `AlertRule` 的任何字段。像「这根柱已经判过」
 * 这种状态由引擎在真正推送之后落地（见 [Verdict.barTs]），否则会被
 * 冷却/附加条件挡下的那一次也会把状态吃掉。
 */
interface MarketView {
    val price: Double
    val ts: Long
    /** 行情源自带的 24h 涨跌幅（%） */
    val changePercent: Double
    val high24h: Double
    val low24h: Double
    /** 0~1；0 表示数据缺失 */
    val takerBuyRatio: Double

    /** 本地价格队列算的窗口涨跌幅（%）；历史不足返回 0 */
    fun changePct(windowSec: Int): Double

    /** 本地价格队列算的窗口振幅（%）；历史不足返回 0 */
    fun amplitudePct(windowSec: Int): Double

    /** 放量倍数；数据不足返回 0 */
    fun volumeSurgeRatio(windowSec: Int): Double

    /** 最近 [count] 根**已收盘** 5m 柱（升序）；不足返回 null */
    fun barsClosed(count: Int): List<BarWindow.Bar>?
}

/**
 * 一次判定的结果。
 *
 * [hit] 命中；[rearm] 满足「重新装填」条件（引擎只在未装填时采用）。
 * 事件型策略（放量/插针）永远返回 rearm=false，它们只靠冷却限流。
 *
 * [barTs] 这次判定针对的是哪一根**已收盘柱**（0 = 非按柱判定）。
 *
 * 由策略报出来、由引擎在**真正推送后**才记进 `AlertRule.lastBarTs`，
 * 而不是策略在 evaluate 里自己写。这个顺序很关键：
 * 引擎还有冷却、附加条件、联动三道闸，任何一道没过这次命中就作废了。
 * 如果策略提前把柱子标记成「已判过」，下一 tick 会直接跳过，
 * 等持仓量/联动币在 10 秒后满足条件时，这次突破就再也补不回来了。
 */
data class Verdict(val hit: Boolean, val rearm: Boolean = false, val barTs: Long = 0L)

/**
 * 回测里一根 K 线上的判定结果。
 *
 * [up] 是这次命中该按哪个方向评估收益。**无方向策略（放量/插针）忽略它**，
 * 是否算胜率由 [Strategy.directional] 决定，不能拿这里的 false 当成「看跌」。
 */
data class BacktestVerdict(val hit: Boolean, val rearm: Boolean, val up: Boolean)

/**
 * 回测上下文：把 Backtest 的私有工具函数开放给策略，避免每个策略各写一套
 * 「前 N 根最高价」的实现，也避免它们偷偷用不同的口径。
 */
class BacktestFrame(
    val candles: List<Backtest.Candle>,
    val i: Int,
    val rule: AlertRule,
    val barSec: Int,
    val dayBars: Int
) {
    val c: Backtest.Candle get() = candles[i]

    fun barsFor(seconds: Int): Int = Backtest.barsFor(seconds, barSec)

    fun changePctOver(bars: Int): Double = Backtest.changePctOverBars(candles, i, bars)

    fun rollingHigh(bars: Int): Double = Backtest.rollingHigh(candles, i, bars)

    fun rollingLow(bars: Int): Double = Backtest.rollingLow(candles, i, bars)

    /**
     * 前 [bars] 根（**不含当前根**）的最高价。
     *
     * 唐奇安的标准定义是「之前 N 根的高点」，把当前根算进去等于拿自己跟自己比，
     * 突破就永远差一点——这是实现这类通道最容易犯的错。
     */
    fun channelHigh(bars: Int): Double {
        var h = 0.0
        var k = i - 1
        val from = (i - bars).coerceAtLeast(0)
        while (k >= from) {
            if (candles[k].high > h) h = candles[k].high
            k--
        }
        return h
    }

    fun channelLow(bars: Int): Double {
        var l = Double.MAX_VALUE
        var k = i - 1
        val from = (i - bars).coerceAtLeast(0)
        while (k >= from) {
            val v = candles[k].low
            if (v > 0.0 && v < l) l = v
            k--
        }
        return if (l == Double.MAX_VALUE) 0.0 else l
    }
}

/**
 * 一种规则类型的完整判定实现。
 *
 * **加一种策略的步骤**（三处，缺一不可，但都不在核心代码里）：
 *  1. `RuleType` 加枚举值；
 *  2. `RuleSpecs` 加界面元数据（方向、提示、默认值、窗口夹取、描述）；
 *  3. 实现本接口并在 [StrategyRegistry] 里加一行。
 *
 * 引擎与回测都只认这个接口，不会再出现「引擎支持了、回测漏了」的半成品。
 */
interface Strategy {

    val type: RuleType

    /**
     * 是否依赖 armed（「同一波只响一次」）。
     *
     * **必须是策略自己声明，不能由引擎按枚举猜**。事件型（放量/插针）没有「回落到
     * 阈值另一侧」这个概念，引擎若照样拿 armed 当前置条件，它们触发一次之后
     * `mark()` 把 armed 置 false、又没有任何分支会把它置回 true，
     * 规则就永久哑火了（v2.3.21 就是这么回归的：插针/放量只响一次）。
     */
    val usesArmed: Boolean get() = type.needArmed

    /** 命中后是否有「预期方向」。放量/插针没有，回测不能给它们算胜率 */
    val directional: Boolean get() = true

    /** 是否需要 5m 柱（仅用于界面提示；判定自己从 [MarketView.barsClosed] 取） */
    val needsBars: Boolean get() = false

    /**
     * 冷却时长。默认沿用规则自己的 `cooldownSec`；
     * 插针会把它拉到至少一个窗口——否则同一根插针在滑出窗口前会被反复上报。
     */
    fun gapMs(rule: AlertRule, baseGapMs: Long): Long = baseGapMs

    fun evaluate(view: MarketView, rule: AlertRule): Verdict

    fun backtest(frame: BacktestFrame): BacktestVerdict

    /** 回测样本开头是否要先跳过一天，等 24h 上下文成立（只有 24h 涨跌与极值需要） */
    fun needsDayContext(rule: AlertRule): Boolean = false

    /** 回测结果是否需要标注「窗口被近似成单根 K 线」 */
    fun approximated(rule: AlertRule, barSec: Int): Boolean = rule.windowSec < barSec

    /**
     * 回测样本开头要空出多少根 K 线，等指标窗口建满。
     *
     * 唐奇安要 N 根才有一条有效通道。不空出来的话，样本前 N 根会拿「不足 N 根的
     * 截断通道」去判，突破门槛被人为压低，开头那一段会多出一批假命中。
     */
    fun warmupBars(rule: AlertRule, barSec: Int): Int = 0

    /**
     * 回测起点是否处于「已装填」状态。
     *
     * 返回 null 表示沿用 Backtest 的通用判断（穿越型看起点前一根在阈值哪一侧）。
     * 唐奇安必须自己算：样本起点如果已经在通道外，那不是突破，是「本来就在外面」。
     */
    fun initialArmed(frame: BacktestFrame): Boolean? = null
}
