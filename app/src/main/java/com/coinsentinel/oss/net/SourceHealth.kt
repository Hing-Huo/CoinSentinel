package com.coinsentinel.oss.net

import java.util.concurrent.ConcurrentHashMap

/**
 * 行情源健康档案。
 *
 * 背景：实测五个源里只有币安和 Gate.io 在当前网络可达，OKX / KuCoin / MEXC 全部不通。
 * 原来的逻辑是「连续失败 2 次就切下一个」，但**不会记住**哪个源是死的——
 * 断网重连时又会从币安开始逐个试，在三个死源上各花 8 秒超时 + 4 秒退避，
 * 绕一圈要二十多秒才回到能用的源，这段时间用户是价格盲区且完全不知情。
 *
 * 这里给每个源记一份档案：连续失败到阈值就拉黑一段时间，期间直接跳过；
 * 拉黑时长翻倍递增（1 分钟 → 2 → 4 → 8 → 上限 15 分钟），避免反复试探死源。
 * 一旦某个源成功一次，立刻清零，下次断网时它仍是第一优先。
 *
 * 纯 Kotlin、不依赖 Android，方便单测。
 */
object SourceHealth {
    /** 连续失败几次后拉黑 */
    const val FAIL_THRESHOLD = 2

    private const val BASE_MS = 60_000L
    private const val MAX_MS = 900_000L

    private val failCount = ConcurrentHashMap<String, Int>()
    /** 累计被拉黑过几次，决定下一次拉黑时长（1 → 2 → 4 → 8 → 15 分钟封顶） */
    private val blockCount = ConcurrentHashMap<String, Int>()
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    /** 该源此刻是否处于拉黑状态 */
    fun isBlocked(name: String, now: Long = System.currentTimeMillis()): Boolean =
        (blockedUntil[name] ?: 0L) > now

    /** 还需等待多少毫秒解封；未被拉黑返回 0 */
    fun remainingMs(name: String, now: Long = System.currentTimeMillis()): Long {
        val until = blockedUntil[name] ?: return 0L
        return if (until > now) until - now else 0L
    }

    /** 取价成功：彻底清零，下次断网时它仍是首选 */
    fun onSuccess(name: String) {
        failCount[name] = 0
        blockCount[name] = 0
        blockedUntil.remove(name)
    }

    /**
     * 取价失败：累计次数，达到阈值则拉黑。
     * @param maxMs 本次拉黑时长上限。优先源（币安）传短上限，避免一次网络抖动就把它
     *              打进十几分钟的冷宫——备用源只是兜底，不该长期顶替。
     * @return 本次是否**刚刚**被拉黑（供日志提示）
     */
    fun onFailure(
        name: String,
        now: Long = System.currentTimeMillis(),
        maxMs: Long? = null
    ): Boolean {
        // 已经在拉黑期内：不再重复计入。
        // 否则一个持续失败的源会被反复拉黑，时长在几秒内就翻到封顶，反而更难恢复
        if ((blockedUntil[name] ?: 0L) > now) return false

        val n = (failCount[name] ?: 0) + 1
        failCount[name] = n
        if (n < FAIL_THRESHOLD) return false

        // 每多拉黑一次，时长翻倍：1 → 2 → 4 → 8 → 15 分钟封顶
        val c = (blockCount[name] ?: 0) + 1
        blockCount[name] = c
        val dur = (BASE_MS shl (c - 1).coerceAtMost(20)).coerceAtMost(maxMs ?: MAX_MS)
        blockedUntil[name] = now + dur
        return true
    }

    /**
     * 某源当前的连续失败次数。
     *
     * @VisibleForTesting 生产代码 0 调用，只有 `SourceHealthTest` 用它断言计数；
     * 保留是为了让单测直接观察内部状态，不当作公开 API。
     */
    fun failCountOf(name: String): Int = failCount[name] ?: 0

    /**
     * 在源列表里挑一个此刻可用的：从 preferred 开始向后找第一个未被拉黑的。
     *
     * 全部被拉黑时（比如整体断网），选**最早解封**的那个继续试——
     * 不能返回 -1 让轮询彻底停摆，否则网络恢复后也起不来。
     */
    fun pick(sources: List<MarketSource>, preferred: Int, now: Long = System.currentTimeMillis()): Int {
        if (sources.isEmpty()) return 0
        val n = sources.size
        for (i in 0 until n) {
            val idx = (preferred + i) % n
            if (!isBlocked(sources[idx].name, now)) return idx
        }
        var best = 0
        var bestUntil = Long.MAX_VALUE
        for (i in sources.indices) {
            val u = blockedUntil[sources[i].name] ?: 0L
            if (u < bestUntil) {
                bestUntil = u
                best = i
            }
        }
        return best
    }

    /** 当前可用源数量，供界面展示「可用源 x/y」 */
    fun availableCount(sources: List<MarketSource>, now: Long = System.currentTimeMillis()): Int =
        sources.count { !isBlocked(it.name, now) }

    /**
     * 清空全部健康档案。
     *
     * @VisibleForTesting 生产代码 0 调用（grep 确认只剩 `SourceHealthTest.tearDown`），
     * 保留给单测做用例隔离；不要把它当成「重置网络诊断」的入口。
     */
    fun reset() {
        failCount.clear()
        blockCount.clear()
        blockedUntil.clear()
    }
}
