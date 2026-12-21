package com.coinsentinel.engine.strategy

import android.util.Log
import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.RuleType

/**
 * 类型 → 策略的唯一注册表。
 *
 * 引擎与回测都从这里取实现，不再各自维护一份 `when`。加一种策略只需在
 * [builtin] 里加一行——漏加不会编译报错，所以 [StrategyRegistryTest]
 * 会钉住「每个 [RuleType] 都必须有策略」。
 */
object StrategyRegistry {

    private const val TAG = "StrategyRegistry"

    private val builtin: List<Strategy> = listOf(
        CrossStrategy,
        ChangeStrategy,
        NearExtremeStrategy,
        VolumeSurgeStrategy,
        WickSpikeStrategy,
        TakerSurgeStrategy,
        DonchianStrategy
    )

    private val map: Map<RuleType, Strategy> = builtin.associateBy { it.type }

    /** 注册表里的全部策略（按界面展示顺序），供测试与文档使用 */
    val all: List<Strategy> get() = builtin

    /** 未注册类型的兜底：永远不命中，并打一条错误日志 */
    private val missing = HashMap<RuleType, Strategy>()

    fun of(type: RuleType): Strategy = map[type] ?: synchronized(missing) {
        missing.getOrPut(type) {
            Log.e(TAG, "no strategy registered for $type —— 该类型的规则不会触发")
            Missing(type)
        }
    }

    fun has(type: RuleType): Boolean = map.containsKey(type)

    /**
     * 兜底实现：不命中、不装填、回测 0 次。
     *
     * 不用抛异常：规则在行情线程里逐条评估，一条坏类型不该让整个服务崩掉。
     * 但也绝不能静默——构造时已经打 Log.e，[StrategyRegistryTest] 会在 CI 里先拦住。
     */
    private class Missing(override val type: RuleType) : Strategy {
        override fun evaluate(view: MarketView, rule: AlertRule): Verdict = Verdict(false)
        override fun backtest(frame: BacktestFrame): BacktestVerdict =
            BacktestVerdict(false, true, false)
    }
}
