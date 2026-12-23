package com.coinsentinel.oss.service

/**
 * 闹钟通知的槽位轮转。
 *
 * 为什么需要：告警通知原来固定用 1500 这一个 ID，而 `nm.notify` 同 ID 会**覆盖**。
 * 于是「BTC 突破」和「ETH 跌破」在几秒内接连触发时，通知栏只剩最后一条，
 * 前面几条在视觉上等于没发过（历史里有，但锁屏时看不到）。
 *
 * v1.55 去掉了「同币种 60 秒只推一次」的节流（它会静默吞掉规则告警），
 * 这个问题会被放大，所以改成在 4 个槽位间轮转：最近 4 条同时可见，
 * 点任意一条上的「停止响铃」会一次性清空全部槽位。
 */
object AlertSlot {

    const val BASE = 1500

    /** 同时保留的告警条数。太多会刷屏，太少又会把同一波行情里的前几条挤掉 */
    const val COUNT = 4

    /** 全部槽位，停止响铃时逐个 cancel */
    fun all(): IntArray = IntArray(COUNT) { BASE + it }

    /** 下一个槽位；越界或脏值一律回到第一个 */
    fun next(current: Int): Int {
        val idx = current - BASE
        return if (idx < 0 || idx >= COUNT - 1) BASE else BASE + idx + 1
    }

    fun isSlot(id: Int): Boolean = id in BASE until (BASE + COUNT)
}
