package com.coinsentinel.data

/**
 * 「点击报警通知跳转币安」的报警类型筛选（2026-12-16 新增）。
 *
 * 用户在设置里决定：哪些报警的**通知本体被点击**时直接打开币安（而不是币哨）。
 * 这里存的是稳定的短 key（配置里用逗号分隔），显示名只用于界面；改名不影响已存配置。
 *
 * 不含状态类通知（心跳/断连/监控停止）和「测试警报」——它们不是行情报警，
 * 点了仍回到币哨。
 */
object BinanceJumpType {
    const val CROSS = "cross"
    const val CHANGE = "change"
    const val EXTREME = "extreme"
    const val VOLUME_SURGE = "volume"
    const val WICK_SPIKE = "wick"
    const val TAKER_SURGE = "taker"
    const val DONCHIAN = "donchian"

    /**
     * v2.11.3 时代的「全选」默认值（9 类，还没有成交大单）。
     *
     * 已安装用户的 `binanceJumpTypes` 里存的就是这一串；加载时若发现与它逐字相等，
     * 说明用户当时是「全选」状态，升级后应自动补上新增的成交大单——
     * 否则老用户升级后会发现成交大单点了不跳币安，还以为新功能坏了。
     */
    const val LEGACY_ALL_V2_11_3: String =
        "cross,change,extreme,volume,wick,taker,donchian,wall,oi"

    /** 顺序即设置对话框里的显示顺序。 */
    val ALL: List<Pair<String, String>> = listOf(
        CROSS to "价格穿越",
        CHANGE to "涨跌幅",
        EXTREME to "距 24h 极值",
        VOLUME_SURGE to "放量异动",
        WICK_SPIKE to "瞬时插针",
        TAKER_SURGE to "主动买盘占优",
        DONCHIAN to "唐奇安通道"
    )

    /** 默认全选。 */
    val ALL_KEYS: String = ALL.joinToString(",") { it.first }

    /** RuleType → 跳转类型 key。新增规则类型时这里必须同步补上（else 不跳）。 */
    fun fromRuleType(t: RuleType): String? = when (t) {
        RuleType.CROSS -> CROSS
        RuleType.CHANGE -> CHANGE
        RuleType.NEAR_EXTREME -> EXTREME
        RuleType.VOLUME_SURGE -> VOLUME_SURGE
        RuleType.WICK_SPIKE -> WICK_SPIKE
        RuleType.TAKER_SURGE -> TAKER_SURGE
        RuleType.DONCHIAN -> DONCHIAN
    }

    fun keys(csv: String): Set<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun labels(csv: String): List<String> {
        val set = keys(csv)
        return ALL.filter { it.first in set }.map { it.second }
    }
}
