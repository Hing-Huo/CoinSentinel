package com.coinsentinel.oss.service

import java.util.concurrent.atomic.AtomicInteger

/**
 * 静默通知（心跳、断连、大单这类非闹钟通知）的 ID 分配器。
 *
 * ## 为什么要独立成类
 *
 * `Notifier.showRaw` 会从**两条路径并发**进入：
 *   1. 规则告警 → `MonitorService.handleTicker` → OkHttp 行情线程
 *   2. 大单通知 → `dispatchWall` → 主线程
 *
 * 原来的写法是普通 `Int` 的读-改-写：
 * ```
 * alertSeq = if (alertSeq >= 2005) 2000 else alertSeq + 1
 * ```
 * 这**不是原子操作**。两个线程同时读到 2000，都会算出 2001。
 * 而 `nm.notify` 对同一个 ID 是**覆盖**——于是「BTC 突破」和「ETH 跌破」
 * 接连触发时，其中一条会被静默顶掉：历史里有，用户在通知栏却看不到。
 *
 * 槽位只有 6 个（2000–2005），本来就是轮转覆盖的设计；
 * 但轮转的语义是「第 7 条挤掉第 1 条」，
 * 而竞态造成的是「第 2 条挤掉第 1 条」——同一波行情里平白丢一条。
 *
 * ## 修法
 *
 * 用 CAS 循环保证「拿到 ID」这一步本身是原子的：
 * 读-算-写三步里，只有 CAS 成功的那次调用算数，失败的重试。
 * 于是两个并发调用一定拿到**不同的** ID，轮转语义恢复原意。
 *
 * 单独成类是为了能在纯 JVM 单测里验证并发不重号——
 * `Notifier` 是 `object` 且依赖 Android 上下文，测不了。
 */
class AlertIdSeq(
    /** 起始 ID（含） */
    private val base: Int,
    /** 槽位总数，ID 在 [base, base + count - 1] 之间轮转 */
    private val count: Int
) {

    init {
        require(count > 0) { "count must be positive" }
    }

    private val seq = AtomicInteger(base)

    /** 下一个可用 ID。并发调用保证不返回重复值。 */
    fun next(): Int {
        while (true) {
            val cur = seq.get()
            // 与旧实现保持一致的轮转：走到末尾就回到起点
            val next = if (cur >= base + count - 1) base else cur + 1
            if (seq.compareAndSet(cur, next)) return next
        }
    }

    /** 当前游标，仅用于测试与诊断 */
    fun peek(): Int = seq.get()
}
