package com.coinsentinel.engine.strategy

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.RuleSpec
import com.coinsentinel.data.RuleType
import com.coinsentinel.engine.Backtest

/**
 * 唐奇安通道（Donchian Channel）突破。
 *
 * 定义与常见看盘软件一致：**前 N 根已收盘柱**的最高价是上轨、最低价是下轨，
 * 当前柱**收盘价**越过轨道（可再加一个百分比缓冲）才算突破。
 *
 * 三个刻意为之的取舍：
 *
 *  1. **只在柱收盘时判一次**（`lastBarTs` 去重）。逐 tick 判会在同一根柱里
 *     反复刺穿、反复报；而且唐奇安的原意就是收盘确认，盘中假突破不算。
 *     去重的时间戳由引擎在**真正推送之后**才写入，见 [Verdict.barTs]：
 *     策略自己写的话，被附加条件挡住的那一次会把这根柱静默吃掉。
 *  2. **通道不含当前柱**。把当前柱算进「前 N 根」等于拿自己跟自己比，
 *     突破永远差那么一点——这是实现通道类指标最常见的错。
 *  3. **数据不足就闭嘴**。[MarketView.barsClosed] 返回 null 时直接不判，
 *     而不是拿不足 N 根的极值凑一个更窄的通道——那会在冷启动的头几个小时
 *     报出一堆「突破」，全是假的。
 *
 * 与「距 24h 极值」的区别：极值是**位置**（离高点还有 1% 就提醒），
 * 唐奇安是**事件**（已经越过前 N 根的高点才提醒）。
 */
object DonchianStrategy : Strategy {

    override val type = RuleType.DONCHIAN
    override val needsBars = true

    /** 装填回退余量，与穿越规则同口径（阈值里侧 0.15%） */
    private const val REARM_PCT = 0.0015

    override fun evaluate(view: MarketView, rule: AlertRule): Verdict {
        // 夹上上限：手改 JSON 能写出比缓冲还长的窗口，那会让 barsClosed 永远返回 null，
        // 规则表现为「设得越长越不响」，而不是给出任何提示
        val bars = (rule.windowSec / RuleSpec.BAR_SEC).coerceIn(1, RuleSpec.MAX_BARS)
        // 多取一根：最后一根是「刚收盘、用来判突破」的当前柱，前面 N 根才是通道
        val list = view.barsClosed(bars + 1) ?: return Verdict(false)
        val last = list.last()

        // 同一根柱只判一次。放在取到数据之后：缓冲还没建满时不能消耗掉这根柱，
        // 否则等历史回填完成，这一根就被永久跳过了
        if (rule.lastBarTs >= last.ts) return Verdict(false)

        val from = list.size - 1 - bars
        if (from < 0) return Verdict(false)
        val window = list.subList(from, list.size - 1)
        val hi = window.maxOf { it.high }
        val lo = window.minOf { it.low }
        if (hi <= 0.0 || lo <= 0.0 || lo > hi) return Verdict(false)

        // 负缓冲（手改 JSON 能造出来）会让「收盘低于上轨」也算突破，
        // 方向完全反过来。夹到 0：宁可少一层过滤，不能把不等号翻面
        val buf = rule.threshold.coerceAtLeast(0.0) / 100.0
        val upHit = last.close >= hi * (1.0 + buf)
        val downHit = last.close <= lo * (1.0 - buf)
        val hit = when (rule.dir) {
            1 -> upHit
            -1 -> downHit
            else -> upHit || downHit
        }
        if (hit) return Verdict(true, barTs = last.ts)

        // 回到通道内（留 0.15% 余量）才重新装填。
        // 按方向分别判：只看自己那条轨，才不会因为价格一路跌穿下轨
        // 而让「上轨突破」规则晚好几天才恢复
        val rearm = when (rule.dir) {
            1 -> last.close < hi * (1.0 - REARM_PCT)
            -1 -> last.close > lo * (1.0 + REARM_PCT)
            else -> last.close < hi * (1.0 - REARM_PCT) && last.close > lo * (1.0 + REARM_PCT)
        }
        return Verdict(false, rearm, barTs = last.ts)
    }

    /**
     * 通道要 N 根才成立。回测从这个位置之后才开始判，
     * 否则开头几根用的是「截断通道」，突破门槛被压得比真实值低。
     */
    override fun warmupBars(rule: AlertRule, barSec: Int): Int =
        Backtest.barsFor(rule.windowSec, barSec).coerceAtLeast(1)

    override fun backtest(frame: BacktestFrame): BacktestVerdict {
        val rule = frame.rule
        // 回测的 K 线粒度可能不是 5m（当前入口是 2h），按**同一段墙钟时间**换算根数，
        // 这样 「20 根 5m」在 2h 线上是 1 根，通道跨度还是一小时四十分钟
        val n = frame.barsFor(rule.windowSec).coerceAtLeast(1)
        if (frame.i < n) return BacktestVerdict(false, false, false)

        val hi = frame.channelHigh(n)
        val lo = frame.channelLow(n)
        if (hi <= 0.0 || lo <= 0.0) return BacktestVerdict(false, false, false)

        val close = frame.c.close
        val buf = rule.threshold / 100.0
        val upHit = close >= hi * (1.0 + buf)
        val downHit = close <= lo * (1.0 - buf)
        val hit = when (rule.dir) {
            1 -> upHit
            -1 -> downHit
            else -> upHit || downHit
        }
        val up = if (rule.dir == 0) upHit else rule.dir > 0
        val rearm = when (rule.dir) {
            1 -> close < hi * (1.0 - REARM_PCT)
            -1 -> close > lo * (1.0 + REARM_PCT)
            else -> close < hi * (1.0 - REARM_PCT) && close > lo * (1.0 + REARM_PCT)
        }
        return BacktestVerdict(hit, rearm, up)
    }

    /**
     * 样本起点如果**已经在通道外**，那不是突破，是「本来就在外面」。
     *
     * 一律 armed=true 会凭空多一个假命中，拉低胜率——用户正是拿胜率判断
     * 这个阈值值不值得用（穿越型规则早就有同样的处理）。
     */
    override fun initialArmed(frame: BacktestFrame): Boolean? {
        val rule = frame.rule
        val n = frame.barsFor(rule.windowSec).coerceAtLeast(1)
        if (frame.i < n) return true
        val hi = frame.channelHigh(n)
        val lo = frame.channelLow(n)
        if (hi <= 0.0 || lo <= 0.0) return true
        val close = frame.c.close
        val buf = rule.threshold / 100.0
        val outside = when (rule.dir) {
            1 -> close >= hi * (1.0 + buf)
            -1 -> close <= lo * (1.0 - buf)
            else -> close >= hi * (1.0 + buf) || close <= lo * (1.0 - buf)
        }
        return !outside
    }
}
