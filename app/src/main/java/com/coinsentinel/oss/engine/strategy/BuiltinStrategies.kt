package com.coinsentinel.oss.engine.strategy

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.engine.AlertContext
import com.coinsentinel.oss.engine.Backtest
import com.coinsentinel.oss.engine.RuleEngine

/**
 * 前 6 种规则的策略实现。
 *
 * 这里是把 `RuleEngine` / `Backtest` 里原来的 `when` 分支**原样搬过来**，
 * 只把数据来源换成 [MarketView] / [BacktestFrame]。
 * 搬家时保留每一段的行内注释，是因为那些注释记录的是踩过的坑
 * （为什么阈值要滞回、为什么数据缺失要放行），换个文件就丢等于白踩。
 */

object CrossStrategy : Strategy {
    override val type = RuleType.CROSS

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        // 向上时不需要 price>0 判断（价格本来就必然为正）；向下时必须判，
        // 否则行情源给出 0 的瞬间会让「跌破 90000」立刻触发
        val hit = if (rule.dir >= 0) {
            view.price >= rule.threshold
        } else {
            view.price <= rule.threshold && view.price > 0.0
        }
        if (hit) return Verdict(true)

        // 重新装填要求「退回阈值里侧至少 0.15%」：只判 !hit 的话，
        // 价格在阈值上下来回抖 0.01% 就能反复装填，配合冷却变成「每 3 分钟响一次」
        val gap = rule.threshold * RuleEngine.CROSS_REARM_PCT
        val rearm = if (rule.dir >= 0) {
            view.price < rule.threshold - gap
        } else {
            view.price > rule.threshold + gap && view.price > 0.0
        }
        return Verdict(false, rearm)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val rule = frame.rule
        val c = frame.c
        // 回退门槛必须与线上一致（RuleEngine.CROSS_REARM_PCT）。
        // v1.94 只改了线上、没改回测：回测里只要回到阈值内侧就算重新装填，
        // 比线上更容易再触发，命中数偏高，用户照这个数字调阈值会被误导。
        val gap = rule.threshold * RuleEngine.CROSS_REARM_PCT
        val hit: Boolean
        val rearm: Boolean
        if (rule.dir >= 0) {
            hit = c.close >= rule.threshold
            rearm = c.close < rule.threshold - gap
        } else {
            hit = c.close <= rule.threshold
            rearm = c.close > rule.threshold + gap
        }
        return BacktestVerdict(hit, rearm, rule.dir >= 0)
    }
}

object ChangeStrategy : Strategy {
    override val type = RuleType.CHANGE

    override fun needsDayContext(rule: AlertRule): Boolean =
        rule.windowSec >= RuleType.DAY_SEC

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        val pct = view.changePct(rule.windowSec)
        // dir = 0 是「双向」：涨跌任一方向越界都报，一条顶原先的涨/跌两条
        val hit = when {
            rule.dir == 0 -> Math.abs(pct) >= rule.threshold
            rule.dir > 0 -> pct >= rule.threshold
            else -> -pct >= rule.threshold
        }
        if (hit) return Verdict(true)
        // 回到阈值以内就重新装填
        return Verdict(false, true)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val rule = frame.rule
        // 窗口 24h 用日线跨度，其余用规则自己的窗口
        val p = if (rule.windowSec >= RuleType.DAY_SEC) {
            frame.changePctOver(frame.dayBars)
        } else {
            frame.changePctOver(frame.barsFor(rule.windowSec))
        }
        val hit: Boolean
        val rearm: Boolean
        var up = rule.dir >= 0
        when {
            rule.dir == 0 -> {
                // 双向：哪边越界都算命中，命中方向跟着当次涨跌走
                hit = Math.abs(p) >= rule.threshold
                rearm = Math.abs(p) < rule.threshold
                up = p >= 0.0
            }
            rule.dir > 0 -> {
                hit = p >= rule.threshold
                rearm = p < rule.threshold
            }
            else -> {
                hit = p <= -rule.threshold
                rearm = p > -rule.threshold
            }
        }
        return BacktestVerdict(hit, rearm, up)
    }
}

object NearExtremeStrategy : Strategy {
    override val type = RuleType.NEAR_EXTREME
    override fun needsDayContext(rule: AlertRule): Boolean = true

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        // 距离必须用 AlertContext.distToHigh/Low（钳到 0），不能自己算：
        // 行情源的 high 是滚动 24h 值，快速拉升时可能还滞留在 price 下方，
        // 自己算出的距离会是负的，`dist <= threshold` 恒真 ——
        // 「接近 24h 高点」恰好在创新高的那一刻误报，语义完全相反
        val dist = if (rule.dir >= 0) {
            AlertContext.distToHigh(view.price, view.high24h)
        } else {
            AlertContext.distToLow(view.price, view.low24h)
        }
        if (dist.isNaN()) return Verdict(false)
        val hit = if (rule.far) dist >= rule.threshold else dist <= rule.threshold
        if (hit) return Verdict(true)
        // 滞回：靠近型的要「远离到 1.5 倍阈值外」才重新装填；
        // 回撤型要「收回阈值一半以内」——否则价格贴着阈值抖动会反复报
        val rearm = if (rule.far) dist < rule.threshold * 0.5 else dist > rule.threshold * 1.5
        return Verdict(false, rearm)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val rule = frame.rule
        val c = frame.c
        val dist = if (rule.dir >= 0) {
            val h = frame.rollingHigh(frame.dayBars)
            if (h > 0) (h - c.close) / h * 100.0 else 999.0
        } else {
            val l = frame.rollingLow(frame.dayBars)
            if (l > 0) (c.close - l) / l * 100.0 else 999.0
        }
        val hit = if (rule.far) dist >= rule.threshold else dist <= rule.threshold
        val rearm = if (rule.far) dist < rule.threshold * 0.5 else dist > rule.threshold * 1.5
        val up = if (rule.far) rule.dir < 0 else rule.dir >= 0
        return BacktestVerdict(hit, rearm, up)
    }
}

object VolumeSurgeStrategy : Strategy {
    override val type = RuleType.VOLUME_SURGE

    /** 放量只说「有事发生」，不预言方向 */
    override val directional = false

    /**
     * 放量必须伴随价格方向，否则不报。
     *
     * 只看量会变成噪音：横盘换手、大额挂单被吃掉都能让成交量放大，但价格没动，
     * 对用户来说「放量 2.5 倍」什么也说明不了——这正是它之前「没有作用」的原因。
     *
     * 2026-11-05 用近一年 5m 数据回测（10 分钟窗口）：
     *  - 单看量 ≥2.5×：每币每周 9~18 次
     *  - 叠加涨跌幅 ≥1%：降到 3.4~9.5 次
     *  - 当晚那次急跌（10 分钟 2.45×、-1.21%）刚好落在门槛内
     *
     * 1% 是 10 分钟窗口下的经验值：BTC 10 分钟动 1% 已经值得看一眼，
     * 0.5% 会把频率再翻一倍，大部分是日常波动。
     */
    internal const val MIN_DIRECTION_PCT = 1.0

    /** 与 RuleEngine.volumeSurgeRatio 的夹取范围保持一致 */
    private fun win(rule: AlertRule): Int = rule.windowSec.coerceIn(10, 600)

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        val w = win(rule)
        // 历史不足时 volumeSurgeRatio 返回 0（「无从判断」），不会误报。
        // isFinite 这层是防线：NaN 参与比较恒为 false，`NaN < 阈值` 会被判成「命中」
        val ratio = view.volumeSurgeRatio(w)
        if (!ratio.isFinite() || ratio <= 0.0 || ratio < rule.threshold) return Verdict(false)
        // changePct 历史不足时返回 0：这时不拦——告警宁可多响一次，也别漏
        val chg = view.changePct(w)
        if (chg != 0.0 && kotlin.math.abs(chg) < MIN_DIRECTION_PCT) return Verdict(false)
        return Verdict(true)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val rule = frame.rule
        // 用 K 线成交额近似：本根 vs 前 5 个等长窗口的均值。
        // 窗口跨多根时拿本根代表整个窗口，只能定性看，结果里会标注
        val bars = frame.barsFor(rule.windowSec).coerceAtLeast(1)
        var sum = 0.0
        var cnt = 0
        // 基线取「紧挨着本根之前的 5 个窗口」。原来写的是
        // `(i - bars*5) until (i - bars + 1)`，实际只有 4 个窗口，
        // 而且还跳过了最近 bars-1 根——基线既偏少又偏旧，倍数被系统性高估。
        for (k in (frame.i - bars * 5) until frame.i) {
            if (k in 0 until frame.i) {
                sum += frame.candles[k].qv
                cnt++
            }
        }
        val base = if (cnt > 0) sum / cnt else 0.0
        // 方向门槛必须与 evaluate 一致。
        //
        // v2.3.23 只给实盘加了「同窗口涨跌幅 ≥1%」，回测漏了——
        // 结果 10 天回测报 195 次命中（每天 19.5 次），而实盘按同样的规则
        // 只有约每周 4 次，差 30 倍。用户照回测调阈值会被完全带偏：
        // 看到「195 次太多了」把倍数从 2 提到 5，实盘就再也不响了。
        //
        // 参照点是窗口起点那根 K 线的收盘价，与 MarketView.changePct 的口径一致
        // （从 now - windowSec 走到 now）。
        val refIdx = frame.i - bars
        val chgPct = if (refIdx in 0 until frame.candles.size) {
            val ref = frame.candles[refIdx].close
            if (ref > 0.0) (frame.c.close - ref) / ref * 100.0 else 0.0
        } else {
            0.0
        }
        // 算不出涨跌幅（样本头几根）时放行，与实盘「历史不足不拦」保持一致
        val dirOk = chgPct == 0.0 || kotlin.math.abs(chgPct) >= MIN_DIRECTION_PCT
        val hit = base > 0.0 && frame.c.qv / base >= rule.threshold && dirOk
        return BacktestVerdict(hit, true, false)
    }

    override fun approximated(rule: AlertRule, barSec: Int): Boolean =
        rule.windowSec < barSec || Backtest.barsFor(rule.windowSec, barSec) > 1
}

object WickSpikeStrategy : Strategy {
    override val type = RuleType.WICK_SPIKE

    /** 插针是「上下都算」的振幅，命中后往哪走没有预期 */
    override val directional = false

    /**
     * 插针没有 armed，只能靠冷却节流；而它的窗口往往远长于冷却，
     * 同一根插针在滑出窗口前会被反复上报。让冷却至少覆盖一个窗口，
     * 就只在「窗口内又出现新极值」时才会再响。
     *
     * 开了重复提醒就按用户要的间隔来：那两个开关是冲突的，
     * 显式的「每 N 分钟提醒一次」优先——否则用户设 1 分钟、窗口 30 分钟，
     * 实际 30 分钟才响一次，看起来像坏了。
     */
    override fun gapMs(rule: AlertRule, baseGapMs: Long): Long =
        if (rule.repeatMin > 0) baseGapMs else maxOf(baseGapMs, rule.windowSec * 1000L)

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        val amp = view.amplitudePct(rule.windowSec)
        return Verdict(amp >= rule.threshold)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val c = frame.c
        // 单根 K 线的 (高-低)/低 就是该窗口振幅的近似
        val hit = c.low > 0.0 && (c.high - c.low) / c.low * 100.0 >= frame.rule.threshold
        return BacktestVerdict(hit, true, false)
    }

    override fun approximated(rule: AlertRule, barSec: Int): Boolean =
        rule.windowSec < barSec || Backtest.barsFor(rule.windowSec, barSec) > 1
}

object TakerSurgeStrategy : Strategy {
    override val type = RuleType.TAKER_SURGE

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        // ratio = 0 表示数据缺失（中继没升级 v5、或该数据源不提供）：
        // 直接跳过而不是当成 0%，否则要么永不触发、要么天天误报。
        // > 1 视作数据坏了：占比是 0~1 的比值，某些中继会误传百分数（60 而不是 0.6），
        // 当成 6000% 会让规则从此每一拍都命中
        val raw = view.takerBuyRatio
        val pct = if (raw > 0.0 && raw <= 1.0) raw * 100.0 else -1.0
        val hit = pct >= rule.threshold
        if (hit) return Verdict(true)
        // 数据缺失时不动 armed：拿「没数据」当「回落到阈值下」会让规则在断流期间
        // 被重新装填，恢复后立刻多报一次。
        // 重装填条件是 pct < 0.9× 阈值（滞回），不是 < 阈值：
        // 占比在阈值附近抖 ±2 个点很正常，39% 就装填、41% 又报会反复轰炸
        val rearm = pct >= 0.0 && pct < rule.threshold * 0.9
        return Verdict(false, rearm)
    }

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        // Candle 里没有 taker 字段，历史 K 线无法还原主动买卖比。
        // 界面已经禁止对该类型回测，这里恒 false 只是保证穷尽性
        return BacktestVerdict(false, true, false)
    }

    override fun approximated(rule: AlertRule, barSec: Int): Boolean = false
}
