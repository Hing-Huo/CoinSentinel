package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.engine.strategy.StrategyRegistry
import java.util.Locale

/**
 * 规则在列表里的状态说明。
 *
 * 用户打开规则页只想知道三件事：还开着吗 / 上次什么时候响过 / **为什么现在不响**。
 *
 * 旧版只给了「上次触发 10-23 22:14:33」和「尚未触发」两个文案：
 *  - 绝对时间要心算才知道是 3 分钟前还是 3 天前；
 *  - 「不在生效时段」这种**必然不会触发**的情况完全没有提示。
 *    一条设成 20–8 点的规则，白天在列表里和正常规则长得一模一样，
 *    用户只会得出「这规则坏了」的结论。
 */
object RuleStatus {

    enum class State {
        /** 手动关闭 */
        DISABLED,

        /** 当前不在生效时段，这段时间内不可能触发 */
        OUT_OF_WINDOW,

        /** 开着、在时段内，但一次都没触发过 */
        NEVER,

        /**
         * 触发过，但还没重新装填（armed=false）。
         *
         * 这是用户最容易误判成「规则坏了」的状态：价格明明又穿过了阈值，
         * 为什么没响？因为穿越/涨跌类规则设计成「同一波只响一次」，
         * 价格要回到阈值另一侧才会重新装填。不写出来，用户只能自己猜。
         */
        WAITING_REARM,

        /** 触发过，且已重新装填 */
        FIRED
    }

    data class Info(val state: State, val text: String)

    /**
     * @param now 当前时间（毫秒），用于算「多久之前」
     * @param hour 当前小时 0–23，由调用方传入，便于单测
     */
    fun of(rule: AlertRule, now: Long, hour: Int = AlertSchedule.hourOf(now)): Info {
        if (!rule.enabled) return Info(State.DISABLED, "已暂停")
        if (!AlertSchedule.inWindow(hour, rule.activeFromHour, rule.activeToHour)) {
            return Info(
                State.OUT_OF_WINDOW,
                "不在生效时段（${rule.activeFromHour}–${rule.activeToHour} 点）"
            )
        }
        if (rule.lastFireAt <= 0L) return Info(State.NEVER, "尚未触发")
        // 触发过但还没重新装填：说明「为什么现在不响」——不是坏了，
        // 是等价格回到阈值另一侧。放量/插针没有 armed 语义，不显示这一档；
        // 开了重复提醒的也不显示：armed 被绕过了，到点照样会再响。
        if (!rule.armed && rule.type.needArmed && rule.repeatMin <= 0) {
            return Info(
                State.WAITING_REARM,
                "上次触发 " + ago(now - rule.lastFireAt) + " · 待回落后重新装填"
            )
        }
        return Info(State.FIRED, "上次触发 " + ago(now - rule.lastFireAt))
    }

    /**
     * 冷却还剩多久；不在冷却期返回空串。
     *
     * 冷却和 armed 是两道**独立**的闸：触发后规则既会 `armed=false`、也会进冷却，
     * 但两者结束时间不一样（armed 要等价回到阈值另一侧，冷却只看时间）。
     * 以前列表只写「待回落」，用户以为价格回来了就会响，实际可能还被冷却挡着。
     *
     * 冷却时长由策略决定（插针至少一个窗口），不能只看 `cooldownSec`，
     * 否则界面会比引擎早说「可以了」。
     */
    fun coolingText(rule: AlertRule, now: Long): String {
        if (!rule.enabled || rule.lastFireAt <= 0L) return ""
        // 时钟回拨：lastFireAt 落在未来，按引擎的 5 秒容差处理，不显示荒唐的冷却
        if (rule.lastFireAt - now > 5_000L) return ""
        val baseGap = if (rule.repeatMin > 0) {
            rule.repeatMin * 60_000L
        } else {
            rule.cooldownSec * 1_000L
        }
        val gap = StrategyRegistry.of(rule.type).gapMs(rule, baseGap)
        val left = rule.lastFireAt + gap - now
        if (left <= 0L) return ""
        return "冷却 " + clock(left)
    }

    /** 剩余时长：向上取整到秒，剩 0.3 秒时显示 0:01 而不是 0:00（后者像是已经结束） */
    private fun clock(ms: Long): String {
        val sec = (ms + 999L) / 1_000L
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)
    }

    /**
     * 相对时间。用「多久之前」而不是绝对时刻：规则页扫一眼就要能判断
     * 「这条还在工作吗」，22:14:33 这种要用户自己做减法。
     */
    fun ago(ms: Long): String = when {
        // 时钟回拨时差值为负，别说「-3 分钟前」
        ms < 60_000L -> "刚刚"
        ms < 3_600_000L -> "${ms / 60_000L} 分钟前"
        ms < 86_400_000L -> "${ms / 3_600_000L} 小时前"
        ms < 30L * 86_400_000L -> "${ms / 86_400_000L} 天前"
        else -> "很久以前"
    }
}
