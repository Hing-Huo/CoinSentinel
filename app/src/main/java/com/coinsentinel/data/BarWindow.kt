package com.coinsentinel.data

import java.util.ArrayDeque

/**
 * 每币最近 N 根**已收盘** 5m 柱的内存缓冲，供按柱判定的策略使用。
 *
 * 为什么需要单独一层，而不是直接查库：
 *  - 引擎在行情线程里每秒判一次规则，SQLite 查询绝不能放在这条路径上；
 *  - `MarketHistory` 只负责「写」，它的 5m 柱要等落库/压缩之后才能查，
 *    而策略需要的是「刚刚收盘的那一根」，必须立即可见；
 *  - 唐奇安要看前 N 根的最高/最低，N 可能上百，每次重算 O(N) 可以接受，
 *    但每次回表查 DB 不行。
 *
 * 数据流：`MarketHistory.onPrice` 收盘一根 → [onClosed] 入环；
 * 首次使用某个币时从库里回填最近 [RuleSpec.BUFFER_BARS] 根（冷启动不用等 7 天）。
 */
object BarWindow {

    data class Bar(
        val ts: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double = 0.0
    )

    private val lock = Any()
    private val rings = HashMap<String, ArrayDeque<Bar>>()
    /** 已经发起过回填的币，避免每秒都往 IO 线程扔任务 */
    private val warmAt = HashMap<String, Long>()

    /**
     * 最近一次 [recent] 的结果缓存，key 是「币|count」。
     *
     * 存在的原因：唐奇安在**同一根柱**内可能被反复求值（命中但没推出去，
     * 等附加条件在几秒后满足），每次从环里倒序拷 2000 多个引用等于
     * 每个 tick 造几十 KB 垃圾。环只在收盘/回填/清空时变，所以在这里做缓存，
     * 写路径统一失效即可。
     */
    private val recentCache = HashMap<String, List<Bar>>()

    /** 回填失败（库还没就绪）后隔这么久再试，别把没建好的库当成「没有历史」 */
    private const val WARM_RETRY_MS = 60_000L

    fun onClosed(symbol: String, row: MarketHistoryCore.BarRow) {
        if (row.c <= 0.0 || row.h <= 0.0 || row.l <= 0.0) return
        val sym = symbol.uppercase()
        val bar = Bar(row.ts, row.o, row.h, row.l, row.c, row.v)
        synchronized(lock) {
            val q = rings.getOrPut(sym) { ArrayDeque() }
            // 同一根重复推送（落库重试、压缩回写）只保留一份
            if (q.isNotEmpty() && q.last().ts == bar.ts) {
                q.removeLast()
            } else if (q.isNotEmpty() && bar.ts < q.last().ts) {
                // 乱序旧柱：丢弃，否则通道会用到「未来」的极值
                return
            }
            q.addLast(bar)
            // 环的容量要比通道长度多一根：判定用的是「前 N 根 + 刚收盘那根」
            while (q.size > RuleSpec.BUFFER_BARS) q.removeFirst()
            invalidateLocked(sym)
        }
    }

    /** 环变了就把该币的读取缓存整体丢掉（count 有多种，一起清最省事） */
    private fun invalidateLocked(sym: String) {
        recentCache.keys.removeAll { it.startsWith("$sym|") }
    }

    /**
     * 最近 [count] 根已收盘柱（按时间升序）。不足 [count] 根返回 null。
     *
     * 返回 null 而不是「有多少给多少」：策略必须能区分「通道还没建满」
     * 和「通道刚好等于当前几根」——前者不能判，后者判了就是错的。
     *
     * 返回的是**只读视图**（内部缓存复用），调用方不得修改。
     */
    fun recent(symbol: String, count: Int): List<Bar>? {
        if (count <= 0) return null
        val sym = symbol.uppercase()
        val cacheKey = "$sym|$count"
        synchronized(lock) {
            recentCache[cacheKey]?.let { return it }
        }
        // 回填会在 IO 线程写环，必须在锁外发起；ensureWarm 自己是幂等的
        ensureWarm(sym)
        synchronized(lock) {
            // 并发下可能已经被另一个线程填好了
            recentCache[cacheKey]?.let { return it }
            val q = rings[sym] ?: return null
            if (q.size < count) return null
            val out = ArrayList<Bar>(count)
            val it = q.descendingIterator()
            var n = 0
            while (it.hasNext() && n < count) {
                out.add(it.next())
                n++
            }
            out.reverse()
            val view = java.util.Collections.unmodifiableList(out)
            // 每种窗口长度一份缓存。用户建很多不同窗口的唐奇安规则时，
            // 每份都是上千个引用，给个上限免得无限涨
            if (recentCache.size >= 64) recentCache.clear()
            recentCache[cacheKey] = view
            return view
        }
    }

    fun size(symbol: String): Int = synchronized(lock) {
        rings[symbol.uppercase()]?.size ?: 0
    }

    /**
     * 切换现货/合约或数据源后调用。
     *
     * 两个源的 5m 柱不是一条曲线，拼在一起会出现几十个点的假跳空，
     * 唐奇安会立刻报一个不存在的突破。
     */
    fun clear(symbol: String? = null) {
        synchronized(lock) {
            if (symbol == null) {
                rings.clear()
                warmAt.clear()
                recentCache.clear()
            } else {
                val sym = symbol.uppercase()
                rings.remove(sym)
                warmAt.remove(sym)
                invalidateLocked(sym)
            }
        }
    }

    /** 预热：从库里回填最近 BUFFER_BARS 根。失败后 60 秒允许重试 */
    fun ensureWarm(symbol: String) {
        val sym = symbol.uppercase()
        synchronized(lock) {
            val last = warmAt[sym] ?: 0L
            if (System.currentTimeMillis() - last < WARM_RETRY_MS) return
            warmAt[sym] = System.currentTimeMillis()
        }
        MarketHistory.readPriceBars(sym, RuleSpec.BUFFER_BARS) { rows ->
            if (rows.isEmpty()) return@readPriceBars
            synchronized(lock) {
                val merged = sortedMapOf<Long, Bar>()
                for (r in rows) {
                    if (r.c > 0.0) merged[r.ts] = Bar(r.ts, r.o, r.h, r.l, r.c, r.v)
                }
                // 内存里的柱可能比库里更新（还没落盘），同 ts 以内存为准
                rings[sym]?.forEach { merged[it.ts] = it }
                val q = ArrayDeque<Bar>()
                merged.values.toList().takeLast(RuleSpec.BUFFER_BARS).forEach { q.addLast(it) }
                rings[sym] = q
                warmAt[sym] = System.currentTimeMillis()
                invalidateLocked(sym)
            }
        }
    }
}
