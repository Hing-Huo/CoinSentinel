package com.coinsentinel.oss.engine.strategy

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.engine.Backtest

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

}

/**
 * 一次判定的结果。
 *
 * [hit] 命中；[rearm] 满足「重新装填」条件（引擎只在未装填时采用）。
 * 事件型策略（放量/插针）永远返回 rearm=false，它们只靠冷却限流。
 *
 */
data class Verdict(val hit: Boolean, val rearm: Boolean = false)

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


}
