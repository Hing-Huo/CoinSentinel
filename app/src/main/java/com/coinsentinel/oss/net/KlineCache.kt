package com.coinsentinel.oss.net

import android.content.Context
import android.util.Log
import com.coinsentinel.oss.engine.Backtest
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 回测用 K 线的本地缓存。
 *
 * 一次 90 天回测要翻 26 页、拉约 3 MB；而用户实际使用是「同一个币种反复换阈值试」，
 * 每次都重拉既慢又费流量。这里按「币种 + 粒度」把整段序列留在磁盘上，
 * 下次只补最后那一小段。
 *
 * 三条硬约束：
 *
 *  1. **未收盘的最后一根必须丢掉**。币安返回的最后一根 K 线是"正在形成"的，
 *     high/low/close 还会继续变。拿它做回测等于用不完整的数据下判断，
 *     而且同一段历史隔一分钟再算结果就不一样了。
 *  2. **缓存必须能被回收**。只写不删，几个币种来回回测就能吃掉几十 MB。
 *     这里按「单文件上限 + 文件数上限」双重裁剪。
 *  3. **网络失败时返回已有缓存**。宁可给一段旧样本（结果里会标实际天数），
 *     也别让用户对着"取不到足够的 K 线"干瞪眼。
 */
object KlineCache {

    private const val TAG = "KlineCache"

    /** 内存命中窗口：这段时间内重复点回测不再碰网络 */
    private const val MEM_TTL_MS = 60_000L

    /** 单个缓存文件上限，约 20 万根 */
    private const val MAX_FILE_BYTES = 8L * 1024 * 1024

    /** 最多保留几个币种/粒度组合，超了删最久没用的 */
    private const val MAX_FILES = 16

    /**
     * 内存缓存最多留几个组合。
     *
     * 磁盘侧有 [MAX_FILES] 和 [MAX_FILE_BYTES] 双重裁剪，内存侧原来**完全没有上限**——
     * 而每条 Entry 最多持有 6 万根 Candle（每根 5 个字段，约 56 字节），
     * 单条就 3.4 MB。回测会在不同币种 × 不同粒度之间来回切，
     * 常驻几十 MB 是很现实的。按 LRU 淘汰，条数压到磁盘上限的一半。
     */
    private const val MAX_MEM_ENTRIES = 8

    /**
     * 内存缓存的总根数上限。
     *
     * 只按「条数」限是不够的：`MAX_MEM_ENTRIES = 8` 在 90 天 5m（25,920 根）
     * 与 1 年 15m（35,040 根）混着回测时，最坏能常驻 8×35k ≈ 28 万根、十几 MB。
     * 按总根数再兜一层，条数少但每条很长时也不会失控。
     */
    private const val MAX_MEM_CANDLES = 120_000

    /** 少于此根数认为缓存没有参考价值，直接当作没有 */
    private const val MIN_USEFUL = 120

    /**
     * 增量补齐最多能补多少根。
     *
     * `fetchSince` 有 12 页 × 1000 根的硬上限。缓存尾部比这个更旧时，
     * 走增量补齐会在中间留缺口，必须改为全量重拉。
     */
    private const val MAX_GAP_FILL = 12 * 1000

    private class Entry(val candles: List<Backtest.Candle>, val at: Long, val want: Int)

    private val mem = ConcurrentHashMap<String, Entry>()
    private var dir: File? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 磁盘读、合并、落盘全在这条单线程上。
     *
     * 一次 90 天回测是 2.6 万根，CSV 解析 + 三次 list 变换在主线程要 100ms 以上；
     * 而 [load] 的调用方是 `MarketAdapter.bind()`（滚动）、`VolTracker.ensure()`
     * 和回测按钮，全都在主线程——不挪走就是实打实的掉帧/白屏。
     * 单线程还顺带保证了同一 key 的读写不会交叉。
     */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kline-cache").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        dir = File(ctx.applicationContext.filesDir, "klines").apply {
            try {
                mkdirs()
            } catch (e: Exception) {
                Log.w(TAG, "mkdirs failed", e)
            }
        }
    }

    /**
     * 取一段 K 线（升序，已剔除未收盘的那根）。
     *
     * @param want 期望根数上限
     * @param onProgress 只在真正联网时回调，参数是 (已取, 目标)
     */
    fun load(
        symbol: String,
        interval: String,
        barSec: Int,
        want: Int,
        onProgress: ((Int, Int) -> Unit)?,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val key = "$symbol|$interval"
        val now = System.currentTimeMillis()
        val barMs = barSec * 1000L

        // 内存里刚拿过就直接给，60 秒内连点击节省。
        //
        // 命中条件必须看"这根缓存当初是按多长的 want 拉的"：
        // 只比 min(want, MIN_USEFUL=120) 的话，先跑"近 10 天"(2880 根) 再跑"近 90 天"(25920 根)
        // 会直接命中 2880 根那份，进度框一闪而过，用户以为回测了 90 天、实际只有 10 天。
        mem[key]?.let { e ->
            val covers = e.candles.size >= want || (e.want >= want && e.candles.size >= MIN_USEFUL)
            if (now - e.at <= MEM_TTL_MS && covers) {
                cb(e.candles)
                return
            }
        }

        // 磁盘读在后台：这是本函数最重的一步（最多 6 万行 CSV）
        io.execute {
            val old = readDisk(key)
            val needSince = now - want * barMs

            // 缓存够长（起点已覆盖）→ 只需补尾巴；否则全量重拉
            //
            // 但「起点够早」还不够：增量补齐（fetchSince）最多翻 12 页 ≈ 12000 根。
            // 缓存尾部太旧时，中间会有一段 fetchSince 永远补不到，merge 会把两段拼起来，
            // 中间留一个大缺口——回测会把缺口两端当成相邻 K 线，算出一个假的跳空，
            // 收益率和 Calmar 全是错的。所以尾部也必须落在增量能盖到的范围内。
            val coverEnough = old.size >= MIN_USEFUL &&
                old.first().t <= needSince + barMs * 2 &&
                old.last().t >= now - MAX_GAP_FILL * barMs

            main.post {
                if (coverEnough) {
                    // 先告诉界面"本地已经有 N 根了"，否则补页期间进度条一直停在 0，
                    // 看起来像卡死
                    onProgress?.invoke(old.size, want)
                    // 从最后一根开始补（重叠一根，避免两段之间有缝）
                    val from = old.last().t
                    KlineApi.fetchSince(symbol, interval, from) { fresh ->
                        finish(key, old, fresh, want, barMs, cb)
                    }
                } else {
                    KlineApi.fetchBefore(symbol, interval, want, onProgress) { fresh ->
                        finish(key, old, fresh, want, barMs, cb)
                    }
                }
            }
        }
    }

    /**
     * 合并 + 落盘都在 IO 线程完成，只有最终的 [cb] 回主线程。
     *
     * 合并要 `old + fresh` 再 distinct/sort，2~6 万根时是几十毫秒的纯 CPU，
     * 留在主线程等于每次回测都卡一下。
     */
    private fun finish(
        key: String,
        old: List<Backtest.Candle>,
        fresh: List<Backtest.Candle>,
        want: Int,
        barMs: Long,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        io.execute {
            val merged = merge(old, fresh, want, barMs, System.currentTimeMillis())
            remember(key, merged, want)
            main.post { cb(merged) }
        }
    }

    /** 丢掉未收盘的那根，按时间合并去重，只留最近 want 根 */
    internal fun merge(
        old: List<Backtest.Candle>,
        fresh: List<Backtest.Candle>,
        want: Int,
        barMs: Long,
        now: Long
    ): List<Backtest.Candle> {
        val all = (old + fresh)
            .filter { it.t > 0L && it.close > 0.0 }
            // t + barMs <= now 才是已经收盘的 K 线
            .filter { it.t + barMs <= now }
            .distinctBy { it.t }
            .sortedBy { it.t }
        return if (all.size > want) all.subList(all.size - want, all.size).toList() else all
    }

    private fun remember(key: String, candles: List<Backtest.Candle>, want: Int) {
        if (candles.isEmpty()) return
        mem[key] = Entry(candles, System.currentTimeMillis(), want)
        evictMemIfNeeded()
        writeDisk(key, candles)
    }

    /**
     * 内存缓存超量时淘汰最久没用的。
     *
     * 判「最久没用」用 [Entry.at]（写入时间）而不是访问时间——
     * 访问时间要额外维护一个字段，还得处理并发写入，收益不大：
     * 回测场景下用户本来就是在几个组合之间轮换，写入时间足够接近「最近用」。
     */
    private fun evictMemIfNeeded() {
        var total = mem.values.sumOf { it.candles.size }
        if (mem.size <= MAX_MEM_ENTRIES && total <= MAX_MEM_CANDLES) return

        val victims = mem.entries.sortedBy { it.value.at }
        var dropped = 0
        for (v in victims) {
            // 至少留最新一条：单条就有 20 万根时，全删光等于刚缓存完立刻失效
            if (mem.size <= 1) break
            if (mem.size <= MAX_MEM_ENTRIES && total <= MAX_MEM_CANDLES) break
            // 不能只按条数停：最后一条也可能是几万根
            if (mem.remove(v.key, v.value)) {
                total -= v.value.candles.size
                dropped++
            }
        }
        Log.i(TAG, "内存缓存超量，淘汰 $dropped 条（剩 $total 根）")
    }

    // ---------------- 磁盘 ----------------

    private fun fileOf(key: String): File? =
        dir?.let { File(it, key.replace('|', '_') + ".csv") }

    private fun readDisk(key: String): List<Backtest.Candle> {
        val f = fileOf(key) ?: return emptyList()
        if (!f.exists()) return emptyList()
        return try {
            val out = ArrayList<Backtest.Candle>(4096)
            f.bufferedReader().useLines { lines ->
                lines.forEach { ln ->
                    if (ln.isEmpty() || ln.startsWith("#")) return@forEach
                    val p = ln.split(',')
                    if (p.size < 5) return@forEach
                    val t = p[0].toLongOrNull() ?: return@forEach
                    val c = p[1].toDoubleOrNull() ?: return@forEach
                    val h = p[2].toDoubleOrNull() ?: return@forEach
                    val l = p[3].toDoubleOrNull() ?: return@forEach
                    val q = p[4].toDoubleOrNull() ?: 0.0
                    if (t > 0 && c > 0.0) out.add(Backtest.Candle(t, c, h, l, q))
                }
            }
            out.sortBy { it.t }
            out
        } catch (e: Exception) {
            Log.w(TAG, "read $key failed", e)
            emptyList()
        }
    }

    private fun writeDisk(key: String, candles: List<Backtest.Candle>) {
        val f = fileOf(key) ?: return
        try {
            // 先写临时文件再改名：写到一半被系统杀掉不会留下半截缓存，
            // 否则下次会把这个残缺文件当成完整历史
            val tmp = File(f.parentFile, f.name + ".tmp")
            val est = candles.size * 42L
            if (est > MAX_FILE_BYTES) return   // 太大就干脆不缓存，别把用户存储占满
            tmp.bufferedWriter().use { w ->
                w.write("# " + key + " " + System.currentTimeMillis() + "\n")
                for (c in candles) {
                    w.write(c.t.toString())
                    w.write(",")
                    w.write(fmt(c.close))
                    w.write(",")
                    w.write(fmt(c.high))
                    w.write(",")
                    w.write(fmt(c.low))
                    w.write(",")
                    w.write(fmt(c.qv))
                    w.write("\n")
                }
            }
            // 先直接 rename 覆盖（Android 的 rename(2) 是原子替换）。
            // 原顺序是「先删旧文件再 rename」：rename 一旦失败（权限/文件系统不支持覆盖），
            // 可用缓存已经没了，下次回测要重新拉几十页数据。现在失败才删，且重试一次。
            if (!tmp.renameTo(f)) {
                if (f.exists()) f.delete()
                if (!tmp.renameTo(f)) tmp.delete()
            }
            trimFiles()
        } catch (e: Exception) {
            Log.w(TAG, "write $key failed", e)
        }
    }

    /**
     * 价格用 8 位有效数字不够：SHIB 这类 0.00001234 的币种会被截成 0.000012，
     * 回测出来的涨跌幅全错。这里保留原始精度，只在整数时省掉小数点。
     */
    internal fun fmt(v: Double): String =
        if (v == v.toLong().toDouble() && Math.abs(v) < 1e15) v.toLong().toString()
        else java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()

    /** 文件数超限时删最久没写过的 */
    private fun trimFiles() {
        val d = dir ?: return
        val files = d.listFiles()?.filter { it.name.endsWith(".csv") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_FILES)
            .forEach { it.delete() }
    }

}
