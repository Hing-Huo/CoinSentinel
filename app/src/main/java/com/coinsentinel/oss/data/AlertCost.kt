package com.coinsentinel.oss.data

/**
 * 告警频率 → 交易成本估算（纯逻辑，不碰 Android，可单测）。
 *
 * 为什么需要它：`tools/zhihu_quant_check.py` 在 8 币 4 年数据上算出——
 * 同一个 EMA20/60 信号，1h 上每年 79 笔，毛利 22.6% 被手续费+滑点吃掉 12.6pp（56%）；
 * 2h 上 38 笔吃掉 6.2pp；4h 上 18 笔只吃掉 3.1pp。
 * 也就是说**决定策略生死的不是信号本身，是「一年做多少次」**。
 *
 * 而 App 的预设规则是每币每周 3.5–4.9 次 ≈ 每年 182–255 次，
 * 这个频率如果被当成交易信号，成本会高到把任何微弱优势抹平。
 * 所以界面上必须把这个换算摆出来，而不是让用户自己去乘。
 */
object AlertCost {

    /** 单边成本：taker 0.05% + 滑点 0.02%。与 tools/zhihu_quant_check.py 同口径 */
    const val COST_ONE_SIDE = 0.0007

    /** 一次完整往返（开+平）的成本 */
    const val COST_ROUND_TRIP = COST_ONE_SIDE * 2

    /** 默认统计窗口 */
    const val DEFAULT_DAYS = 7

    /** 低于这个告警数不给结论：样本太少，估出来的年化成本会离谱 */
    const val MIN_ALERTS = 3

    /** 年化所需的最少数据覆盖天数：不到 2 天的样本，任何"每年 X 次"都是外推 */
    const val MIN_COVER_DAYS = 2.0

    /**
     * @param days 统计窗口天数
     * @param alerts 窗口内告警条数
     * @param coins 参与监控的币数（用于折算「每币每周」）
     * @param perCoinWeek 每币每周告警次数
     * @param roundTripsLow 年往返次数（下限：两次告警凑成一次往返）
     * @param roundTripsHigh 年往返次数（上限：每次告警都做一次完整往返）
     * @param annualCostLowPct 年成本下限（%）
     * @param annualCostHighPct 年成本上限（%）
     * @param enough 样本是否足够下结论
     */
    data class Estimate(
        val days: Int,
        val alerts: Int,
        val coins: Int,
        val perCoinWeek: Double,
        val roundTripsLow: Double,
        val roundTripsHigh: Double,
        val annualCostLowPct: Double,
        val annualCostHighPct: Double,
        val enough: Boolean
    ) {
        /** 单次往返成本（%），给界面直接引用 */
        val perTradeCostPct: Double get() = COST_ROUND_TRIP * 100.0

        /**
         * 一句话结论。
         *
         * 分成三档而不是直接丢一个数字：次数少时成本无感，
         * 到了每年上百次就必须明确警告——用户不看数字是看不出量级的。
         */
        fun verdict(): String = when {
            !enough -> "告警太少，还算不出成本（多跑几天再看）"
            annualCostLowPct < 3.0 -> "成本影响很小，但仍要扣掉再判断值不值"
            annualCostLowPct < 10.0 -> "成本已经不可忽略：微弱的优势会被它吃光"
            else -> "成本超过多数策略的年化收益：按告警逐条交易是负期望"
        }

        /** 界面上那一行摘要 */
        fun text(): String {
            if (alerts <= 0) return "近 $days 天还没有告警记录"
            // 样本不足时**不要**先报一个频率：装好半小时、几十条告警，
            // 会显示成「每币每周约 37.6 次」，下一行又说「告警太少，还算不出成本」——
            // 两句话自相矛盾，用户只会记住那个吓人的数字
            if (!enough) {
                return "近 $days 天告警 $alerts 条\n" +
                    "样本还不够（要满 ${MIN_COVER_DAYS.toInt()} 天且至少 $MIN_ALERTS 条），先不给频率与成本"
            }
            val head = String.format(
                java.util.Locale.US,
                "近 %d 天告警 %d 条 · 每币每周约 %.1f 次",
                days, alerts, perCoinWeek
            )
            val body = String.format(
                java.util.Locale.US,
                "\n若按告警交易：一年约 %.0f–%.0f 次往返，成本约 %.1f%%–%.1f%%",
                roundTripsLow, roundTripsHigh, annualCostLowPct, annualCostHighPct
            )
            return head + body + "\n" + verdict()
        }
    }

    /**
     * @param alertTimes 告警时间戳（毫秒），顺序无所谓
     * @param now 当前时间（毫秒），显式传入便于单测
     * @param coins 监控币数
     */
    fun estimate(
        alertTimes: List<Long>,
        now: Long,
        coins: Int,
        days: Int = DEFAULT_DAYS,
        /**
         * 数据覆盖起点（通常传 Store.firstRunAt）。0 表示未知，按完整窗口算。
         *
         * 不传的后果很具体：装好 2 小时、产生 3 条告警，分母仍按 7 天算 →
         * "每币每周 0.375 次" → 年成本 2.7% → 结论"影响很小"；
         * 按真实覆盖率折算其实是 229%（低估 84 倍），而且给出的是最让人放心的那句。
         */
        observedSince: Long = 0L
    ): Estimate {
        val d = days.coerceAtLeast(1)
        val c = coins.coerceAtLeast(1)
        val from = now - d * 86_400_000L
        // 时钟回拨可能造出未来时间戳，一律不计入窗口
        val n = alertTimes.count { it in from..now }
        // 实际覆盖天数 = min(窗口, now - 首次运行)。至少按 1 天算，避免除出天文数字。
        val coverStart = if (observedSince in 1..now) maxOf(from, observedSince) else from
        val coverDays = ((now - coverStart).toDouble() / 86_400_000.0).coerceAtLeast(1.0)
        val weeks = coverDays / 7.0
        val perCoinWeek = if (n == 0) 0.0 else n.toDouble() / c / weeks
        // 一年按 52 周算
        val high = perCoinWeek * 52.0                 // 每次告警都做一次完整往返
        val low = high / 2.0                          // 两次告警凑成一次往返
        return Estimate(
            days = d,
            alerts = n,
            coins = c,
            perCoinWeek = perCoinWeek,
            roundTripsLow = low,
            roundTripsHigh = high,
            annualCostLowPct = low * COST_ROUND_TRIP * 100.0,
            annualCostHighPct = high * COST_ROUND_TRIP * 100.0,
            // 条数够 + 覆盖够久：只有 2 小时的样本，任何年化都是编的
            enough = n >= MIN_ALERTS && coverDays >= MIN_COVER_DAYS
        )
    }

    /**
     * 规则回测结果里那段「频率 → 成本」文案。
     *
     * 抽成纯函数而不是写在 UI 里，是因为这段最容易出错也最容易被忽略：
     * 用户看到「命中 80 次」会以为信号很好，而 80 次如果集中在半年，
     * 光成本就是 11%。算错了没人会发现，只能靠测试钉住。
     *
     * @param hits 回测命中次数
     * @param spanDays 回测样本跨度（天）
     * @param avgMove 命中后按预期方向折算的平均幅度（%）；无方向规则传 0
     * @param directional 该规则是否有方向（有才做「幅度 vs 成本」比较）
     * @return 以换行结尾的两行文案；频率太低（不足 1 次/年）时返回空串
     */
    fun backtestCostLine(
        hits: Int,
        spanDays: Double,
        avgMove: Double,
        directional: Boolean
    ): String {
        if (hits <= 0 || spanDays <= 0.5) return ""
        val perYear = hits / (spanDays / 365.0)
        if (perYear < 1.0) return ""
        val sb = StringBuilder()
        sb.append(
            String.format(
                java.util.Locale.US,
                "\n按这个频率：每年约 %.0f 次，若每次都做一次完整往返，成本约 %.1f%%/年。\n",
                perYear, perYear * COST_ROUND_TRIP * 100.0
            )
        )
        if (!directional || avgMove == 0.0) return sb.toString()
        val edge = Math.abs(avgMove)
        val perTrade = COST_ROUND_TRIP * 100.0
        val net = edge - perTrade
        sb.append(
            if (net <= 0.0) {
                // 最该被看见的一条：方向判得多准都没用
                String.format(
                    java.util.Locale.US,
                    "单次平均幅度 %.3f%%，不到往返成本 %.2f%% —— 按它交易是结构性负期望。\n",
                    edge, perTrade
                )
            } else {
                String.format(
                    java.util.Locale.US,
                    "单次平均幅度 %.3f%% − 成本 %.2f%% = 净 %.3f%%。\n",
                    edge, perTrade, net
                )
            }
        )
        return sb.toString()
    }
}
