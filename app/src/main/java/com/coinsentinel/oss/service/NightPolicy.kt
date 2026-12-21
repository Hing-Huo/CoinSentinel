package com.coinsentinel.oss.service

import com.coinsentinel.oss.data.AppConfig
import com.coinsentinel.oss.engine.AlertSchedule

/**
 * 夜间静音。
 *
 * 去掉了「同币种 60 秒只推一次」的节流之后，告警变多是必然的——凌晨三点被
 * 「BNB 涨 2%」的铃声叫醒，是这类工具最常见的卸载理由。夜间统一只发通知、
 * 不响铃不震动，响铃留给白天的 `Severity.RING` 规则。
 *
 * 默认关闭：不想改变用户现有行为，需要自己在设置里打开。
 */
object NightPolicy {

    const val DEFAULT_FROM = 23
    const val DEFAULT_TO = 8

    /** 现在是否处于夜间静音期 */
    fun isQuiet(nowMs: Long, cfg: AppConfig): Boolean {
        if (!cfg.nightQuiet) return false
        return AlertSchedule.inWindow(
            AlertSchedule.hourOf(nowMs),
            cfg.nightFromHour,
            cfg.nightToHour
        )
    }

    fun label(from: Int, to: Int): String = AlertSchedule.label(from, to)
}
