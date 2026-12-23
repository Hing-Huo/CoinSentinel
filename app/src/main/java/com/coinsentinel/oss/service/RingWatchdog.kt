package com.coinsentinel.oss.service

/**
 * 响铃上限的计时状态（纯逻辑，便于单测）。
 *
 * 只回答一件事：**这一次告警要不要真的排一个上限定时器**。
 * 排程动作本身（`Handler.postDelayed`）留在 `Notifier` 里。
 *
 * 两条不变量都是实测踩出来的：
 *
 * 1. **已经在计时就不要重新排**。告警密集时每条都重排，上限会被无限续期，
 *    铃声可以响一整夜——这正是 [AlarmPolicy] 想防的那件事。
 * 2. **起播（prepare 完成）不能解除它**。`commitPrepared` 早先调了
 *    `stopSoundOnly()`，连带把 `deliver()` 刚排好的上限取消掉，
 *    于是「上限 3 分钟」形同虚设：铃声一直响，连同不设超时的 WakeLock
 *    一起把电耗到用户发现为止。
 *
 * 单独成类是为了能在纯 JVM 单测里验证这两条——`Notifier` 是 object 且依赖
 * Android 上下文，测不了。
 */
class RingWatchdog {

    /** 到点时刻，0 表示没在计时 */
    private var deadline = 0L

    /**
     * 告警到达时调用。
     *
     * @param now 当前时刻（毫秒）
     * @param maxMs 上限毫秒数；<= 0 表示「不限」，永远不排
     * @return true 表示调用方需要真的排一个 [maxMs] 的定时器
     */
    fun arm(now: Long, maxMs: Long): Boolean {
        if (maxMs <= 0L) return false
        // 已在计时：保持原来的截止时刻，不续期
        if (deadline > now) return false
        deadline = now + maxMs
        return true
    }

    /** 停声 / 到点后调用；之后再来的告警重新计时 */
    fun disarm() {
        deadline = 0L
    }

    fun armed(now: Long): Boolean = deadline > now

    /** 当前截止时刻，仅用于诊断与测试 */
    fun deadline(): Long = deadline
}
