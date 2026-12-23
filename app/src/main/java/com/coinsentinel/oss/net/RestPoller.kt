package com.coinsentinel.oss.net

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.coinsentinel.oss.data.DataSourceState
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.SourceMode
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.data.Ticker
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * HTTP 轮询引擎。
 *
 * v1.38 起支持「每币种单独选合约/现货」：一轮里可能同时存在两条取价链路
 * （合约走中继批量、现货走行情源批量），两条都完成后才推进下一轮，
 * 所以 1 秒刷新下也不会出现某一类币种被另一类拖慢或覆盖。
 */
class RestPoller(
    private val onTicker: (Ticker) -> Unit,
    private val onState: (connected: Boolean, message: String) -> Unit,
    private val onFailStreak: (Int) -> Unit
) {
    companion object {
        private const val TAG = "RestPoller"

        /**
         * 连续失败几轮才换源。原来是 2 轮（约 8 秒），一次网络抖动就足以把币安换掉；
         * 币安有 5 个候选 IP，真正连通失败通常是 3 轮以上。
         */
        private const val SOURCE_SWITCH_AFTER = 3

        /** 币安是首选源，被拉黑也最多 60 秒，避免备用源长期顶替 */
        private const val PRIMARY_BLOCK_MAX_MS = 60_000L

        /** 落在备用源上时，每隔这么久试一次首选源能不能用 */
        private const val PRIMARY_RETRY_MS = 20_000L

        /**
         * 批量失败 → 降级逐币请求的冷却时间。
         *
         * 降级路径原本是「批量挂了 → 同一轮里再发 N 个逐币请求」。
         * N=12 时一轮就是 13 个请求；中继持续故障、1 秒轮询的话，
         * 就是 13 req/s 打在一个已经挂掉的端点上——典型的 retry storm。
         *
         * 加上冷却后：批量失败的那一轮仍然走降级（保证有数据），
         * 但紧接着的几轮不再重复扇出，把请求量压回「一轮一批」。
         */
        const val FALLBACK_COOLDOWN_MS = 15_000L

        /** 最近一次实际请求的详情，供网络诊断展示 */
        @Volatile
        var lastRequestInfo: String = "暂无记录"
            private set
    }

    private val main = Handler(Looper.getMainLooper())

    private val http: OkHttpClient = Http.derive {
        // vision 正常响应不到 1 秒，8 秒只是给坏 IP 白等；4 秒失败就换下一个 IP/源
        connectTimeout(4, TimeUnit.SECONDS)
        readTimeout(6, TimeUnit.SECONDS)
        // DNS/DoH 解析不在 connectTimeout 覆盖范围内，没有总超时兜底时
        // 一次卡死会让整轮停摆，界面长时间停在「开始取价…」
        callTimeout(10, TimeUnit.SECONDS)
    }

    @Volatile
    private var stopped = true

    /** 屏幕是否亮着：熄屏后自动降到至少 5 秒一轮，省电也省中继额度 */
    @Volatile
    private var screenOn = true

    private var symbols: List<String> = emptyList()

    /** 按每币种模式拆开的两组币种 */
    @Volatile
    private var futSymbols: List<String> = emptyList()

    @Volatile
    private var spotSymbols: List<String> = emptyList()

    /** 全局默认模式（未单独设置过的币种跟随它） */
    private var futures = false

    private var failStreak = 0
    private var sourceIdx = 0
    private var sourceFailStreak = 0

    /**
     * 上次「批量失败 → 兜底扇出」的时间戳，用于冷却。
     *
     * 覆盖两条兜底路径：现货批量失败后的逐币降级（[fallbackToEach]）、
     * 合约中继失败后的 Gate 兜底（[fetchGateFutures]）。中继持续故障 + 1 秒轮询时，
     * 两条路径各自扇出 N 个请求就是典型的 retry storm；共用同一个时间戳可以同时压住。
     * 取舍：两条链路同时故障时会互相压制 15 秒，但总量严格受控，优于各刷各的。
     */
    @Volatile
    private var lastFallbackAt = 0L

    @Volatile
    private var failReasonRaw = "连接失败"
    private var lastFailReason: String
        get() = com.coinsentinel.oss.data.RelayConfig.sanitize(failReasonRaw)
        set(value) { failReasonRaw = value }

    /** 本轮实际使用的行情源名字，用于健康档案的加加减减 */
    @Volatile
    private var currentSourceName: String = Sources.all.firstOrNull()?.name ?: ""

    /** 上一次被迫离开首选源的时间；用于「能切回来就切回来」 */
    private var leftPrimaryAt = 0L

    // ---- 两条链路独立调度 ----
    // 现货（vision）实测会间歇性丢包、单次卡 8–15 秒；合约走中继通常 200ms。
    // 旧版用「一轮等两条都完成」，现货一卡就把合约的刷新一起拖到 10 秒。
    // 现在各跑各的 tick，互不阻塞。
    private var spotInFlight = false
    private var futInFlight = false
    private var spotStartedAt = 0L
    private var futStartedAt = 0L

    @Volatile
    private var spotSeq = 0

    @Volatile
    private var futSeq = 0

    @Volatile
    private var spotLabel = ""

    @Volatile
    private var futLabel = ""

    /** 仅用于周期性日志，核对实际轮询频率 */
    private var roundCount = 0

    /**
     * 币安合约对 meme 币普遍使用 1000 前缀（PEPEUSDT → 1000PEPEUSDT）。
     * 别名表放在 [com.coinsentinel.oss.data.SymbolAlias]，行情/费率/洞察共用同一份。
     */
    private val missCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private val spotTick = object : Runnable {
        override fun run() {
            if (stopped || spotInFlight || spotSymbols.isEmpty()) return
            spotInFlight = true
            spotStartedAt = System.currentTimeMillis()
            fetchSpot(++spotSeq, spotSymbols)
        }
    }

    private val futTick = object : Runnable {
        override fun run() {
            if (stopped || futInFlight || futSymbols.isEmpty()) return
            futInFlight = true
            futStartedAt = System.currentTimeMillis()
            fetchFutures(++futSeq, futSymbols)
        }
    }

    fun start(symList: List<String>, useFutures: Boolean) {
        val normalized = symList.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (normalized.isEmpty()) return
        symbols = normalized
        futures = useFutures
        applyModes()
        stopped = false
        failStreak = 0
        sourceFailStreak = 0
        // 让还在飞的旧请求回调失效
        spotSeq++
        futSeq++
        spotInFlight = false
        futInFlight = false
        // 从第一个可用的源开始（跳过上次运行留下的拉黑名单）
        sourceIdx = SourceHealth.pick(Sources.all, 0)
        currentSourceName = Sources.all.getOrNull(sourceIdx)?.name ?: ""
        spotLabel = currentSourceName
        futLabel = futuresLabel()
        updatePriceLabel()
        onState(false, "开始取价…")
        main.removeCallbacks(spotTick)
        main.removeCallbacks(futTick)
        main.post(spotTick)
        main.post(futTick)
    }

    /**
     * 用户改了某个币种的合约/现货模式后调用：就地重算分组，不重置引擎、
     * 不清价格缓存，避免整屏闪一下空白。
     */
    fun reloadSymbols() {
        if (stopped) return
        val normalized = Store.symbols.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (normalized.isEmpty()) return
        symbols = normalized
        futures = Store.config.futures
        applyModes()
        updatePriceLabel()
        // 分组变了：立刻按新的分组各拉一次（在飞的请求完成时会自行续期）
        main.removeCallbacks(spotTick)
        main.removeCallbacks(futTick)
        main.post(spotTick)
        main.post(futTick)
    }

    fun stop() {
        stopped = true
        spotSeq++
        futSeq++
        main.removeCallbacks(spotTick)
        main.removeCallbacks(futTick)
    }

    /** 由 MonitorService 在屏幕亮灭时调用 */
    fun setScreenOn(on: Boolean) {
        screenOn = on
    }

    private fun applyModes() {
        val defaultFutures = futures
        futSymbols = symbols.filter { Store.isFutures(it, defaultFutures) }
        spotSymbols = symbols.filterNot { Store.isFutures(it, defaultFutures) }
    }

    private fun futuresLabel(): String {
        val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        return if (!SourceMode.priceViaRelay(Store.config.priceSource, base.isNotEmpty())) {
            "Gate合约"
        } else {
            "币安合约"
        }
    }

    /** 行情价格标签：混合模式下显示「币安合约 + Binance」这种组合 */
    private fun updatePriceLabel() {
        val parts = ArrayList<String>(2)
        if (spotSymbols.isNotEmpty()) {
            parts.add(if (customHost().isNotEmpty()) "中转" else spotLabel.ifEmpty { currentSourceName })
        }
        if (futSymbols.isNotEmpty()) {
            parts.add(futLabel.ifEmpty { futuresLabel() })
        }
        DataSourceState.spot = parts.joinToString(" + ")
    }

    private fun customHost(): String =
        if (com.coinsentinel.oss.data.RelayConfig.source() == com.coinsentinel.oss.data.RelayConfig.Source.CUSTOM) {
            // 这是实际请求基址，必须保留路径 token 与端口；脱敏值只能用于 UI/日志。
            com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        } else {
            ""
        }

    /** 日志/诊断只展示 scheme://host，绝不含路径 token、userinfo 或查询串。 */
    private fun safeUrl(url: String): String =
        com.coinsentinel.oss.data.RelayConfig.sanitize(RelayUrl.redact(url))

    // ---------------- 每条链路独立收尾 ----------------

    /** 调度同一条链路的下一轮；把本轮请求耗时从间隔里扣掉 */
    private fun scheduleNext(spot: Boolean, startedAt: Long) {
        if (stopped) return
        val elapsed = System.currentTimeMillis() - startedAt
        val base = if (spot) intervalMs() else futIntervalMs()
        val delay = (base - elapsed).coerceAtLeast(200L)
        val t = if (spot) spotTick else futTick
        main.removeCallbacks(t)
        main.postDelayed(t, delay)
    }

    /** 某条链路完成。spot 显式标明泳道，seq 对不上说明是旧请求，直接丢弃 */
    private fun partial(spot: Boolean, seq: Int, okCount: Int) {
        val expected = if (spot) spotSeq else futSeq
        if (seq != expected) return

        if (spot) spotInFlight = false else futInFlight = false
        val startedAt = if (spot) spotStartedAt else futStartedAt
        val isSpot = spot

        roundCount++
        if (roundCount % 10 == 0) {
            Log.i(
                TAG,
                "leg ${if (isSpot) "spot" else "fut"} #$roundCount ok=$okCount seq=$seq" +
                    " fut=${futSymbols.size} spot=${spotSymbols.size}"
            )
        }

        if (okCount > 0) {
            if (isSpot) {
                failStreak = 0
                sourceFailStreak = 0
                SourceHealth.onSuccess(currentSourceName)
                spotLabel = currentSourceName
                onFailStreak(0)
            }
            updatePriceLabel()
            // 两条链路都会回调：只让主链路更新状态文本，避免状态栏每秒互相覆盖
            val primary = if (spotSymbols.isNotEmpty()) isSpot else !isSpot
            if (primary) onState(true, "轮询中 · ${DataSourceState.spot}")
        } else {
            if (isSpot) {
                handleSpotFailure()
            } else {
                onState(false, "合约取价失败：$lastFailReason")
            }
        }

        scheduleNext(isSpot, startedAt)
    }

    /** 现货失败：累计、拉黑死源、切下一个（不含调度） */
    private fun handleSpotFailure() {
        failStreak++
        sourceFailStreak++
        onFailStreak(failStreak)

        if (customHost().isEmpty() && sourceFailStreak >= SOURCE_SWITCH_AFTER) {
            val primary = Sources.all.firstOrNull()?.name ?: ""
            // 首选源（币安）只短暂拉黑：备用源是用来兜底的，不是用来长期顶替的
            val justBlocked = SourceHealth.onFailure(
                currentSourceName,
                maxMs = if (currentSourceName == primary) PRIMARY_BLOCK_MAX_MS else null
            )
            if (justBlocked) {
                val wait = SourceHealth.remainingMs(currentSourceName) / 1000
                Log.i(TAG, "行情源 ${currentSourceName} 连续失败，暂缓 ${wait}s")
            }
            if (currentSourceName == primary) leftPrimaryAt = System.currentTimeMillis()
            // 直接跳到下一个未被拉黑的源，而不是盲目的 +1
            sourceIdx = SourceHealth.pick(Sources.all, sourceIdx + 1)
            sourceFailStreak = 0
            Log.i(TAG, "切换行情源 -> ${Sources.all[sourceIdx % Sources.all.size].name}")
        }
        if (failStreak == 1) onState(false, "取价失败：$lastFailReason")
    }

    /** 刷新间隔：用户可选 1–10 秒；熄屏时至少 5 秒，避免整夜 1 秒轮询 */
    private fun intervalMs(): Long {
        val sec = try {
            Store.config.refreshSec
        } catch (e: Exception) {
            1
        }.coerceIn(1, 10)
        val effective = if (screenOn) sec else maxOf(sec, 5)
        return effective * 1000L
    }

    /**
     * 合约链路的实际间隔。
     *
     * 与现货链路一致，完全按用户在设置里选的 1–10 秒来，不再额外夹一层下限。
     * 早先为了省中继流量强制过「最低 2 秒」，但那会让设置页上的 1 秒变成假选项；
     * 现在把选择权交回用户，代价由设置页的「预估中继流量」实时显示——
     * 1 秒约 2.1 GB/月（超 2 GB 免费额度会标红），2 秒约 1.06 GB。
     */
    private fun futIntervalMs(): Long = intervalMs()

    // ---------------- 现货链路 ----------------

    private fun fetchSpot(seq: Int, list: List<String>) {
        if (list.isEmpty() || stopped) {
            partial(true, seq, 0)
            return
        }

        val custom = customHost()

        // 每轮都重新挑一次源：上一轮可能刚拉黑了某个源，也可能某个源的拉黑期已经过了。
        if (custom.isEmpty()) {
            // 落在备用源上时，每 20 秒试一次能不能回到币安。
            val primaryName = Sources.all.firstOrNull()?.name ?: ""
            if (sourceIdx != 0 && currentSourceName != primaryName &&
                System.currentTimeMillis() - leftPrimaryAt > PRIMARY_RETRY_MS
            ) {
                if (!SourceHealth.isBlocked(primaryName)) {
                    sourceIdx = 0
                    Log.i(TAG, "首选源 $primaryName 已恢复，切回")
                }
                leftPrimaryAt = System.currentTimeMillis()
            }
            sourceIdx = SourceHealth.pick(Sources.all, sourceIdx)
        }
        val src = Sources.all[sourceIdx % Sources.all.size]
        currentSourceName = if (custom.isNotEmpty()) "中转" else src.name
        spotLabel = currentSourceName

        val batchUrl = when {
            custom.isNotEmpty() ->
                "$custom/api/v3/ticker/24hr?symbols=${Sources.encodeSymbols(list)}"
            else -> src.batchUrl?.invoke(list)
        }

        if (batchUrl != null) {
            fetchSpotBatch(seq, batchUrl, src, custom.isNotEmpty(), list)
        } else {
            fetchSpotEach(seq, src, custom, list)
        }
    }

    /**
     * 批量失败后的降级请求。
     *
     * 带冷却：批量失败时立刻降级逐币，但**紧接着几轮不再重复扇出**。
     * 没有冷却时，中继持续故障 + 1 秒轮询 = 每轮 1 + N 个请求打在一个挂掉的端点上。
     */
    private fun fallbackToEach(seq: Int, src: MarketSource, custom: String, list: List<String>) {
        // seq 已推进（start/stop）：这是上一轮的失败回调，不能再按旧 seq 扇出一批请求
        if (seq != spotSeq) return
        val now = System.currentTimeMillis()
        if (now - lastFallbackAt < FALLBACK_COOLDOWN_MS) {
            // 冷却期内不扇出：本轮直接算失败，等源级熔断或冷却到期再试
            Log.i(TAG, "逐币降级冷却中（${(FALLBACK_COOLDOWN_MS - (now - lastFallbackAt)) / 1000}s），本轮跳过")
            main.post { partial(true, seq, 0) }
            return
        }
        lastFallbackAt = now
        fetchSpotEach(seq, src, custom, list)
    }

    /** 批量一次拉全部；任何环节失败都降级为逐币请求，避免整轮空转 */
    private fun fetchSpotBatch(seq: Int, url: String, src: MarketSource, isCustom: Boolean, list: List<String>) {
        val fallback = Runnable { fallbackToEach(seq, src, customHost(), list) }

        // 同 fetchFuturesChunk：手填中转地址畸形时 build 会抛，不能让它逃到主线程
        val req = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                .build()
        } catch (e: IllegalArgumentException) {
            lastFailReason = "中转地址格式不对（${e.message}）"
            lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
            main.post(fallback)
            return
        }

        try {
            http.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    lastFailReason = NetError.describe(e)
                    lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
                    main.post(fallback)
                }

                override fun onResponse(call: Call, response: Response) {
                    // seq 只在 start()/stop() 里推进：对不上说明这是上一轮（甚至上一次启动）
                    // 的响应，里面的价格已经过时。继续上报会把旧价插回实时价，
                    // 穿越类规则会在同一秒里被新旧价来回穿一次 → 假告警。
                    // 关闭 body 避免连接池泄漏；inFlight 由 start() 负责重置，这里不必收尾。
                    if (seq != spotSeq) {
                        response.close()
                        return
                    }
                    try {
                        response.use { r ->
                            val body = r.body?.string() ?: ""
                            lastRequestInfo = "GET ${safeUrl(url)}\n→ HTTP ${r.code}  ${body.length} 字节"
                            if (!r.isSuccessful) {
                                lastFailReason = "HTTP ${r.code}（被拒绝）"
                                main.post(fallback)
                                return
                            }
                            val parsedRaw = if (isCustom) {
                                Sources.parseBinanceBatch(body)
                            } else {
                                src.parseBatch?.invoke(body) ?: emptyList()
                            }
                            val parsed = Sources.onlyRequested(parsedRaw, list)
                            if (parsed.isEmpty()) {
                                lastFailReason = "数据格式异常"
                                main.post(fallback)
                                return
                            }
                            // 已停止：在途响应不要再推进规则，否则关掉监控后还会弹一条
                            if (stopped) return
                            parsed.forEach { onTicker(it) }
                            spotLabel = if (isCustom) "中转" else src.name
                            main.post { partial(true, seq, parsed.size) }
                        }
                    } catch (e: Exception) {
                        lastFailReason = e.javaClass.simpleName
                        main.post(fallback)
                    }
                }
            })
        } catch (e: Exception) {
            main.post(fallback)
        }
    }

    /** 逐币请求：批量不可用或批量失败时的兜底路径 */
    private fun fetchSpotEach(seq: Int, src: MarketSource, custom: String, list: List<String>) {
        if (list.isEmpty() || stopped || seq != spotSeq) {
            main.post { partial(true, seq, 0) }
            return
        }

        val remaining = AtomicInteger(list.size)
        val anyOk = AtomicBoolean(false)
        val okCount = AtomicInteger(0)

        val finish = Runnable {
            if (remaining.decrementAndGet() != 0) return@Runnable
            if (anyOk.get()) spotLabel = if (custom.isNotEmpty()) "中转" else src.name
            partial(true, seq, okCount.get())
        }

        for (sym in list) {
            val url = if (custom.isNotEmpty()) {
                "$custom/api/v3/ticker/24hr?symbol=$sym"
            } else {
                src.buildUrl(sym)
            }

            val parser: (String) -> Ticker? = { body ->
                if (custom.isNotEmpty()) Sources.parseBinance(sym, body)
                else src.parse(sym, body)
            }

            // 地址非法（用户手填的中转地址畸形）时 Request.Builder().url() 会抛
            // IllegalArgumentException。不能让它逃出这一层——批量路径已经包了，
            // 这条逐币路径漏了同样的保护。
            val req = try {
                Request.Builder()
                    .url(url)
                    .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                    .build()
            } catch (e: IllegalArgumentException) {
                lastFailReason = "中转地址格式不对（${e.message}）"
                lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
                main.post(finish)
                continue
            }

            try {
                http.newCall(req).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        lastFailReason = NetError.describe(e)
                        lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
                        main.post(finish)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        var ok = false
                        try {
                            response.use { r ->
                                if (r.isSuccessful) {
                                    val body = r.body?.string() ?: ""
                                    lastRequestInfo = "GET ${safeUrl(url)}\n→ HTTP ${r.code}  ${body.length} 字节"
                                    val t = parser(body)
                                    // seq 对不上 = 旧轮响应：仍然走 finish 收尾，但绝不上报旧价
                                    if (t != null && !stopped && seq == spotSeq) {
                                        onTicker(t)
                                        ok = true
                                        okCount.incrementAndGet()
                                    } else {
                                        lastFailReason = "数据格式异常"
                                    }
                                } else {
                                    lastFailReason = "HTTP ${r.code}"
                                    lastRequestInfo = "GET ${safeUrl(url)}\n→ HTTP ${r.code}（被拒绝）"
                                }
                            }
                        } catch (e: Exception) {
                            ok = false
                            lastFailReason = e.javaClass.simpleName
                        }
                        if (ok) anyOk.set(true)
                        main.post(finish)
                    }
                })
            } catch (e: Exception) {
                main.post(finish)
            }
        }
    }

    // ---------------- 合约链路：中继批量优先，失败/未配置回落 Gate 合约 ----------------

    private fun fetchFutures(seq: Int, list: List<String>) {
        val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        // 价格源独立于指标源：priceSource=gate 时价格直连 Gate，中继额度全留给费率/持仓量
        if (!SourceMode.priceViaRelay(Store.config.priceSource, base.isNotEmpty())) {
            fetchGateFutures(seq, list, null)
        } else {
            fetchBinanceFutures(seq, base, list)
        }
    }

    /**
     * 中继批量取价：一次请求只回关注币种（约 1KB），1 秒一轮也不伤流量。
     * 中继单次最多接受 20 个 symbols，超过就分批请求并合并结果——
     * 旧版直接把 30 个币塞进去，中继静默截断，第 21 个之后永远不刷新。
     */
    private fun fetchBinanceFutures(seq: Int, base: String, list: List<String>) {
        val chunks = list.chunked(20)
        if (chunks.size == 1) {
            fetchFuturesChunk(seq, base, chunks[0], list, single = true, onDone = null)
            return
        }

        val remaining = AtomicInteger(chunks.size)
        val okTotal = AtomicInteger(0)
        /** 失败的块里包含哪些币种：回落时只补这些，不整轮重取 */
        val missingSyms = java.util.Collections.synchronizedList(ArrayList<String>())
        val done: (List<String>, Int, Boolean) -> Unit = { chunk, ok, success ->
            okTotal.addAndGet(ok)
            if (!success) missingSyms.addAll(chunk)
            if (remaining.decrementAndGet() == 0) {
                val miss = synchronized(missingSyms) { missingSyms.toList() }
                main.post {
                    if (miss.isEmpty()) {
                        futLabel = "币安合约"
                        partial(false, seq, okTotal.get())
                    } else {
                        // 只补失败的那几块。旧版是整轮回落 Gate：已经用币安价推送过的
                        // 币会在同一轮里再收一次 Gate 价，几十毫秒内价格跳一下，
                        // 正好跨过阈值的规则就会误触发——假告警是这个 App 最贵的错误
                        fetchGateFutures(seq, miss, lastFailReason)
                    }
                }
            }
        }
        for (chunk in chunks) {
            fetchFuturesChunk(seq, base, chunk, list, single = false, onDone = done)
        }
    }

    private fun fetchFuturesChunk(
        seq: Int,
        base: String,
        chunk: List<String>,
        allSymbols: List<String>,
        single: Boolean,
        onDone: ((List<String>, Int, Boolean) -> Unit)?
    ) {
        // 需要别名的符号用 1000 前缀去请求，返回后再改回用户输入的名字
        val mapped = chunk.associateWith { sym ->
            if (com.coinsentinel.oss.data.SymbolAlias.has(sym)) "1000$sym" else sym
        }
        // fmt=2 让中继返回二维数组（去掉四个字段名），单次响应省一半左右。
        // 老中继或第三方中继不认这个参数时会忽略，返回对象数组，解析层两种都兼容。
        val url = "$base/fapi/batch?symbols=${mapped.values.joinToString(",")}&fmt=2"
        // 建 Request 也可能抛 IllegalArgumentException（地址里有空格、端口越界等）。
        // 这里在调用线程上同步执行，异常一旦逃出去就是主线程闪退，必须先在这里接住。
        val req = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                .build()
        } catch (e: IllegalArgumentException) {
            lastFailReason = "中继地址格式不对（${e.message}）"
            lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
            if (single) main.post { fetchGateFutures(seq, allSymbols, lastFailReason) }
            else main.post { onDone?.invoke(chunk, 0, false) }
            return
        }
        try {
            http.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    lastFailReason = NetError.describe(e)
                    lastRequestInfo = "GET ${safeUrl(url)}\n→ 失败：$lastFailReason"
                    if (single) {
                        main.post { fetchGateFutures(seq, allSymbols, lastFailReason) }
                    } else {
                        main.post { onDone?.invoke(chunk, 0, false) }
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    // 旧轮（start/stop 推进了 seq）：价格已过时，不能上报。
                    // 按「成功」收尾是为了把块从 missingSyms 里排除，避免 done 里
                    // 再向 Gate 扇出一轮带旧 seq 的兜底请求。
                    if (seq != futSeq) {
                        response.close()
                        if (!single) main.post { onDone?.invoke(chunk, 0, true) }
                        return
                    }
                    var ok = 0
                    var success = false
                    try {
                        response.use { r ->
                            val body = r.body?.string() ?: ""
                            lastRequestInfo = "GET ${safeUrl(url)}\n→ HTTP ${r.code}  ${body.length} 字节"
                            if (r.isSuccessful) {
                                val parsedRaw = Sources.parseBinanceFutures(body)
                                val byExchange = mapped.entries.associate { it.value.uppercase() to it.key }
                                val out = parsedRaw.mapNotNull { t ->
                                    val orig = byExchange[t.symbol.uppercase()] ?: return@mapNotNull null
                                    t.copy(symbol = orig)
                                }
                                if (out.isNotEmpty()) {
                                    if (stopped) return
                                    out.forEach { onTicker(it) }
                                    ok = out.size
                                    success = true

                                    // 学习别名：连续两次没回数据就改试 1000 前缀；
                                    // 加前缀后仍然连续拿不到，就把它撤销——单向学习
                                    // 一旦被网络抖动误导，该币的合约价会永久为空
                                    val got = out.map { it.symbol.uppercase() }.toSet()
                                    for (sym in chunk) {
                                        if (sym.uppercase() in got) {
                                            missCount.remove(sym)
                                        } else {
                                            val n = (missCount[sym] ?: 0) + 1
                                            missCount[sym] = n
                                            val alias = com.coinsentinel.oss.data.SymbolAlias
                                            if (n >= 2 && !alias.has(sym)) {
                                                alias.markNeeds1000(sym)
                                                Log.i(TAG, "$sym 合约缺失，下次尝试 1000 前缀")
                                            } else if (n >= 4 && alias.has(sym)) {
                                                alias.unmark(sym)
                                                missCount.remove(sym)
                                                Log.w(TAG, "$sym 加了 1000 前缀仍无数据，退回原名")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        lastFailReason = e.javaClass.simpleName
                    }
                    if (single) {
                        if (success) {
                            futLabel = "币安合约"
                            main.post { partial(false, seq, ok) }
                        } else {
                            main.post { fetchGateFutures(seq, allSymbols, lastFailReason) }
                        }
                    } else {
                        main.post { onDone?.invoke(chunk, ok, success) }
                    }
                }
            })
        } catch (e: Exception) {
            if (single) {
                main.post { fetchGateFutures(seq, allSymbols, lastFailReason) }
            } else {
                main.post { onDone?.invoke(chunk, 0, false) }
            }
        }
    }

    /** Gate U 本位合约：单合约约 500B，逐币请求对手机流量很友好 */
    private fun fetchGateFutures(seq: Int, list: List<String>, relayFailReason: String?) {
        if (list.isEmpty()) {
            main.post { partial(false, seq, 0) }
            return
        }

        // seq 已推进（start/stop）：这是上一轮的兜底，直接丢弃，否则会在新的一轮里
        // 再扇出一批 Gate 请求（且绕过下面的冷却）
        if (seq != futSeq) return

        // 冷却只针对「兜底」：relayFailReason != null 表示中继批量已经失败。
        // priceSource=gate 时这里走的是用户主动选择的主路径（传 null），不能拦。
        // 没有冷却时，中继挂掉 + 1 秒轮询 = 每轮 N 个 Gate 请求（11–12 req/s）。
        if (relayFailReason != null) {
            val now = System.currentTimeMillis()
            if (now - lastFallbackAt < FALLBACK_COOLDOWN_MS) {
                Log.i(TAG, "合约兜底冷却中（${(FALLBACK_COOLDOWN_MS - (now - lastFallbackAt)) / 1000}s），本轮跳过")
                main.post { partial(false, seq, 0) }
                return
            }
            lastFallbackAt = now
        }

        val remaining = AtomicInteger(list.size)
        val anyOk = AtomicBoolean(false)
        val okCount = AtomicInteger(0)

        val finish = Runnable {
            if (remaining.decrementAndGet() != 0) return@Runnable
            if (anyOk.get()) {
                futLabel = "Gate合约"
                if (relayFailReason != null) futLabel = "Gate合约(中继失败)"
            }
            partial(false, seq, okCount.get())
        }

        for (sym in list) {
            val url = "https://api.gateio.ws/api/v4/futures/usdt/tickers?contract=${Sources.gateFuturesContract(sym)}"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                .build()
            try {
                http.newCall(req).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        lastFailReason = NetError.describe(e)
                        main.post(finish)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        // 旧轮响应：不上报，也不推进本轮标签，直接丢弃
                        if (seq != futSeq) {
                            response.close()
                            return
                        }
                        try {
                            response.use { r ->
                                val body = r.body?.string() ?: ""
                                if (r.isSuccessful) {
                                    val t = Sources.parseGateFutures(sym, body)
                                    if (t != null && !stopped) {
                                        anyOk.set(true)
                                        okCount.incrementAndGet()
                                        onTicker(t)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            lastFailReason = e.javaClass.simpleName
                        }
                        main.post(finish)
                    }
                })
            } catch (e: Exception) {
                main.post(finish)
            }
        }
    }
}
