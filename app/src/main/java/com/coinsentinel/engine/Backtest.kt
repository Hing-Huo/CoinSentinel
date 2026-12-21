package com.coinsentinel.engine

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.ExtraCond
import com.coinsentinel.data.RuleType
import com.coinsentinel.engine.strategy.BacktestFrame
import com.coinsentinel.engine.strategy.StrategyRegistry

/**
 * 规则回测：拿历史 K 线把规则"重放"一遍，告诉用户阈值定得靠不靠谱。
 *
 * 判断标准刻意保守：命中后 [horizonBars] 根 K 线内，价格是否**继续朝预期方向**走。
 * 这不是预测模型，只是帮你淘汰"一天触发 20 次、每次都是假信号"的阈值。
 *
 * **重装/冷却语义与线上引擎对齐**（这是这个功能可信的前提）：
 *   - 穿越型：触发后要价格回到另一侧才重新装填；
 *   - 接近高低点：要远离 1.5 倍阈值才重新装填；
 *   - 回撤/反弹：要回到阈值一半以内才重新装填；
 *   - 急涨急跌：线上没有 armed，只靠 cooldownSec，这里同样按冷却根数计。
 * 不一致的话，回测出来的次数和线上差一个数量级，数字就没有参考价值。
 */
object Backtest {

    data class Candle(
        val t: Long,
        val close: Double,
        val high: Double,
        val low: Double,
        /** 该根 K 线的成交额（暂未参与判定） */
        val qv: Double = 0.0,
        /** 真实开盘价；旧缓存没有该字段时为 0，由图表回退到前一根收盘价 */
        val open: Double = 0.0
    )

    data class Hit(val at: Long, val price: Double, val after: Double, val good: Boolean)

    /**
     * 同一个信号、不同持有时间下的表现。
     *
     * 只看 30 分钟会漏掉最关键的信息：**很多信号短窗有效、长窗反噬**，
     * 或者反过来（短线是噪音、拿住才赚）。这两种在单窗口统计里长得一模一样。
     *
     * [n] 是「在这个窗口下走得完」的命中数——越往后越少，末尾那批命中没有
     * 足够的后续 K 线可看，必须如实标出来，否则用户会以为 3 天的统计和 30 分钟一样可靠。
     */
    data class Horizon(
        val minutes: Int,
        val bars: Int,
        val n: Int,
        val good: Int,
        /** 按预期方向折算的平均收益（%）。只对有方向的规则有意义 */
        val avgMove: Double,
        /** 不看方向的原始平均涨跌幅（%）。放量/插针这类无方向规则看这个 */
        val avgRaw: Double = 0.0
    ) {
        val winRate: Double get() = if (n == 0) 0.0 else good * 100.0 / n
    }

    /**
     * 回测默认横向比较的持有时间：30 分钟 / 1 小时 / 6 小时 / 1 天 / 3 天。
     *
     * 覆盖"日内快进快出"到"波段持有"两端的典型决策周期。
     */
    val HORIZON_MINUTES = listOf(30, 60, 360, 1_440, 4_320)

    data class Result(
        val hits: Int,
        val good: Int,
        val horizonBars: Int,
        val barSec: Int,
        val samples: List<Hit>,
        /** 窗口比 K 线粒度还小时为 true：此时按 1 根 K 线近似，结果只能定性看 */
        val windowApproximated: Boolean = false,
        /** 真正参与判定的 K 线根数。为 0 表示样本不足（如上市不满 24h），不能当成"没命中" */
        val evaluatedBars: Int = 0,
        /** 各持有时间下的表现，见 [Horizon] */
        val horizons: List<Horizon> = emptyList(),
        /**
         * 回测**还原不了**的条件（资金费率、持仓量、跨币种联动）。
         *
         * 这些条件下回测只能按主条件跑，命中数会偏乐观 —— 必须原样告诉用户，
         * 否则他会拿一个虚高的数字去判断阈值好坏。空列表表示全部条件都已复刻。
         */
        val unsupported: List<String> = emptyList(),
        /**
         * 这条规则有没有「预期方向」。
         *
         * 放量/插针只是「有事发生」的雷达，命中后价格往哪走没有预期，
         * 也就没有胜率可言。界面必须据此隐藏胜率，而不是按类型名写死——
         * 以后加一个无方向策略时，写死的那份判断不会提醒任何人。
         */
        val directional: Boolean = true
    ) {
        /** 命中后继续朝预期方向的比例（%） */
        val winRate: Double get() = if (hits == 0) 0.0 else good * 100.0 / hits

        /**
         * 命中后按预期方向折算的**平均收益**（%）。
         *
         * 胜率只回答"方向对不对"，回答不了"值不值"。同样 51% 胜率，
         * 对的时候涨 0.5%、错的时候跌 0.1%，和反过来，完全是两回事。
         * 90 天实测里绝大多数规则的胜率都落在 42–51%，光看胜率会得出
         * "所有规则都没用"的错误结论，看幅度才分得出谁有微弱优势。
         */
        val avgMove: Double
            get() {
                if (samples.isEmpty()) return 0.0
                var sum = 0.0
                var n = 0
                for (h in samples) {
                    if (h.price <= 0.0) continue
                    val pct = Math.abs(h.after - h.price) / h.price * 100.0
                    sum += if (h.good) pct else -pct
                    n++
                }
                return if (n == 0) 0.0 else sum / n
            }
    }

    /**
     * @param candles 按时间升序的 K 线（至少需要 10 根）
     * @param horizonBars 命中后观察多少根 K 线
     * @param barSec 单根 K 线的秒数（5 分钟 = 300）
     */
    fun run(rule: AlertRule, candles: List<Candle>, horizonBars: Int = 6, barSec: Int = 300): Result {
        val strat = StrategyRegistry.of(rule.type)
        if (candles.size < 10 || horizonBars <= 0 || barSec <= 0) {
            return Result(0, 0, horizonBars, barSec, emptyList(), directional = strat.directional)
        }

        val dayBars = barsFor(86_400, barSec)
        // 冷却必须与线上同一套算法：事件型的冷却可能被策略拉长（插针至少一个窗口），
        // 重复提醒模式则改用 repeatMin。只取 rule.cooldownSec 会让回测里的
        // 插针/放量命中数比实盘多好几倍——用户正是拿这个数判断阈值。
        val repeat = rule.repeatMin > 0
        val baseGapMs = if (repeat) rule.repeatMin * 60_000L else rule.cooldownSec * 1000L
        val cooldownBars = barsFor(strat.gapMs(rule, baseGapMs) / 1000L, barSec)
            .coerceAtLeast(1)
        // 窗口比单根 K 线还小时只能按 1 根近似，结果要标注出来，别让用户当成精确值
        // 近似有两种来源，必须分开判：
        //  ① 窗口比一根 K 线还短 —— 只能按 1 根算。注意 barsFor 是**向上取整**，
        //     60 秒窗口在 2h 线上也返回 1，所以不能用「根数 != 1」来判断。
        //  ② 放量/插针只看**单根** K 线，窗口跨多根时等于拿一根代表整个窗口。
        // 以前只判 ①，②那种情况被漏标，用户会把近似值当精确值。
        // 近似判定交给策略自己：放量/插针的「窗口跨多根只取一根」与
        // 普通的「窗口比一根还短」是两种不同的失真
        val approximated = strat.approximated(rule, barSec)

        val hits = ArrayList<Hit>()
        // 命中的下标：多时间窗统计要用同一批命中，不能重新跑一遍判定
        // （armed/cooldown 的状态是有状态的，重跑结果会不一样）
        val hitIdx = ArrayList<Int>()
        // 与 hitIdx 一一对应的命中方向：双向涨跌规则每次触发方向不同，
        // 多窗口统计必须按当次方向折算，不能拿一个统一方向糊过去
        val hitUps = ArrayList<Boolean>()
        // 事件型（放量/插针）没有 armed 语义，必须问策略；按类型猜会漏掉新策略
        val needArmed = strat.usesArmed

        // 回测还原不了的条件，如实记下来交给界面标注。
        // 资金费率和持仓量在 K 线里没有字段；跨币种联动要另一份行情，回测只拉了一个币。
        val unsupported = ArrayList<String>(2)
        if (rule.extra == ExtraCond.FUNDING) unsupported += "资金费率"
        if (rule.linkSymbol.isNotBlank()) unsupported += "与 ${rule.linkSymbol} 的联动"

        // 需要 24h 上下文的规则：样本开头不满一天时算出来的"24h 涨跌/高点"是假的，
        // 从第一个足 24h 的位置开始统计，宁可少几个样本也不给假信号
        val needsDay = strat.needsDayContext(rule)
        var startIdx = 2
        if (needsDay) {
            val dayMs = 86_400_000L
            val first = candles[0].t
            startIdx = candles.indexOfFirst { it.t - first >= dayMs }.let {
                if (it < 0) candles.size else maxOf(it, 2)
            }
        }
        // 附加条件用 24h 涨跌时，头部 dayBars 根根本还原不出来。
        // 以前只靠 extraMet 里的 `if (i < dayBars) return false` 静默跳过：
        // 命中数偏少，而 evaluatedBars 仍按全样本算，界面上完全看不出少了什么。
        // 直接把起点推到 dayBars，让「参与判定的根数」如实反映。
        if (rule.extra == ExtraCond.CHANGE) {
            startIdx = maxOf(startIdx, dayBars)
        }
        // 指标预热：通道类要 N 根才成立。不跳过的话，开头 N 根用的是截断通道，
        // 突破门槛被人为压低，样本头部会多出一批假命中
        startIdx = maxOf(startIdx, strat.warmupBars(rule, barSec))
            .coerceAtMost(candles.size)

        // armed 不能一律设 true：穿越型规则如果样本起点价格**已经在阈值另一侧**，
        // 那不算「穿越」而是「本来就在那儿」，一律 true 会虚报一次命中，
        // 让 winRate 的分母多一个假样本（用户据此判断阈值好坏，偏差要压到最小）。
        // 起点状态先问策略（唐奇安要判「是不是本来就在通道外」），
        // 没有特殊定义的沿用穿越型的「前一根在阈值哪一侧」
        // 起点状态要取「循环开始之前」那根：armed 的含义是「i 时刻是否还有资格
        // 识别一次穿越」。拿 startIdx 本身去算，等于问「这根已经穿越的柱子穿越了吗」，
        // 唐奇安会答「它本来就在通道外」，把样本里的第一次突破直接判掉。
        val startFrame = BacktestFrame(
            candles,
            (startIdx - 1).coerceIn(0, candles.size - 1),
            rule,
            barSec,
            dayBars
        )
        var armed = if (!needArmed) {
            true
        } else {
            strat.initialArmed(startFrame) ?: when {
                rule.type == RuleType.CROSS && rule.dir >= 0 ->
                    startIdx <= 0 || candles[startIdx - 1].close < rule.threshold
                rule.type == RuleType.CROSS ->
                    startIdx <= 0 || candles[startIdx - 1].close > rule.threshold
                else -> true
            }
        }
        var lastFireBar = Int.MIN_VALUE / 2

        // 从第 2 根起：穿越型需要"前一根在另一侧"才成立，从 0 起会把样本起点误算成一次穿越
        for (i in startIdx until candles.size) {
            val c = candles[i]
            if (c.close <= 0.0) continue

            // 类型差异全部在策略里；这里只做「按 K 线逐根重放」这件公共的事
            val verdict = strat.backtest(BacktestFrame(candles, i, rule, barSec, dayBars))
            val hit = verdict.hit
            val hitUp = verdict.up
            if (verdict.rearm) armed = true
            if (!hit) continue

            // 附加条件与生效时段：线上 RuleEngine 在命中之后还要过这两道闸。
            // 回测不算它们的话，「穿越 80000 且 24h 涨 ≥2%」会被当成「穿越 80000」单独跑，
            // 命中次数明显偏多 —— 用户照这个数字调阈值就是错的（v1.87 修）。
            // 注意：这两道闸**不消耗 armed**，和线上一致（extra 不满足时不会 fire）。
            if (!extraMet(candles, i, rule, dayBars)) continue
            if (!AlertSchedule.inWindow(rule, AlertSchedule.hourOf(c.t))) continue

            // 末尾附近凑不满观察期的命中要**先**排除，再决定是否消耗 armed / 冷却。
            //
            // 顺序反了会造出另一种偏差：一次最终不计入的命中已经把 armed 置成 false，
            // 紧接着真正能计入的那次穿越被 `if (!armed) continue` 挡掉 ——
            // 命中数偏少，而且越靠样本末尾越明显。
            // v1.88 修的是「命中虚高」（附加条件被漏掉），别在这一头又补一个反向偏差。
            if (i + horizonBars > candles.size - 1) continue

            // 冷却对所有类型都生效：线上 `canFire` 是每一类规则的前置闸门，
            // 以前只给非 armed 的类型算，穿越/涨跌/极值在回测里可以每根都触发，
            // 而实盘被 cooldownSec 挡掉大半——两边数字对不上，回测就失去意义
            if (i - lastFireBar < cooldownBars) continue

            // armed：同一波只提醒一次。repeatMin > 0 时线上直接绕过 armed，这里同步
            if (needArmed && !repeat) {
                if (!armed) continue
                armed = false
            }
            lastFireBar = i

            val after = candles[i + horizonBars].close
            val moved = if (hitUp) after > c.close else after < c.close
            hits.add(Hit(c.t, c.close, after, moved))
            hitIdx.add(i)
            hitUps.add(hitUp)
        }

        return Result(
            hits.size,
            hits.count { it.good },
            horizonBars,
            barSec,
            hits,
            approximated,
            (candles.size - startIdx).coerceAtLeast(0),
            buildHorizons(candles, hitIdx, hitUps, barSec),
            unsupported,
            strat.directional
        )
    }

    /**
     * 附加条件（[ExtraCond]）：线上由 `RuleEngine.extraMet` 判定，回测必须复刻同一套语义。
     *
     * 不这么做的话，带附加条件的规则在回测里会被当成「只有主条件」，
     * 命中次数显著偏多 —— 而用户正是拿这个数判断阈值该定多少。
     *
     * 资金费率与持仓量在 K 线里没有对应字段，这里**返回 true 放行**，
     * 但会记进 [Result.unsupported] 让界面标注「该条件未计入」。
     * 直接返回 false 会让回测显示 0 次命中，那比偏多更误导。
     */
    private fun extraMet(
        candles: List<Candle>,
        i: Int,
        rule: AlertRule,
        dayBars: Int
    ): Boolean {
        val v = rule.extraValue
        val up = rule.extraDir >= 0
        val close = candles[i].close
        return when (rule.extra) {
            ExtraCond.NONE -> true
            ExtraCond.PRICE_ABOVE -> close >= v
            ExtraCond.PRICE_BELOW -> close <= v && close > 0.0
            ExtraCond.CHANGE -> {
                // 线上用的是 ticker 的 24h 涨跌幅，这里用同样跨度的 K 线还原。
                // 样本开头不足 dayBars 根时必须判"不可判定"：changePctOverBars 会把起点
                // 静默截短到 0（k = (i - bars).coerceAtLeast(0)），于是"10 分钟涨 2.5%"
                // 会被当成"24h 涨 2.5%"计入命中。主条件走 needsDay 时有同样的守卫，这里漏了。
                if (i < dayBars) return false
                val p = changePctOverBars(candles, i, dayBars)
                if (up) p >= v else p <= -v
            }
            // K 线里没有这两项，无法还原；放行并由 unsupported 标注
            ExtraCond.FUNDING -> true
        }
    }

    /**
     * 对同一批命中，按多个持有时间分别统计。
     *
     * 每个窗口独立判断"后续够不够"：3 天的窗口需要 3 天的 K 线，
     * 最近那几笔命中根本走不完，只能少算，不能拿不足的数据顶上。
     */
    private fun buildHorizons(
        candles: List<Candle>,
        hitIdx: List<Int>,
        hitUps: List<Boolean>,
        barSec: Int
    ): List<Horizon> {
        if (hitIdx.isEmpty()) {
            return HORIZON_MINUTES.map { Horizon(it, barsFor(it * 60L, barSec), 0, 0, 0.0, 0.0) }
        }
        return HORIZON_MINUTES.map { mins ->
            val hb = barsFor(mins * 60L, barSec)
            var n = 0
            var good = 0
            var sum = 0.0        // 按方向折
            var raw = 0.0        // 原始涨跌
            for ((k, i) in hitIdx.withIndex()) {
                val j = i + hb
                if (j > candles.size - 1) continue          // 这个窗口下走不完，不计
                val base = candles[i].close
                if (base <= 0.0) continue
                val pct = (candles[j].close - base) / base * 100.0
                raw += pct
                // 双向规则按当次触发方向评估，其余规则方向一致
                val up = hitUps.getOrNull(k) ?: false
                val moved = if (up) pct > 0.0 else pct < 0.0
                if (moved) {
                    good++
                    sum += Math.abs(pct)
                } else {
                    sum -= Math.abs(pct)
                }
                n++
            }
            Horizon(
                mins, hb, n, good,
                if (n == 0) 0.0 else sum / n,
                if (n == 0) 0.0 else raw / n
            )
        }
    }

    /** 分钟 → 根数（向上取整，至少 1 根） */
    internal fun barsFor(seconds: Long, barSec: Int): Int {
        if (seconds <= 0L || barSec <= 0) return 1
        return (((seconds + barSec - 1) / barSec)).toInt().coerceAtLeast(1)
    }

    /** 秒 → 至少 1 根 K 线（规则窗口用，都是 Int 量级） */
    internal fun barsFor(seconds: Int, barSec: Int): Int = barsFor(seconds.toLong(), barSec)

    /** 相对 [bars] 根之前的收盘价的涨跌幅 */
    internal fun changePctOverBars(candles: List<Candle>, i: Int, bars: Int): Double {
        val k = (i - bars).coerceAtLeast(0)
        val base = candles[k].close
        if (base <= 0.0) return 0.0
        return (candles[i].close - base) / base * 100.0
    }

    internal fun rollingHigh(candles: List<Candle>, i: Int, bars: Int): Double {
        var h = 0.0
        var k = i
        val from = (i - bars).coerceAtLeast(0)
        while (k >= from) {
            if (candles[k].high > h) h = candles[k].high
            k--
        }
        return h
    }

    internal fun rollingLow(candles: List<Candle>, i: Int, bars: Int): Double {
        var l = Double.MAX_VALUE
        var k = i
        val from = (i - bars).coerceAtLeast(0)
        while (k >= from) {
            val v = candles[k].low
            if (v > 0.0 && v < l) l = v
            k--
        }
        return if (l == Double.MAX_VALUE) 0.0 else l
    }
}
