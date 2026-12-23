package com.coinsentinel.oss.data

/**
 * 按 key 分组的小批量合并队列，附带「这一轮是否已经排过刷新」的状态。
 *
 * ## 为什么需要它
 *
 * 大单上报原来是手写的一组 `HashMap` + `synchronized` + `scheduled` 布尔量：
 *
 * ```
 * synchronized(wallPending) { ...入队... }
 * if (!wallFlushScheduled) { wallFlushScheduled = true; postDelayed(...) }   // ← 锁外
 * ```
 *
 * 入队在锁内、判断标志在锁外，于是存在一个很窄但真实的窗口：
 * 刷新任务刚把队列取空、还没把标志复位时到达的元素，会看到 `scheduled == true`
 * 而认为「已经有人排过刷新了」。它留在队列里，要等**下一条大单**（可能是几分钟后，
 * 冷清时甚至要等到第二天）才会被顺手带走。用户侧看到的就是「大单偶尔漏报 / 迟报」，
 * 而且没有任何日志。
 *
 * ## 做法
 *
 * 入队、取批、复位标志三步共用同一把锁（[lock]），`add` 直接返回「本次是否需要排程」，
 * 调用方不再有机会单独误判标志。合并规则由调用方以 [merge] 传入，
 * 保证「同价同向只留最新一条」这类领域逻辑仍留在调用侧。
 *
 * @param lock 与其它状态共享的锁对象；默认自建
 * @param merge 同一个 key 下的合并规则，默认追加
 */
class Coalescer<K, V>(
    private val lock: Any = Any(),
    private val merge: (MutableList<V>, V) -> Unit = { list, v -> list.add(v) }
) {

    private val groups = LinkedHashMap<K, MutableList<V>>()
    private var armed = false

    /**
     * 入队一条。
     *
     * @return true 表示这是本轮的第一条，调用方应当排一次 [drain]；
     *         false 表示已有排程在等，不要重复排
     */
    fun add(key: K, value: V): Boolean = synchronized(lock) {
        val list = groups.getOrPut(key) { ArrayList(4) }
        merge(list, value)
        if (armed) return@synchronized false
        armed = true
        true
    }

    /**
     * 取走全部待处理项。
     *
     * 与 [add] 共用同一把锁：不存在「已取空但标志还挂着」的中间态，
     * 因此取批期间到达的元素一定会重新触发一次排程。
     */
    fun drain(): List<Pair<K, List<V>>> = synchronized(lock) {
        armed = false
        if (groups.isEmpty()) return@synchronized emptyList()
        val out = groups.map { it.key to it.value.toList() }
        groups.clear()
        out
    }

    /** 丢弃全部待处理项并复位标志（停止监控时用） */
    fun clear() = synchronized(lock) {
        groups.clear()
        armed = false
    }

    /** 当前是否已经排过程（仅用于诊断与测试） */
    fun isArmed(): Boolean = synchronized(lock) { armed }

    /** 待处理条数（仅用于诊断与测试） */
    fun size(): Int = synchronized(lock) { groups.values.sumOf { it.size } }
}
