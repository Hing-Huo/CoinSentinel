package com.coinsentinel.oss.net

import android.os.Handler
import android.os.Looper
import com.coinsentinel.oss.engine.Backtest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * K 线：24 小时分时走势 + 1h / 4h / 24h 多周期涨跌幅。
 *
 * 现货走 `/api/v3/klines`，合约走 `/fapi/v1/klines`：
 * 美股代币（SNDKUSDT 等）只在币安合约市场上市，现货接口会返回 `-1121 Invalid symbol`；
 * 反过来也有只上现货、合约没有的币。走势弹窗先按用户配置的市场请求，失败自动转另一侧，
 * 并把成功的那一侧记下来，后续的分时/尾部刷新/图表都直接命中，不再重复试错。
 *
 * 只在用户主动点开某个币种时才请求，不做后台轮询，避免 N 个币种带来 N 倍流量。
 */
object KlineApi {

    /** 一次取 25 根：24 小时窗口 + 一根基准，首尾相减正好是 24h 涨跌 */
    private const val LIMIT = 25

    /**
     * [fetchTail] 单次允许请求的最大根数（v2.12.0）。
     *
     * 旧实现把 limit 硬夹在 20：K 线图只要 1–5 根，所以一直没暴露。但行情卡迷你走势线
     * 补缺口要一次取 48+ 根同周期 K 线，被静默截成 20 根后，48 个槽位里左边 28 个
     * 永远是空的——画出来就是「右侧一小段线，左侧大片空白」。
     * 币安 klines 单次上限 1500，取 200 足够覆盖 48 槽并留余量。
     */
    internal const val MAX_TAIL_LIMIT = 200

    data class Snapshot(
        val symbol: String,
        /** 收盘价序列，index 0 最早，最后一个是最新一根 */
        val closes: DoubleArray,
        val change1h: Double,
        val change4h: Double,
        val change24h: Double,
        val ts: Long,
        /**
         * 真实 24h 最高/最低。
         *
         * 原来写成 `closes.max()`——那是**收盘价**的极值，会把插针整段抹掉：
         * 一根 1h K 线最高冲到 81000、收在 80200，界面显示的「区间」只有 80200。
         * 接口第 3/4 列本来就是 high/low，没有理由不用。
         */
        val high: Double = 0.0,
        val low: Double = 0.0
    ) {
        val last: Double get() = closes.lastOrNull() ?: 0.0
    }

    private val main = Handler(Looper.getMainLooper())

    private val http: OkHttpClient = Http.derive {
        connectTimeout(8, TimeUnit.SECONDS)
        readTimeout(10, TimeUnit.SECONDS)
        // 没有总超时的话，一次卡住的连接会让回测/回看永远等不到回调，界面停在"取数中…"
        callTimeout(15, TimeUnit.SECONDS)
    }

    /**
     * symbol → 上一次成功取到 K 线的市场（true = 合约 `/fapi`，false = 现货 `/api/v3`）。
     *
     * 美股代币（SNDKUSDT 等）只在合约市场上市，现货接口返回 -1121；反过来也有只上
     * 现货的币。记住成功的一侧，后面的分时/尾部刷新/图表都不再先打一次必然失败的请求。
     */
    private val marketOf = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 尾部刷新在两个市场都失败后的静默期（symbol|interval → 截止时刻） */
    private val tailFailUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 按市场拼 K 线 URL。抽成纯函数便于单测：
     * 合约必须用 [SymbolAlias.futures] 展开 1000 前缀（PEPEUSDT → 1000PEPEUSDT），
     * 现货保持用户输入的原符号。
     */
    internal fun klineUrl(symbol: String, interval: String, limit: Int, futures: Boolean): String =
        if (futures) {
            RelayRouter.futures(
                "/fapi/v1/klines?symbol=${com.coinsentinel.oss.data.SymbolAlias.futures(symbol)}" +
                    "&interval=$interval&limit=$limit"
            )
        } else {
            RelayRouter.spot("/api/v3/klines?symbol=$symbol&interval=$interval&limit=$limit")
        }

    /** 币种被移除时清掉市场记忆，避免同名重新添加后沿用旧判断 */
    fun invalidateMarket(symbol: String) {
        val key = symbol.uppercase()
        marketOf.remove(key)
        tailFailUntil.keys.removeAll { it.startsWith("$key|") }
    }

    /** 解析失败返回 null，由调用方展示"暂时取不到" */
    fun fetch(symbol: String, preferFutures: Boolean = false, cb: (Snapshot?) -> Unit) {
        val key = symbol.uppercase()
        val first = marketOf[key] ?: preferFutures
        fetchOnMarket(symbol, first) { snap ->
            if (snap != null) {
                marketOf[key] = first
                cb(snap)
                return@fetchOnMarket
            }
            // 首选市场没有这个交易对：立刻试另一侧。
            // 美股代币只在合约、部分新币只在现货，用户不需要自己知道这件事。
            fetchOnMarket(symbol, !first) { other ->
                if (other != null) marketOf[key] = !first
                cb(other)
            }
        }
    }

    private fun fetchOnMarket(symbol: String, futures: Boolean, cb: (Snapshot?) -> Unit) {
        val url = klineUrl(symbol, "1h", LIMIT, futures)
        val req = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                .build()
        } catch (e: Exception) {
            main.post { cb(null) }
            return
        }

        try {
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    main.post { cb(null) }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val snap = try {
                        response.use { r ->
                            if (!r.isSuccessful) null
                            else parse(symbol, r.body?.string() ?: "")
                        }
                    } catch (e: Exception) {
                        null
                    }
                    main.post { cb(snap) }
                }
            })
        } catch (e: Exception) {
            main.post { cb(null) }
        }
    }

    /**
     * 币安 klines 返回数组的数组，单根格式：
     * [开盘时间, 开盘价, 最高价, 最低价, 收盘价, 成交量, 收盘时间, ...]
     */
    fun parse(symbol: String, body: String): Snapshot? {
        val t = body.trim()
        if (!t.startsWith("[")) return null
        val arr = JSONArray(t)
        if (arr.length() < 2) return null

        val closes = DoubleArray(arr.length())
        var hi = 0.0
        var lo = 0.0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: return null
            val c = row.optString(4, "").toDoubleOrNull() ?: return null
            closes[i] = c
            // 第 3/4 列是这一根的最高/最低；缺失时退回收盘价，至少不比原来差
            val h = row.optString(2, "").toDoubleOrNull() ?: c
            val l = row.optString(3, "").toDoubleOrNull() ?: c
            if (i == 0 || h > hi) hi = h
            if (i == 0 || l < lo || lo <= 0.0) lo = l
        }
        if (lo <= 0.0) lo = closes.minOrNull() ?: 0.0

        val last = closes[closes.size - 1]
        return Snapshot(
            symbol = symbol,
            closes = closes,
            change1h = pct(last, closes[closes.size - 2]),
            change4h = pct(last, closes[(closes.size - 5).coerceAtLeast(0)]),
            change24h = pct(last, closes[0]),
            ts = System.currentTimeMillis(),
            high = hi,
            low = lo
        )
    }

    private fun pct(now: Double, base: Double): Double =
        if (base > 0.0) (now - base) / base * 100.0 else 0.0

    /**
     * 合约历史单页查询。只请求一页并保留真实开盘价，供交易页自行向前分页与定位订单。
     * 网络、HTTP 或 JSON 失败都返回空列表，回调只在主线程执行一次。
     */
    fun fetchFuturesPage(
        symbol: String = "BTCUSDT",
        interval: String,
        limit: Int = 500,
        endTime: Long? = null,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val url = buildString {
            append(klineUrl(symbol, interval, limit.coerceIn(1, 1000), true))
            if (endTime != null) append("&endTime=").append(endTime)
        }
        val req = try {
            Request.Builder().url(url).header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT).build()
        } catch (e: Exception) {
            main.post { cb(emptyList()) }
            return
        }
        try {
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    main.post { cb(emptyList()) }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val rows = try {
                        response.use { r ->
                            if (r.isSuccessful) {
                                parseCandles(r.body?.string() ?: "").sortedBy { it.t }
                            } else {
                                emptyList()
                            }
                        }
                    } catch (e: Exception) {
                        emptyList()
                    }
                    main.post { cb(rows) }
                }
            })
        } catch (e: Exception) {
            main.post { cb(emptyList()) }
        }
    }

    // ---------------- 回测 / 回看用的 K 线序列 ----------------

    private val BASE: String get() = RelayRouter.spot("/api/v3/klines")

    /** 单次请求能拿多少根（币安接口硬上限） */
    private const val PAGE = 1000

    /**
     * 回测一次最多拉多少根。
     *
     * 5 分钟粒度下 60000 根 ≈ 208 天，单次约 6 MB、50 多页。
     * 内存（几万个 Candle ≈ 6 MB）和计算（千万级比较，零点几秒）
     * 手机都撑得住，卡的是网络往返，所以上面这一层用进度回调给用户交代。
     */
    private const val MAX_CANDLES = 60_000

    /** 翻页硬上限，防止参数被写坏时无限请求 */
    private const val MAX_PAGES = 70

    /** 合约 K 线缓存 2 小时：2h 粒度两根才出一根新数据，重拉纯浪费中继流量 */
    private const val FUT_CACHE_MS = 2 * 60 * 60_000L

    private val futCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<Backtest.Candle>>>()

    /**
     * 现货历史不够长时的兜底：走中继的合约 klines。
     *
     * 有一类币「合约先上、现货后上」。2026-11 实测 HYPE：现货 2h 只有 **484 根**
     * （2026-09-24 起），合约有 1100+ 根（2026-08-04 起）。现货不够 90 天时，
     * 插针 / 尾险两个指标会**静默消失**，用户只看到「波动 93」，
     * 分不清是没数据、还是功能坏了。
     *
     * 只在 [VolTracker] 判定现货不足时调用，绝大多数币不会走这条路。
     * 没配中继就返回空列表，调用方退回现货那一份并在界面提示「历史不足」，
     * 绝不拿 40 天样本硬算一个 90 天口径的尾险。
     */
    fun fetchCandlesFromFutures(
        symbol: String,
        total: Int,
        interval: String,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val key = symbol + "|" + interval
        futCache[key]?.let { (at, list) ->
            if (System.currentTimeMillis() - at < FUT_CACHE_MS) {
                cb(list)
                return
            }
        }
        val relay = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        if (relay.isEmpty()) {
            cb(emptyList())
            return
        }
        val futSymbol = com.coinsentinel.oss.data.SymbolAlias.futures(symbol)
        val limit = total.coerceIn(100, 1500)
        val url = "$relay/fapi/v1/klines?symbol=$futSymbol&interval=$interval&limit=$limit"
        try {
            http.newCall(Request.Builder().url(url).build()).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    android.util.Log.w("KlineApi", "fut klines fail $symbol: ${e.message}")
                    main.post { cb(emptyList()) }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    var out: List<Backtest.Candle> = emptyList()
                    try {
                        response.use { r ->
                            if (r.isSuccessful) {
                                val arr = JSONArray(r.body?.string() ?: "[]")
                                val list = ArrayList<Backtest.Candle>(arr.length())
                                for (i in 0 until arr.length()) {
                                    val a = arr.optJSONArray(i) ?: continue
                                    val t = a.optLong(0, 0L)
                                    val high = a.optDouble(2, 0.0)
                                    val low = a.optDouble(3, 0.0)
                                    val close = a.optDouble(4, 0.0)
                                    val qv = a.optDouble(7, 0.0)
                                    if (t <= 0L || close <= 0.0) continue
                                    list.add(Backtest.Candle(t, close, high, low, qv))
                                }
                                out = list
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("KlineApi", "fut klines parse $symbol: ${e.message}")
                    }
                    if (out.isNotEmpty()) futCache[key] = System.currentTimeMillis() to out
                    val payload = out
                    main.post { cb(payload) }
                }
            })
        } catch (e: Exception) {
            android.util.Log.w("KlineApi", "fut klines build $symbol: ${e.message}")
            main.post { cb(emptyList()) }
        }
    }

    /**
     * 图表专用：只取最近几根（**含未收盘那根**），不走 [KlineCache] 也不落盘。
     *
     * 为什么要单独开一个入口：回测必须用已收盘 K 线（未收盘那根的 high/low/close 还在变，
     * 拿去算收益就是错的），所以 [KlineCache.merge] 会剔除最后一根。但 K 线图恰恰需要它——
     * 4 小时周期下，剔除后图表要等满 4 小时才动一次：价格从 8000 跌到 7600，
     * 图上还停在 8000 那根已经收盘的柱子上。
     *
     * 不能直接把 merge 放宽：那根未收盘柱会写进磁盘缓存，回测再读到就是脏数据。
     * 所以图表走这条独立通道，每次只拉 1~5 根（几百字节），每 3 秒一次也不心疼。
     */
    fun fetchTail(
        symbol: String,
        interval: String,
        limit: Int,
        preferFutures: Boolean = false,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val key = symbol.uppercase()
        val failKey = key + "|" + interval
        if ((tailFailUntil[failKey] ?: 0L) > System.currentTimeMillis()) {
            // 两个市场都取不到（币已下架 / 符号不存在）：3 秒一次的刷新别再双倍空打，
            // 静默一分钟再试；用户切周期或重新打开会立刻重新尝试
            cb(emptyList())
            return
        }
        val first = marketOf[key] ?: preferFutures
        fetchTailOnMarket(symbol, interval, limit, first) { list ->
            if (list.isNotEmpty()) {
                marketOf[key] = first
                cb(list)
                return@fetchTailOnMarket
            }
            fetchTailOnMarket(symbol, interval, limit, !first) { other ->
                if (other.isNotEmpty()) {
                    marketOf[key] = !first
                    cb(other)
                } else {
                    tailFailUntil[failKey] = System.currentTimeMillis() + 60_000L
                    cb(emptyList())
                }
            }
        }
    }

    /**
     * 迷你走势线专用（v2.12.1）：按**指定市场**取最近 [limit] 根 K 线。
     *
     * 与 [fetchTail] 的区别是不读 [marketOf] 记忆：走势线必须与行情卡上的价格同市场
     * （用户切了现货/合约，K 线也要跟着切），否则最后一段实时价与历史 K 线不同源，
     * 接缝处会多出一个实际不存在的跳空。指定市场取不到时才回退另一侧。
     */
    fun fetchTailPinned(
        symbol: String,
        interval: String,
        limit: Int,
        futures: Boolean,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val key = symbol.uppercase()
        val failKey = key + "|" + interval
        if ((tailFailUntil[failKey] ?: 0L) > System.currentTimeMillis()) {
            cb(emptyList())
            return
        }
        fetchTailOnMarket(symbol, interval, limit, futures) { list ->
            if (list.isNotEmpty()) {
                cb(list)
                return@fetchTailOnMarket
            }
            fetchTailOnMarket(symbol, interval, limit, !futures) { other ->
                if (other.isNotEmpty()) {
                    cb(other)
                } else {
                    tailFailUntil[failKey] = System.currentTimeMillis() + 60_000L
                    cb(emptyList())
                }
            }
        }
    }

    private fun fetchTailOnMarket(
        symbol: String,
        interval: String,
        limit: Int,
        futures: Boolean,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        // 上限必须是 MAX_TAIL_LIMIT：写死 20 会把走势线补缺口要的 50 根截成 20 根
        val n = limit.coerceIn(1, MAX_TAIL_LIMIT)
        val url = klineUrl(symbol, interval, n, futures)
        try {
            http.newCall(Request.Builder().url(url).build()).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    android.util.Log.w("KlineApi", "tail fail $symbol: ${e.message}")
                    main.post { cb(emptyList()) }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    var out: List<Backtest.Candle> = emptyList()
                    try {
                        response.use { r ->
                            if (r.isSuccessful) {
                                val arr = JSONArray(r.body?.string() ?: "[]")
                                val list = ArrayList<Backtest.Candle>(arr.length())
                                for (i in 0 until arr.length()) {
                                    val a = arr.optJSONArray(i) ?: continue
                                    val t = a.optLong(0, 0L)
                                    val high = a.optDouble(2, 0.0)
                                    val low = a.optDouble(3, 0.0)
                                    val close = a.optDouble(4, 0.0)
                                    val qv = a.optDouble(7, 0.0)
                                    if (t <= 0L || close <= 0.0) continue
                                    list.add(Backtest.Candle(t, close, high, low, qv))
                                }
                                out = list
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("KlineApi", "tail parse $symbol: ${e.message}")
                    }
                    val payload = out
                    main.post { cb(payload) }
                }
            })
        } catch (e: Exception) {
            main.post { cb(emptyList()) }
        }
    }

    /**
     * 拉一段 K 线用于回测（走 [KlineCache]，重复回测同一币种只补最后一小段）。
     *
     * 单次接口上限 1000 根，所以内部按 endTime 往前翻页。早先写死 3 页（≈10 天），
     * 用户抱怨"样本太短、看不出阈值好坏"——统计意义上 7 天确实太薄，
     * 一条每天触发一次的条件也只能拿到个位数样本。
     *
     * 结果按时间升序返回；拿不满就返回已有的部分，不编造数据。
     */
    fun fetchCandles(
        symbol: String,
        total: Int,
        interval: String = "5m",
        onProgress: ((loaded: Int, want: Int) -> Unit)? = null,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val want = total.coerceIn(100, MAX_CANDLES)
        KlineCache.load(symbol, interval, intervalSec(interval), want, onProgress, cb)
    }

    /**
     * 走势图专用：按市场拉 K 线，首选市场没有数据时自动转另一侧。
     *
     * 与 [fetchCandles] 分开是刻意的：回测 / 波动率路径必须严格区分现货与合约口径
     * （[VolTracker] 的 90 天样本、尾险参数都按现货标定），不能因为走势图能自动回退
     * 就把回测也悄悄换成合约数据。这里只服务图表。
     */
    fun fetchChartCandles(
        symbol: String,
        total: Int,
        interval: String,
        preferFutures: Boolean,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val key = symbol.uppercase()
        val want = total.coerceIn(100, MAX_CANDLES)
        val first = marketOf[key] ?: preferFutures
        if (first) {
            fetchCandlesFromFutures(symbol, total, interval) fut@{ fut ->
                if (fut.isNotEmpty()) {
                    marketOf[key] = true
                    cb(fut)
                    return@fut
                }
                KlineCache.load(symbol, interval, intervalSec(interval), want, null) spot@{ spot ->
                    if (spot.isNotEmpty()) marketOf[key] = false
                    cb(spot)
                }
            }
        } else {
            KlineCache.load(symbol, interval, intervalSec(interval), want, null) spot@{ spot ->
                if (spot.isNotEmpty()) {
                    marketOf[key] = false
                    cb(spot)
                    return@spot
                }
                fetchCandlesFromFutures(symbol, total, interval) fut@{ fut ->
                    if (fut.isNotEmpty()) marketOf[key] = true
                    cb(fut)
                }
            }
        }
    }

    /** 粒度 → 秒。认不出来按 5 分钟处理，回测会把未收盘那根剔掉，不会算错 */
    fun intervalSec(interval: String): Int = when (interval) {
        "1m" -> 60
        "5m" -> 300
        "15m" -> 900
        "30m" -> 1_800
        "1h" -> 3_600
        "2h" -> 7_200
        "4h" -> 14_400
        "1d" -> 86_400
        else -> 300
    }

    /** 供缓存层调用：从「够长的历史」往前翻 want 根 */
    internal fun fetchBefore(
        symbol: String,
        interval: String,
        want: Int,
        onProgress: ((Int, Int) -> Unit)?,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val out = ArrayList<Backtest.Candle>(minOf(want, 20_000))
        var remaining = want
        var endTime = 0L
        var pages = 0

        fun finish() {
            val sorted = out.sortedBy { it.t }
            main.post { cb(sorted) }
        }

        fun page() {
            if (remaining <= 0 || pages >= MAX_PAGES) {
                finish()
                return
            }
            pages++
            val limit = minOf(PAGE, remaining)
            val url = buildString {
                append(BASE).append("?symbol=").append(symbol)
                append("&interval=").append(interval).append("&limit=").append(limit)
                if (endTime > 0) append("&endTime=").append(endTime)
            }
            val loadedBefore = out.size
            onProgress?.let { p -> main.post { p(loadedBefore, want) } }
            try {
                http.newCall(Request.Builder().url(url).header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT).build())
                    .enqueue(object : okhttp3.Callback {
                        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                            main.post { cb(out.sortedBy { it.t }) }
                        }

                        override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                            val rows = try {
                                response.use { r ->
                                    if (r.isSuccessful) parseCandles(r.body?.string() ?: "") else emptyList()
                                }
                            } catch (e: Exception) {
                                emptyList()
                            }
                            if (rows.isEmpty()) {
                                main.post { cb(out.sortedBy { it.t }) }
                                return
                            }
                            out.addAll(rows)
                            remaining -= rows.size
                            endTime = rows.minOf { it.t } - 1
                            page()
                        }
                    })
            } catch (e: Exception) {
                main.post { cb(out.sortedBy { it.t }) }
            }
        }
        page()
    }

    /**
     * 供缓存层调用：从 [fromT] 往后补齐到最新。
     *
     * 磁盘上已经有完整历史时只走这条路径——通常 1~2 页就够，
     * 比全量重拉 26 页省掉九成以上的流量。
     */
    internal fun fetchSince(
        symbol: String,
        interval: String,
        fromT: Long,
        cb: (List<Backtest.Candle>) -> Unit
    ) {
        val out = ArrayList<Backtest.Candle>(1024)
        var startTime = fromT
        var lastMax = fromT
        var pages = 0

        fun finish() {
            val sorted = out.sortedBy { it.t }
            main.post { cb(sorted) }
        }

        fun page() {
            // 增量正常只有一两页；给个硬上限，防止币安异常返回把这里变成死循环
            if (pages >= 12) {
                finish()
                return
            }
            pages++
            val url = buildString {
                append(BASE).append("?symbol=").append(symbol)
                append("&interval=").append(interval).append("&limit=").append(PAGE)
                append("&startTime=").append(startTime)
            }
            try {
                http.newCall(Request.Builder().url(url).header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT).build())
                    .enqueue(object : okhttp3.Callback {
                        override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                            finish()
                        }

                        override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                            val rows = try {
                                response.use { r ->
                                    if (r.isSuccessful) parseCandles(r.body?.string() ?: "") else emptyList()
                                }
                            } catch (e: Exception) {
                                emptyList()
                            }
                            if (rows.isEmpty()) {
                                finish()
                                return
                            }
                            val maxT = rows.maxOf { it.t }
                            // 没有前进就停：否则同一窗口会被反复请求，把接口打挂
                            if (maxT <= lastMax) {
                                finish()
                                return
                            }
                            out.addAll(rows)
                            lastMax = maxT
                            startTime = maxT + 1
                            // 不够一页说明已经追到最新
                            if (rows.size < PAGE) {
                                finish()
                                return
                            }
                            page()
                        }
                    })
            } catch (e: Exception) {
                finish()
            }
        }
        page()
    }

    /** 解析 klines 数组；解析不出就返回空列表 */
    fun parseCandles(body: String): List<Backtest.Candle> {
        val t = body.trim()
        if (!t.startsWith("[")) return emptyList()
        return try {
            val arr = JSONArray(t)
            val out = ArrayList<Backtest.Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                val ts = row.optLong(0, 0L)
                val open = row.optString(1, "").toDoubleOrNull() ?: 0.0
                val high = row.optString(2, "").toDoubleOrNull() ?: continue
                val low = row.optString(3, "").toDoubleOrNull() ?: continue
                val close = row.optString(4, "").toDoubleOrNull() ?: continue
                val qv = row.optString(7, "0").toDoubleOrNull() ?: 0.0
                if (close <= 0.0) continue
                out.add(Backtest.Candle(ts, close, high, low, qv, open))
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 拉某时刻之后的 1 分钟收盘价，用于「告警触发后涨跌」的回看。
     *
     * 只取 40 根（40 分钟）就够覆盖 +5 / +30 分钟两个点，流量很小。
     */
    fun fetchAfter(symbol: String, startMs: Long, cb: (List<Backtest.Candle>) -> Unit) {
        val url = "$BASE?symbol=$symbol&interval=1m&startTime=$startMs&limit=40"
        try {
            http.newCall(Request.Builder().url(url).header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT).build())
                .enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        main.post { cb(emptyList()) }
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val rows = try {
                            response.use { r ->
                                if (r.isSuccessful) parseCandles(r.body?.string() ?: "") else emptyList()
                            }
                        } catch (e: Exception) {
                            emptyList()
                        }
                        main.post { cb(rows) }
                    }
                })
        } catch (e: Exception) {
            main.post { cb(emptyList()) }
        }
    }
}
