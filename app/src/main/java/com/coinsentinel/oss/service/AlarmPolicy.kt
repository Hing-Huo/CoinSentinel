package com.coinsentinel.oss.service

/**
 * 响铃策略。
 *
 * 两条硬约束，都是「响铃这件事本身可能变成事故」逼出来的：
 *
 * 1. **通知必须可见才响**。停止响铃的入口只有两个：通知上的按钮、以及通知拉起的
 *    全屏闹钟页。用户拒绝 `POST_NOTIFICATIONS`、或单独关掉「闹钟级警报」通道时，
 *    这两个入口都不存在——此时还循环响铃，就是「叫了人却没有任何办法关掉」。
 *
 * 2. **响铃必须有上限**。闹钟语义是「响到用户手动停止」，但人不在手机旁时，
 *    循环铃声 + 无限震动波形 + WakeLock 会一起把电耗干。到点只停声、保留通知，
 *    既不会漏掉这条告警，也不至于把电池耗光。
 *
 * 关键点：**「不限」这一档也不能真的无上限**。`alarmMaxMin <= 0`（用户选了「不限」，
 * 或配置被改坏）时一律按 [FALLBACK_MAX_MIN] 分钟执行，WakeLock 也带超时。
 * 唯一口径收口在 [effectiveMaxMin]，[maxRingMs] / [wakeLockTimeoutMs] 都从它派生，
 * 调用方不再各自判断「是不是不限」。
 */
object AlarmPolicy {

    /** 默认响铃上限（分钟） */
    const val DEFAULT_MAX_MIN = 3

    /**
     * `alarmMaxMin <= 0`（用户选「不限」或配置损坏）时的**实际硬上限**（分钟）。
     *
     * 不允许无上限：铃声循环 + 无限震动 + PARTIAL WakeLock 三者叠加，
     * 除了手动停止或杀进程之外没有任何东西会停它，能把电池耗干。
     */
    const val FALLBACK_MAX_MIN = 10

    /**
     * WakeLock 比响铃上限多留的余量（毫秒）。
     *
     * 让「上限定时器到点 → stopRing()」先于系统按超时强制放锁发生：
     * 正常情况下由我们主动停全链路，系统超时只是最后一道兜底。
     */
    const val WAKE_LOCK_MARGIN_MS = 30_000L

    /** 可选的档位，给设置页用；0 档语义是「不手动停就一直响」，但实际受兜底上限约束 */
    val OPTIONS_MIN = intArrayOf(1, 3, 5, 10, 0)

    /**
     * 实际生效的上限分钟数：`<= 0` 一律落到 [FALLBACK_MAX_MIN]，**永远返回正数**。
     *
     * 所有需要「这一声最多响多久」的地方都必须读它，不要在调用点另写 `if (x <= 0)`，
     * 否则两处口径迟早走偏（历史上就是一处判 0 = 不限、另一处不排计时器）。
     */
    fun effectiveMaxMin(minutes: Int): Int =
        if (minutes <= 0) FALLBACK_MAX_MIN else minutes

    fun label(minutes: Int): String = if (minutes <= 0) {
        // 保留用户选的「不限」字样，但必须写明真实上限——写着「直到手动停止」
        // 而实际 10 分钟就停，就是在骗用户
        "不限（最多 $FALLBACK_MAX_MIN 分钟）"
    } else "$minutes 分钟"

    /** 上限对应的毫秒数。**永远 > 0**，排程方不需要再判「是不是不限」 */
    fun maxRingMs(minutes: Int): Long = effectiveMaxMin(minutes).toLong() * 60_000L

    /**
     * WakeLock 超时毫秒数：响铃上限 + [WAKE_LOCK_MARGIN_MS]。
     *
     * 声、震、锁三者必须是同一个上限的派生值，否则会出现「铃声停了锁还在」
     * 或「锁先被系统放掉、熄屏后铃声被 Doze 掐掉」。
     */
    fun wakeLockTimeoutMs(minutes: Int): Long = maxRingMs(minutes) + WAKE_LOCK_MARGIN_MS

    /**
     * 「停止响铃」之后自动暂停多久。
     *
     * 这个暂停和 [com.coinsentinel.oss.service.Notifier.muteForMinutes] 的手动暂停是两件事：
     * 手动暂停是「今晚别吵我」，这个只是「这一条我听到了，别再响了」。
     *
     * 默认 5 分钟（历史行为）。0 表示**永不暂停**：只停掉当前这一声，
     * 下一条信号立刻照响。盯盘时最怕的就是「停了一条，后面三条全被静音吃掉」，
     * 所以要给一个彻底关掉的档位，而不是只有几档时长。
     */
    const val DEFAULT_STOP_PAUSE_MIN = 5

    /** 可选的档位，给设置页用；0 排第一，因为「永不再暂停」是最彻底的选项 */
    val STOP_PAUSE_OPTIONS = intArrayOf(0, 1, 5, 15, 30)

    fun stopPauseLabel(minutes: Int): String = when {
        minutes <= 0 -> "永不暂停"
        minutes >= 60 -> "${minutes / 60} 小时"
        else -> "$minutes 分钟"
    }

    /**
     * 能不能响。
     *
     * 只看「通知是否可见」——声音开关由调用方在更外层判断，
     * 这里不重复，避免两处口径不一致。
     */
    fun canRing(notificationsVisible: Boolean): Boolean = notificationsVisible
}
