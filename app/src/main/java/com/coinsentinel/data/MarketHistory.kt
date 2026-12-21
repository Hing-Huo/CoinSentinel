package com.coinsentinel.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.coinsentinel.data.MarketHistoryCore.BarRow
import com.coinsentinel.data.MarketHistoryCore.SnapRow
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 本地历史数据仓（SQLite）。
 *
 * 目标：把 App 运行中**已经拿到**的有用数据持久化下来，而不是只活在内存里。
 * 包括：价格（由 ticker 聚合成 5m OHLC）、持仓量、标记价、多空比、taker、资金费率。
 *
 * 设计取舍：
 *
 *  1. **写盘必须异步且批量**。ticker 一秒一条，逐条 insert 会把主线程/IO 拖死。
 *     这里先按 (symbol, metric, 5m 桶) 去重进内存，1.5 秒或积压 1500 条时批量写。
 *  2. **原始数据只留 45 天**，更早的压缩成 1h；1h 留 1 年，再压缩成 1d。
 *     手机存储有限，8 个币 × 7 个指标 × 288 条/天 ≈ 1.6 万条/天，不压缩一年就是 600 万条。
 *  3. **SQLite 用 WAL**，读写不互相堵；压缩与写入都在同一个单线程执行器里串行，
 *     避免「边删边写」把游标搞乱。
 *  4. **进程被回收也不能丢一批**：Service 停止 / onDestroy 时调用 [flushNow]。
 */
object MarketHistory {

    private const val TAG = "MarketHistory"
    private const val DB = "market_history.db"
    private const val VER = 3
    private const val THREAD = "MarketHistory"

    /** 原始 5m 快照保留 45 天 */
    private const val RAW_KEEP_MS = 45L * MarketHistoryCore.D1
    /** 秒级价格采样只留 6 小时：1 秒 1 条，8 个币约 17 万行，再多就把库撑大了 */
    private const val SEC_KEEP_MS = 6L * 3_600_000L
    /** 1h K 线保留 365 天，更早转 1d */
    private const val H1_KEEP_MS = 365L * MarketHistoryCore.D1

    private const val FLUSH_MS = 1_500L
    private const val MAX_PENDING = 1_500

    /**
     * 乱序容忍窗口。超过这个跨度的「时间倒退」不可能是 tick 乱序，
     * 只能是时钟被回拨（NTP 校时、手动改时间），必须重置基线，
     * 否则单调保护会把之后的**所有**采样永久丢掉。
     */
    private const val ROLLBACK_TOL_MS = 600_000L

    private var helper: Helper? = null

    @Volatile
    private var db: SQLiteDatabase? = null
    private var exec: ScheduledExecutorService? = null
    private var appCtx: Context? = null

    private val lock = Any()
    private val snaps = LinkedHashMap<String, SnapRow>()
    private val bars = LinkedHashMap<String, BarRow>()
    private val priceAgg = HashMap<String, MarketHistoryCore.Agg>()

    /** 同一 metric 上一次写入的原始时间戳：防止延迟到达的旧采样覆盖新值 */
    private val lastRawTs = HashMap<String, Long>()

    /** 每个币当前价格聚合桶：防止时钟回拨/乱序把桶开回过去 */
    private val lastBucket = HashMap<String, Long>()

    /** 秒级价格采样的去重：symbol → 已写入的秒桶（同一秒只留一条） */
    private val lastSecBucket = HashMap<String, Long>()

    /** 上次裁剪秒级采样的时刻（节流，避免每次 flush 都 delete） */
    @Volatile
    private var lastSecTrimAt = 0L

    /** 上一次看到的 24h 累计成交额：价格柱的成交量靠它差分 */
    private val lastQv = HashMap<String, Double>()

    /** 上一次写入的资金费率：8h 才变一次，避免每 3 分钟重复写 */
    private val lastFunding = HashMap<String, Double>()

    /** DB 就绪信号：设置页 stats() 在 IO 线程等它，避免永久显示“未初始化” */
    private val dbReady = CountDownLatch(1)

    @Volatile
    private var dbFailed = false

    @Volatile
    private var lastCompactAt = 0L

    /** 下一次允许尝试压缩的时刻（失败退避，防止定时任务把失败打成死循环） */
    @Volatile
    private var nextCompactAt = 0L

    @Volatile
    private var flushQueued = false

    /** 行数缓存：写盘/压缩会改行数，用它避免 stats() 每次全表 COUNT(*) */
    @Volatile
    private var countCache: Pair<Long, Long>? = null

    @Volatile
    private var countDirty = true

    fun init(context: Context) {
        if (exec != null) return
        appCtx = context.applicationContext
        exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, THREAD).apply { isDaemon = true }
        }
        exec!!.scheduleWithFixedDelay(
            {
                safe { flush() }
                // 压缩原来只在启动时检查一次：服务常驻不重启就永远不压缩，
                // 45 天 / 365 天的保留策略形同虚设。这里每 1.5 秒探一次，
                // 平时只读一个 volatile 就返回，真正干活最多一天一次。
                safe { compactIfDue() }
            }, FLUSH_MS, FLUSH_MS, TimeUnit.MILLISECONDS
        )
        openDb(0)
        Log.i(TAG, "init")
    }

    /**
     * 打开 DB。失败不能永久静默：30 秒后重试，最多 20 次（约 10 分钟）。
     * 磁盘满/被占用这类问题是临时的，重试比“一次失败就放弃”更符合预期。
     */
    private fun openDb(attempt: Int) {
        val e = exec ?: return
        e.execute {
            try {
                if (db != null) {
                    dbReady.countDown()
                    return@execute
                }
                val app = appCtx ?: return@execute
                val h = helper ?: Helper(app).also { helper = it }
                val d = h.writableDatabase
                // PRAGMA 返回结果集，execSQL 会抛 "Queries can be performed..."，
                // 必须走 rawQuery；否则这里一异常，db 永远是 null，整条链路静默失效
                d.rawQuery("PRAGMA busy_timeout=3000", null).use { it.moveToFirst() }
                db = d
                dbFailed = false
                lastCompactAt = readState(d, "last_compact")?.toLongOrNull() ?: 0L
                dbReady.countDown()
                flush()
                compactIfDue()
                Log.i(TAG, "db ready")
            } catch (ex: Exception) {
                Log.w(TAG, "open db failed (attempt $attempt)", ex)
                dbFailed = true
                try {
                    helper?.close()
                } catch (ignored: Exception) {
                }
                helper = null
                db = null
                if (attempt < 20) {
                    try {
                        exec?.schedule({ openDb(attempt + 1) }, 30, TimeUnit.SECONDS)
                    } catch (ignored: Exception) {
                    }
                }
            }
        }
    }

    /** 等 DB 就绪，最多 [ms]；只在 IO 线程调用（stats/export） */
    private fun awaitReady(ms: Long) {
        if (db != null) return
        try {
            dbReady.await(ms, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ---------------- 写入入口 ----------------

    /** 记录一个 5m 标量（同一桶内后写覆盖先写） */
    fun record(symbol: String, metric: String, ts: Long, value: Double) {
        if (symbol.isBlank() || metric.isBlank() || !value.isFinite()) return
        val t = if (ts > 0L) ts else System.currentTimeMillis()
        val sym = symbol.uppercase()
        val b = MarketHistoryCore.bucket(t, MarketHistoryCore.M5)
        val row = SnapRow(sym, metric, b, value)
        synchronized(lock) {
            // 同一 metric 的旧采样（延迟到达）不能覆盖新值
            val k = sym + "|" + metric
            val last = lastRawTs[k]
            if (last != null && t < last) {
                // 小幅乱序：丢弃
                if (last - t <= ROLLBACK_TOL_MS) return
                // 大跨度倒退只能是时钟被回拨：重置基线，否则之后所有采样都会被永久丢弃
                Log.w(TAG, "clock rolled back ${(last - t) / 1000}s, reset $k")
            }
            lastRawTs[k] = t
            snaps[key(row)] = row
            if (snaps.size + bars.size >= MAX_PENDING) maybeFlushLocked()
        }
    }

    /**
     * 价格 tick：聚合成 5m OHLC，桶切换时把上一根落库。
     *
     * [quoteVolume] 是行情源的**24h 累计成交额**，不是区间成交额：靠前后两次差分
     * 得到本桶成交量。传 0 表示该源不提供，此时成交量留 0，不影响 OHLC。
     */
    fun onPrice(symbol: String, price: Double, ts: Long, quoteVolume: Double = 0.0) {
        if (symbol.isBlank() || !price.isFinite() || price <= 0.0) return
        val t = if (ts > 0L) ts else System.currentTimeMillis()
        val b = MarketHistoryCore.bucket(t, MarketHistoryCore.M5)
        val sym = symbol.uppercase()
        // 秒级采样给行情卡走势线用（1 秒 / 1 分钟间隔的初始化），与下面的 5m 聚合互不影响
        recordSecondPrice(sym, price, t)
        var closed: BarRow? = null
        synchronized(lock) {
            // 时钟回拨 / 乱序旧 tick：小幅倒退直接丢；大跨度倒退说明时钟被改，
            // 必须丢掉旧聚合器重建，否则 onPrice 之后再也不写任何一根 5m 柱
            val last = lastBucket[sym] ?: -1L
            if (b < last) {
                if (last - b <= ROLLBACK_TOL_MS) return
                Log.w(TAG, "price clock rolled back ${(last - b) / 60_000}min, reset $sym")
                priceAgg.remove(sym)
                lastBucket.remove(sym)
            }

            // 24h 累计成交额差分。负值 = 24h 窗口回卷，丢弃这一次增量
            var dq = 0.0
            if (quoteVolume.isFinite() && quoteVolume > 0.0) {
                val prevQv = lastQv[sym]
                if (prevQv != null && quoteVolume >= prevQv) {
                    val delta = quoteVolume - prevQv
                    // 单笔增量接近 24h 总量的 10%，只可能是换了数据源或现货↔合约，
                    // 不是真实成交。丢掉这一笔；lastQv 已更新，下一笔起恢复。
                    if (prevQv > 0.0 && delta > prevQv * 0.10) {
                        Log.w(
                            TAG,
                            "price volume jump ${(delta / prevQv * 100).toInt()}%, reset $sym"
                        )
                    } else {
                        dq = delta
                    }
                }
                lastQv[sym] = quoteVolume
            }

            val prev = priceAgg[sym]
            if (prev == null) {
                priceAgg[sym] = MarketHistoryCore.Agg(b, price, price, price, price).also { it.addVolume(dq) }
                lastBucket[sym] = b
            } else if (b > prev.bucket) {
                closed = prev.toBar(sym, MarketHistoryCore.METRIC_PRICE, "5m")
                priceAgg[sym] = MarketHistoryCore.Agg(b, price, price, price, price).also { it.addVolume(dq) }
                lastBucket[sym] = b
            } else {
                prev.offer(price)
                prev.addVolume(dq)
            }
            val c = closed
            if (c != null) {
                bars[key(c)] = c
                // 刚收盘的柱子立刻进内存环：按柱判定的策略（唐奇安）要在这一拍就能看到，
                // 不能等 1.5 秒后的批量落盘，更不能回表查
                BarWindow.onClosed(sym, c)
                if (snaps.size + bars.size >= MAX_PENDING) maybeFlushLocked()
            }
        }
    }

    /**
     * 切换现货/合约或价格源后调用：丢掉该币种的 5m 聚合器与 24h 成交额基线。
     *
     * 现货与合约、Gate 与币安的 24h 累计成交额量级不同。不重置的话，
     * 切换后第一笔 tick 的差分可能是一笔巨额增量，造出假的放量柱，
     * 进而误触发 VOLUME_SURGE（默认 8 倍）。
     */
    fun resetPriceBaseline(symbol: String) {
        if (symbol.isBlank()) return
        val sym = symbol.uppercase()
        synchronized(lock) {
            lastQv.remove(sym)
            priceAgg.remove(sym)
            lastBucket.remove(sym)
        }
        // 现货/合约的价格柱不是一条曲线，缓冲必须一起清：拼起来会出现
        // 几十个点的假跳空，唐奇安会立刻报一个不存在的突破
        BarWindow.clear(sym)
    }

    /**
     * 读取某币最近 [limit] 根**已收盘**的 5m 价格柱（按时间升序）。
     *
     * 只给 [BarWindow] 冷启动回填用，回调在 MarketHistory 自己的单线程执行器上，
     * 调用方不要在主线程等它。库还没就绪时返回空列表，由调用方隔一段时间重试。
     */
    fun readPriceBars(symbol: String, limit: Int, cb: (List<BarRow>) -> Unit) {
        if (symbol.isBlank() || limit <= 0) {
            cb(emptyList())
            return
        }
        val ex = exec ?: run {
            cb(emptyList())
            return
        }
        val sym = symbol.uppercase()
        ex.execute {
            val out = ArrayList<BarRow>(limit)
            try {
                awaitReady(3_000)
                val d = db
                if (d == null) {
                    cb(emptyList())
                    return@execute
                }
                d.rawQuery(
                    "SELECT ts,o,h,l,c,v FROM bar WHERE symbol=? AND metric=? AND interval='5m' " +
                        "ORDER BY ts DESC LIMIT ?",
                    arrayOf(sym, MarketHistoryCore.METRIC_PRICE, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            BarRow(
                                sym,
                                MarketHistoryCore.METRIC_PRICE,
                                "5m",
                                c.getLong(0),
                                c.getDouble(1),
                                c.getDouble(2),
                                c.getDouble(3),
                                c.getDouble(4),
                                c.getDouble(5)
                            )
                        )
                    }
                }
                out.reverse()
            } catch (e: Exception) {
                // 读数失败只影响冷启动那一段（缓冲会从新柱开始攒），不能让它把写线程打挂
                Log.w(TAG, "read bars failed: $sym", e)
            }
            cb(out)
        }
    }

    /**
     * 秒级价格采样：同一秒只留一条，直接按秒桶落 [MarketHistoryCore.METRIC_PRICE_1S]。
     *
     * 不能走 [record]：record 会把 ts 归到 5m 桶，秒级粒度就没了。
     * 只在价格 tick 里调用，量级 = 币种数 × 1 条/秒，由 [maybeTrimSecondPrices] 收口。
     */
    private fun recordSecondPrice(sym: String, price: Double, ts: Long) {
        val sec = ts / 1000L
        synchronized(lock) {
            val last = lastSecBucket[sym]
            // 同秒去重；更早的秒一律丢弃。onPrice 的时钟回拨处理在下面，
            // 这里先写就会让乱序/回拨的旧 tick 用过期价覆盖已经落好的秒桶。
            if (last != null && sec <= last) return
            lastSecBucket[sym] = sec
            val row = SnapRow(sym, MarketHistoryCore.METRIC_PRICE_1S, sec * 1000L, price)
            snaps[key(row)] = row
            if (snaps.size + bars.size >= MAX_PENDING) maybeFlushLocked()
        }
    }

    /** 秒级采样只留最近 [SEC_KEEP_MS]；10 分钟节流，避免每次 flush 都 delete。 */
    private fun maybeTrimSecondPrices(d: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        if (now - lastSecTrimAt < 10 * 60_000L) return
        lastSecTrimAt = now
        // snap 的主键是 (symbol, metric, ts)：只按 metric+ts 删用不上主键前缀，
        // 会全表扫一遍——而这张表还存着 45 天的 OI / mark 等其他指标。
        // 按采样过的 symbol 逐个删，走主键前缀，代价与秒级行数成正比。
        val syms = synchronized(lock) { ArrayList(lastSecBucket.keys) }
        val cutoff = (now - SEC_KEEP_MS).toString()
        try {
            for (sym in syms) {
                d.delete(
                    "snap", "symbol=? AND metric=? AND ts < ?",
                    arrayOf(sym, MarketHistoryCore.METRIC_PRICE_1S, cutoff)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "trim second prices failed: ${e.message}")
        }
    }

    /**
     * 读取某币最近 [limit] 条**秒级**价格采样（按时间升序）。
     *
     * 给行情卡迷你走势线的 1 秒 / 1 分钟初始化用；回调在 MarketHistory 自己的
     * 单线程执行器上，调用方不要在主线程等它。库没就绪时返回空列表。
     */
    fun readPriceSeconds(symbol: String, limit: Int, cb: (List<SnapRow>) -> Unit) {
        if (symbol.isBlank() || limit <= 0) {
            cb(emptyList())
            return
        }
        val ex = exec ?: run {
            cb(emptyList())
            return
        }
        val sym = symbol.uppercase()
        ex.execute {
            val out = ArrayList<SnapRow>(limit)
            try {
                awaitReady(3_000)
                val d = db
                if (d == null) {
                    cb(emptyList())
                    return@execute
                }
                d.rawQuery(
                    "SELECT ts,value FROM snap WHERE symbol=? AND metric=? ORDER BY ts DESC LIMIT ?",
                    arrayOf(sym, MarketHistoryCore.METRIC_PRICE_1S, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(SnapRow(sym, MarketHistoryCore.METRIC_PRICE_1S, c.getLong(0), c.getDouble(1)))
                    }
                }
                out.reverse()
            } catch (e: Exception) {
                Log.w(TAG, "read second prices failed: $sym", e)
            }
            cb(out)
        }
    }

    /**
     * OI 采样（OiPoller 每 60 秒一次）。
     *
     * 口径按来源分开落库（[MarketHistoryCore.OiCaliber]）：
     * - `oi_binance` 币安单所（2026-11-26 起的当前口径，BTC ≈8.4B）
     * - `oi_agg`     八家合计（v2.2 ~ 11-26，BTC ≈27B），保留不再新增
     * - `oi_gate`    Gate 单所兜底（≈2.26B）
     *
     * 三套量级差几倍，**绝不能同名**：同名会在换版/换源的接缝处出现断崖，
     * 静默污染用户导出的 bars.db 研究数据。
     */
    fun onOi(
        symbol: String,
        oiCoin: Double,
        oiUsd: Double,
        mark: Double,
        ts: Long,
        caliber: MarketHistoryCore.OiCaliber = MarketHistoryCore.OiCaliber.AGG
    ) {
        val (oiMetric, coinMetric, markMetric) = MarketHistoryCore.oiMetricNamesOf(caliber)
        if (oiUsd > 0.0) record(symbol, oiMetric, ts, oiUsd)
        if (oiCoin > 0.0) record(symbol, coinMetric, ts, oiCoin)
        if (mark > 0.0) record(symbol, markMetric, ts, mark)
    }

    /**
     * 多空结构（Gate contract_stats）。
     *
     * 注意：**不写 oi**。Gate 的 open_interest_usd 与 OiPoller 的「币数 × 标记价」
     * 是同一口径（单边），但**来源不同**：这里是 contract_stats（Gate 自家统计），
     * 那边是八家聚合。两条线混进同一个 metric 会让 5m 柱在两个来源之间来回跳。
     * 同时它也是 Gate 的人群，与币安序列不同源，故全部带 `_gate`。
     */
    fun onLongShort(
        symbol: String,
        lsAll: Double,
        lsTop: Double,
        taker: Double,
        ts: Long
    ) {
        if (lsAll > 0.0) record(symbol, MarketHistoryCore.METRIC_LS_ALL_GATE, ts, lsAll)
        if (lsTop > 0.0) record(symbol, MarketHistoryCore.METRIC_LS_TOP_GATE, ts, lsTop)
        if (taker > 0.0) record(symbol, MarketHistoryCore.METRIC_TAKER_GATE, ts, taker)
    }

    /** 资金费率：统一存**小数比例**（0.0001 = 0.01%），与 PC 端 bars.db 对齐 */
    fun onFunding(symbol: String, fraction: Double, ts: Long) {
        if (!fraction.isFinite()) return
        val sym = symbol.uppercase()
        // 8 小时才结算一次，而 FundingApi 每 3 分钟刷一次：值没变就不写，
        // 否则 45 天能攒出 10 万条完全重复的快照
        synchronized(lock) {
            val prev = lastFunding[sym]
            if (prev != null && kotlin.math.abs(prev - fraction) < 1e-12) return
            lastFunding[sym] = fraction
        }
        record(sym, MarketHistoryCore.METRIC_FUNDING, ts, fraction)
    }

    // ---------------- 落盘 ----------------

    private fun key(r: SnapRow) = r.symbol + "|" + r.metric + "|" + r.ts
    private fun key(r: BarRow) = r.symbol + "|" + r.metric + "|" + r.interval + "|" + r.ts

    private fun maybeFlushLocked() {
        // init 还没调用时没有执行器：只留在内存里等初始化，不能把 flushQueued 卡成 true
        val e = exec ?: return
        if (flushQueued) return
        flushQueued = true
        e.execute {
            try {
                flush()
            } finally {
                flushQueued = false
            }
        }
    }

    private fun flush() {
        val d = db
        if (d == null) {
            // 库打不开（损坏 / 磁盘满 / 降级安装）时不能只是 return：
            // snaps/bars 会只进不出 —— 8 币 × 7 指标 × 288 桶/天 ≈ 1.6 万条/天，
            // 一周就上百万个对象，最终 OOM 崩溃 → 前台服务重启 → 继续 OOM。
            // 这里按容量丢最旧的，保证内存有界（丢的是本地历史，比崩溃可控得多）。
            synchronized(lock) { trimOldestLocked(MAX_PENDING) }
            return
        }
        val s: List<SnapRow>
        val b: List<BarRow>
        synchronized(lock) {
            if (snaps.isEmpty() && bars.isEmpty()) return
            s = snaps.values.toList()
            b = bars.values.toList()
            snaps.clear()
            bars.clear()
        }
        try {
            d.beginTransaction()
            try {
                if (s.isNotEmpty()) {
                    val st = d.compileStatement(
                        "INSERT OR REPLACE INTO snap(symbol,metric,ts,value) VALUES(?,?,?,?)"
                    )
                    for (r in s) {
                        st.clearBindings()
                        st.bindString(1, r.symbol)
                        st.bindString(2, r.metric)
                        st.bindLong(3, r.ts)
                        st.bindDouble(4, r.value)
                        st.executeInsert()
                    }
                }
                if (b.isNotEmpty()) {
                    val st = d.compileStatement(
                        "INSERT OR REPLACE INTO bar(symbol,metric,interval,ts,o,h,l,c,v) VALUES(?,?,?,?,?,?,?,?,?)"
                    )
                    for (raw in b) {
                        // 5m 价格柱：与库里已有的同桶柱合并，避免 flushNow 写的 partial
                        // 在重启后被更短的 partial 覆盖，丢掉前半段的 open/high/low
                        val r = if (raw.metric == MarketHistoryCore.METRIC_PRICE &&
                            raw.interval == "5m"
                        ) merge5m(d, raw) else raw
                        st.clearBindings()
                        st.bindString(1, r.symbol)
                        st.bindString(2, r.metric)
                        st.bindString(3, r.interval)
                        st.bindLong(4, r.ts)
                        st.bindDouble(5, r.o)
                        st.bindDouble(6, r.h)
                        st.bindDouble(7, r.l)
                        st.bindDouble(8, r.c)
                        st.bindDouble(9, r.v)
                        st.executeInsert()
                    }
                }
                d.setTransactionSuccessful()
                countDirty = true
            } finally {
                d.endTransaction()
            }
            // 秒级采样量大，单独按 6 小时裁剪（节流在方法里）
            maybeTrimSecondPrices(d)
        } catch (e: Exception) {
            Log.w(TAG, "flush failed: ${e.message}")
            // 写失败不能把这一批直接扔掉：回填，下次再试（限上限，防止内存无限涨）
            synchronized(lock) {
                for (r in s) snaps.putIfAbsent(key(r), r)
                for (r in b) bars.putIfAbsent(key(r), r)
                trimOldestLocked(MAX_PENDING * 2)
            }
        }
    }

    /**
     * 丢最旧的缓冲（调用方必须已持有 [lock]）。
     *
     * 两处在用：库不可用时按 MAX_PENDING 削峰；写失败回填后按 2×MAX_PENDING 削峰。
     */
    private fun trimOldestLocked(limit: Int) {
        while (snaps.size + bars.size > limit) {
            val si = snaps.keys.iterator()
            if (si.hasNext()) {
                si.next()
                si.remove()
                continue
            }
            val bi = bars.keys.iterator()
            if (bi.hasNext()) {
                bi.next()
                bi.remove()
            } else {
                break
            }
        }
    }

    /**
     * 合并同一 5m 桶的 partial 价格柱。
     *
     * 停止监控时 flushNow 会先写一根；重启后同一桶再写一根更短的。
     * 直接 REPLACE 会丢掉前半段的 open/high/low，这里按
     * 「保留旧 open、取最大 high、最小 low、新 close」合并。
     */
    private fun merge5m(d: SQLiteDatabase, r: BarRow): BarRow {
        val old = d.rawQuery(
            "SELECT o,h,l,c,v FROM bar WHERE symbol=? AND metric=? AND interval=? AND ts=?",
            arrayOf(r.symbol, r.metric, r.interval, r.ts.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                BarRow(
                    r.symbol, r.metric, r.interval, r.ts,
                    c.getDouble(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), c.getDouble(4)
                )
            } else {
                null
            }
        } ?: return r
        return MarketHistoryCore.mergeBar(old, r)
    }

    /** 把当前正在聚合的价格桶结算掉（Service 停止 / 进程退出前） */
    private fun closeAggs() {
        val out = ArrayList<BarRow>()
        synchronized(lock) {
            for ((sym, a) in priceAgg) {
                out.add(a.toBar(sym.uppercase(), MarketHistoryCore.METRIC_PRICE, "5m"))
            }
            priceAgg.clear()
            for (r in out) bars[key(r)] = r
        }
    }

    /**
     * 请求立即落盘。Service onDestroy、用户点「停止监控」时调用。
     *
     * **不等待**：这里通常在主线程，若压缩任务正忙，`Future.get()` 会把主线程
     * 卡到 ANR 阈值。周期刷盘只有 1.5 秒，最坏丢 1.5 秒数据，比界面卡死可接受。
     */
    fun flushNow() {
        val e = exec ?: return
        if (Thread.currentThread().name == THREAD) {
            closeAggs()
            flush()
            return
        }
        e.execute {
            try {
                closeAggs()
                flush()
            } catch (ex: Exception) {
                Log.w(TAG, "flushNow: ${ex.message}")
            }
        }
    }

    // ---------------- 压缩 / 保留 ----------------

    private fun compactIfDue() {
        val d = db ?: return
        val now = System.currentTimeMillis()
        // 失败后 1 小时内不再重试：否则 1.5 秒一次的定时任务会把失败压缩打成死循环
        if (now < nextCompactAt) return
        if (now - lastCompactAt < MarketHistoryCore.D1) return
        // 压缩前先把缓冲区写掉；压缩期间每处理完一组也会再 flush，
        // 避免长时间占着唯一的写线程让内存缓冲膨胀
        flush()
        try {
            val rawCut = MarketHistoryCore.cutoff(now, RAW_KEEP_MS)
            compactSnapsToH1(d, rawCut)
            d.delete("snap", "ts < ?", arrayOf(rawCut.toString()))

            compactBars(d, MarketHistoryCore.METRIC_PRICE, "5m", "1h", rawCut)
            d.delete("bar", "interval='5m' AND ts < ?", arrayOf(rawCut.toString()))

            val h1Cut = MarketHistoryCore.cutoff(now, H1_KEEP_MS)
            val metrics = ArrayList<String>()
            d.rawQuery("SELECT DISTINCT metric FROM bar WHERE interval='1h'", null).use { c ->
                while (c.moveToNext()) metrics.add(c.getString(0))
            }
            for (m in metrics) compactBars(d, m, "1h", "1d", h1Cut)
            d.delete("bar", "interval='1h' AND ts < ?", arrayOf(h1Cut.toString()))

            writeState(d, "last_compact", now.toString())
            countDirty = true
            lastCompactAt = now
            nextCompactAt = now + MarketHistoryCore.D1
            try {
                d.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            } catch (e: Exception) {
                // checkpoint 失败不影响数据
            }
            Log.i(TAG, "compact done")
        } catch (e: Exception) {
            Log.w(TAG, "compact failed", e)
            nextCompactAt = now + 3_600_000L
        }
    }

    /** 标量快照 → 1h OHLC（o=桶内首个值，c=桶内最后值） */
    private fun compactSnapsToH1(d: SQLiteDatabase, before: Long) {
        val groups = ArrayList<Pair<String, String>>()
        d.rawQuery(
            "SELECT DISTINCT symbol,metric FROM snap WHERE ts < ?",
            arrayOf(before.toString())
        ).use { c ->
            while (c.moveToNext()) groups.add(c.getString(0) to c.getString(1))
        }
        for ((sym, met) in groups) {
            val rows = ArrayList<Pair<Long, Double>>()
            d.rawQuery(
                "SELECT ts,value FROM snap WHERE symbol=? AND metric=? AND ts < ? ORDER BY ts",
                arrayOf(sym, met, before.toString())
            ).use { c ->
                while (c.moveToNext()) rows.add(c.getLong(0) to c.getDouble(1))
            }
            if (rows.isEmpty()) continue
            val out = ArrayList<BarRow>()
            var cur = -1L
            var o = 0.0
            var h = 0.0
            var l = 0.0
            var cl = 0.0
            for ((ts, v) in rows) {
                val b = MarketHistoryCore.bucket(ts, MarketHistoryCore.H1)
                if (b != cur) {
                    if (cur >= 0L) out.add(BarRow(sym, met, "1h", cur, o, h, l, cl))
                    cur = b
                    o = v
                    h = v
                    l = v
                    cl = v
                } else {
                    if (v > h) h = v
                    if (v < l) l = v
                    cl = v
                }
            }
            if (cur >= 0L) out.add(BarRow(sym, met, "1h", cur, o, h, l, cl))
            insertBars(d, out)
            flush()
        }
    }

    /** OHLC K 线降采样：5m→1h、1h→1d */
    private fun compactBars(
        d: SQLiteDatabase,
        metric: String,
        fromIv: String,
        toIv: String,
        before: Long
    ) {
        val rows = ArrayList<BarRow>()
        d.rawQuery(
            "SELECT symbol,ts,o,h,l,c,v FROM bar WHERE metric=? AND interval=? AND ts < ? ORDER BY symbol,ts",
            arrayOf(metric, fromIv, before.toString())
        ).use { c ->
            while (c.moveToNext()) {
                rows.add(
                    BarRow(
                        c.getString(0), metric, fromIv, c.getLong(1),
                        c.getDouble(2), c.getDouble(3), c.getDouble(4), c.getDouble(5),
                        c.getDouble(6)
                    )
                )
            }
        }
        if (rows.isEmpty()) return
        val size = if (toIv == "1d") MarketHistoryCore.D1 else MarketHistoryCore.H1
        val out = ArrayList<BarRow>()
        var sym = ""
        var cur = -1L
        var o = 0.0
        var h = 0.0
        var l = 0.0
        var cl = 0.0
        var vv = 0.0
        for (r in rows) {
            val b = MarketHistoryCore.bucket(r.ts, size)
            if (r.symbol != sym || b != cur) {
                if (cur >= 0L) out.add(BarRow(sym, metric, toIv, cur, o, h, l, cl, vv))
                sym = r.symbol
                cur = b
                o = r.o
                h = r.h
                l = r.l
                cl = r.c
                vv = r.v
            } else {
                if (r.h > h) h = r.h
                if (r.l < l) l = r.l
                cl = r.c
                vv += r.v
            }
        }
        if (cur >= 0L) out.add(BarRow(sym, metric, toIv, cur, o, h, l, cl, vv))
        insertBars(d, out)
        flush()
    }

    private fun insertBars(d: SQLiteDatabase, rows: List<BarRow>) {
        if (rows.isEmpty()) return
        // 同一根桶可能已在上一轮压缩里写过「前半段」：先把库里已有的读出来合并，
        // 直接 INSERT OR REPLACE 会把前半段的 open/high/low 整段冲掉。
        // 合并规则见 MarketHistoryCore.mergeBar（旧 open / max high / min low / 新 close）。
        val merged = ArrayList<BarRow>(rows.size)
        for ((k, group) in rows.groupBy { it.metric to it.interval }) {
            val old = HashMap<String, BarRow>()
            d.rawQuery(
                "SELECT symbol,ts,o,h,l,c,v FROM bar WHERE metric=? AND interval=? AND ts>=? AND ts<=?",
                arrayOf(
                    k.first, k.second,
                    group.minOf { it.ts }.toString(), group.maxOf { it.ts }.toString()
                )
            ).use { c ->
                while (c.moveToNext()) {
                    val b = BarRow(
                        c.getString(0), k.first, k.second, c.getLong(1),
                        c.getDouble(2), c.getDouble(3), c.getDouble(4), c.getDouble(5), c.getDouble(6)
                    )
                    old[b.symbol + "|" + b.ts] = b
                }
            }
            for (r in group) {
                val prev = old[r.symbol + "|" + r.ts]
                merged.add(if (prev != null) MarketHistoryCore.mergeBar(prev, r) else r)
            }
        }
        val st = d.compileStatement(
            "INSERT OR REPLACE INTO bar(symbol,metric,interval,ts,o,h,l,c,v) VALUES(?,?,?,?,?,?,?,?,?)"
        )
        d.beginTransaction()
        try {
            for (r in merged) {
                st.clearBindings()
                st.bindString(1, r.symbol)
                st.bindString(2, r.metric)
                st.bindString(3, r.interval)
                st.bindLong(4, r.ts)
                st.bindDouble(5, r.o)
                st.bindDouble(6, r.h)
                st.bindDouble(7, r.l)
                st.bindDouble(8, r.c)
                st.bindDouble(9, r.v)
                st.executeInsert()
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    // ---------------- 查询 / 统计 / 导出 ----------------

    fun stats(): String {
        // 设置页可能在 DB 还没打开时就进来：在 IO 线程等最多 2.5 秒，
        // 而不是立刻返回“未初始化”并永久停在那儿
        awaitReady(2_500)
        val d = db ?: return if (dbFailed) "初始化失败（将自动重试）" else "初始化中…"
        // COUNT(*) 是全表扫描：45 天后 snap 约 60 万行，设置页每进一次扫一遍会明显变卡。
        // 写盘/压缩后置脏，脏了才重算；平时直接用缓存。
        if (countDirty || countCache == null) {
            countCache = count(d, "snap") to count(d, "bar")
            countDirty = false
        }
        val cached = countCache ?: (0L to 0L)
        val n = cached.first
        val m = cached.second
        val bytes = try {
            val p = appCtx?.getDatabasePath(DB)
            if (p == null) {
                0L
            } else {
                // WAL 模式下 -wal 可能有几 MB，只算主文件会严重低估占用
                p.length() + File(p.path + "-wal").length() + File(p.path + "-shm").length()
            }
        } catch (e: Exception) {
            0L
        }
        val kb = bytes / 1024
        val size = if (kb < 1024) {
            "$kb KB"
        } else {
            String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0)
        }
        return "快照 $n 条 · K线 $m 条 · $size"
    }

    /** 导出 CSV（kind,symbol,metric,interval,ts,o,h,l,c,value），返回行数 */
    fun exportCsv(file: File, from: Long, to: Long): Int {
        file.parentFile?.mkdirs()
        return file.outputStream().buffered().use { exportCsv(it, from, to) }
    }

    /**
     * 一次「先把缓冲区写掉」的同步点。
     *
     * 导出跑在 IO 线程，等 2 秒不会 ANR；不冲的话最近 1.5 秒（最多 1500 条）
     * 的采样不在文件里——用户刚触发一条告警就导出，会发现文件里没有它。
     */
    private fun flushBlocking(ms: Long) {
        val e = exec ?: return
        if (Thread.currentThread().name == THREAD) {
            flush()
            return
        }
        try {
            e.submit { flush() }.get(ms, TimeUnit.MILLISECONDS)
        } catch (ex: Exception) {
            Log.w(TAG, "flushBlocking: ${ex.message}")
        }
    }

    /** 导出到流（ACTION_CREATE_DOCUMENT 用），不负责关闭调用方的流 */
    fun exportCsv(out: OutputStream, from: Long, to: Long): Int {
        awaitReady(2_500)
        flushBlocking(2_000)
        var n = 0
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        try {
            // 先写表头：即使 DB 未就绪/没有数据，交付的文件也不是 0 字节
            w.write("kind,symbol,metric,interval,ts,o,h,l,c,value\n")
            val d = db ?: return 0
            d.rawQuery(
                "SELECT symbol,metric,ts,value FROM snap WHERE ts>=? AND ts<? ORDER BY ts",
                arrayOf(from.toString(), to.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val v = c.getDouble(3)
                    w.write(
                        MarketHistoryCore.csvLine(
                            "snap", c.getString(0), c.getString(1), "", c.getLong(2),
                            v, v, v, v, v
                        )
                    )
                    w.write("\n")
                    n++
                }
            }
            d.rawQuery(
                "SELECT symbol,metric,interval,ts,o,h,l,c,v FROM bar WHERE ts>=? AND ts<? ORDER BY ts",
                arrayOf(from.toString(), to.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    // bar 行的 value 列原本空着，用来带走成交量：不导出等于白采
                    val vol = c.getDouble(8)
                    w.write(
                        MarketHistoryCore.csvLine(
                            "bar", c.getString(0), c.getString(1), c.getString(2), c.getLong(3),
                            c.getDouble(4), c.getDouble(5), c.getDouble(6), c.getDouble(7),
                            if (vol > 0.0) vol else ""
                        )
                    )
                    w.write("\n")
                    n++
                }
            }
        } finally {
            // 中途异常也要冲缓冲区，否则文件会被截断
            try {
                w.flush()
            } catch (ignored: Exception) {
            }
        }
        return n
    }

    private fun count(d: SQLiteDatabase, table: String): Long =
        d.rawQuery("SELECT COUNT(*) FROM $table", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    private fun readState(d: SQLiteDatabase, k: String): String? =
        d.rawQuery("SELECT v FROM state WHERE k=?", arrayOf(k)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun writeState(d: SQLiteDatabase, k: String, v: String) {
        d.execSQL("INSERT OR REPLACE INTO state(k,v) VALUES(?,?)", arrayOf(k, v))
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "task failed", e)
        }
    }

    private class Helper(context: Context) :
        SQLiteOpenHelper(context, DB, null, VER) {

        override fun onConfigure(db: SQLiteDatabase) {
            // WAL：读写不互相堵，批量写不会卡住界面查询
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS snap(" +
                    "symbol TEXT NOT NULL, metric TEXT NOT NULL, ts INTEGER NOT NULL," +
                    "value REAL NOT NULL, PRIMARY KEY(symbol,metric,ts))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS bar(" +
                    "symbol TEXT NOT NULL, metric TEXT NOT NULL, interval TEXT NOT NULL," +
                    "ts INTEGER NOT NULL, o REAL NOT NULL, h REAL NOT NULL," +
                    "l REAL NOT NULL, c REAL NOT NULL, v REAL NOT NULL DEFAULT 0," +
                    "PRIMARY KEY(symbol,metric,interval,ts))"
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS state(k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // v1 把 Gate 的持仓量/多空/taker 直接记成 oi/ls_all/taker，
                // 与 PC 端 bars.db 里的币安序列同名不同源（Gate BTC ≈ 2.26B，币安 ≈ 7.5B）。
                // v2 起带 `_gate` 后缀，这里把老数据改名，避免导入时混成一条。
                val rename = mapOf(
                    "oi" to MarketHistoryCore.METRIC_OI_GATE,
                    "oi_coin" to MarketHistoryCore.METRIC_OI_COIN_GATE,
                    "mark" to MarketHistoryCore.METRIC_MARK_GATE,
                    "ls_all" to MarketHistoryCore.METRIC_LS_ALL_GATE,
                    "ls_top" to MarketHistoryCore.METRIC_LS_TOP_GATE,
                    "taker" to MarketHistoryCore.METRIC_TAKER_GATE
                )
                for ((from, to) in rename) {
                    db.execSQL("UPDATE snap SET metric=? WHERE metric=?", arrayOf(to, from))
                    db.execSQL("UPDATE bar SET metric=? WHERE metric=?", arrayOf(to, from))
                }
            }
            if (oldVersion < 3) {
                // 价格柱补成交量列。默认 0 表示"这一根没采到量"——老数据无法回补，
                // 用 0 而不是 NULL，读取侧不必到处判空；图表本来就对 0 成交量不做特殊处理。
                db.execSQL("ALTER TABLE bar ADD COLUMN v REAL NOT NULL DEFAULT 0")
            }
        }
    }
}
