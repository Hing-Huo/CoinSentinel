package com.coinsentinel.oss.net

import okhttp3.OkHttpClient
import okhttp3.Request
import com.coinsentinel.oss.data.DataSourceState
import com.coinsentinel.oss.data.MarketHistory
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.SourceMode
import com.coinsentinel.oss.data.Store
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 资金费率。
 *
 * 币安合约域名（fapi.binance.com）在部分网络下不可达，这里走 Gate.io 的 U 本位合约接口。
 * 资金费率每 8 小时结算一次，变化很慢，因此缓存 15 分钟、按需拉取，不做实时轮询。
 *
 * 用途：作为告警规则的附加条件（资金费率极端时往往意味着单边过热），
 * 以及走势面板上的参考信息。
 */
object FundingApi {

    data class Info(
        /** 当前资金费率，单位 %（0.01 表示每 8 小时付 0.01%） */
        val ratePct: Double,
        /** 结算间隔（秒）；0 表示接口未提供（币安 premiumIndex 不返回间隔） */
        val intervalSec: Int,
        /** 下次结算时间戳（秒），0 表示未知 */
        val nextApplySec: Long
    )

    private const val TTL_MS = 15 * 60_000L

    private val cache = ConcurrentHashMap<String, Pair<Long, Info>>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /**
     * 失败退避时间点。
     *
     * [ensure] 由洞察弹窗每 5 秒刷一次、以及服务启动时调用。没有退避的话，
     * 一个取不到的币种（合约没上线、Gate 也不认这个符号）会每 5 秒被重试一遍，
     * 中继和 Gate 两侧都在白打。
     */
    private val failUntil = ConcurrentHashMap<String, Long>()
    private const val FAIL_BACKOFF_MS = 90_000L

    private val http: OkHttpClient = Http.derive {
        connectTimeout(8, TimeUnit.SECONDS)
        readTimeout(10, TimeUnit.SECONDS)
        // 必须有总超时兜底：目标域名是 api.gateio.ws 和用户的中继域名，
        // 都不走币安域名的 DoH 快速路径（那条路径有 1.5 秒硬超时）。
        // connectTimeout 不覆盖 DNS 解析——系统 DNS 卡 20 秒是常见情况，
        // 没有 callTimeout 时这条 dispatcher 线程会被无限期挂住。
        callTimeout(20, TimeUnit.SECONDS)
    }

    /** 缓存命中就返回，过期或没有则返回 null（调用方应放行而不是拦住报警） */
    fun get(symbol: String): Info? {
        val p = cache[symbol] ?: return null
        return if (System.currentTimeMillis() - p.first > TTL_MS) null else p.second
    }

    /** 按币种补拉缺失或过期的费率；已在飞行中的跳过 */
    fun ensure(symbols: List<String>) {
        val now = System.currentTimeMillis()
        for (s in symbols) {
            if (get(s) != null) continue
            if (now < (failUntil[s] ?: 0L)) continue
            fetch(s)
        }
    }

    fun fetch(symbol: String) {
        if (!inFlight.add(symbol)) return
        val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        val mode = SourceMode.normalize(Store.config.metaSource)
        when {
            // 指标源不是中继（gate 或没配地址）：全部走 Gate 直连，不占中继额度
            !SourceMode.metaViaRelay(mode, base.isNotEmpty()) -> fetchGate(symbol)
            // 只用币安中继：失败不回落，避免用户以为在用币安、实际混了 Gate
            mode == SourceMode.BINANCE -> fetchBinance(symbol, base, false)
            // 自动：有中继优先用，失败回落 Gate
            else -> fetchBinance(symbol, base, true)
        }
    }

    /** 锁定币安中继时不做回落，只记录失败原因，等下一轮重试 */
    private fun failPinned(symbol: String, reason: String) {
        DataSourceState.futures =
            if (reason.isEmpty()) "中继失败" else "中继失败($reason)"
        failUntil[symbol] = System.currentTimeMillis() + FAIL_BACKOFF_MS
        inFlight.remove(symbol)
    }

    /** 优先走币安 fapi（经用户部署的中继）；fallback=true 时失败回落 Gate */
    private fun fetchBinance(symbol: String, base: String, fallback: Boolean) {
        val exchangeSymbol = com.coinsentinel.oss.data.SymbolAlias.futures(symbol)
        val req = Request.Builder()
            .url("$base/fapi/v1/premiumIndex?symbol=$exchangeSymbol")
            .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
            .build()
        try {
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (fallback) fetchGate(symbol) else failPinned(symbol, NetError.describe(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    var code = 0
                    try {
                        response.use { r ->
                            code = r.code
                            if (r.isSuccessful) {
                                val info = parseBinance(r.body?.string() ?: "")
                                if (info != null) {
                                    cache[symbol] = System.currentTimeMillis() to info
                                    // 统一存小数比例（0.0001 = 0.01%），与 PC 端 bars.db 对齐
                                    MarketHistory.onFunding(
                                        symbol, info.ratePct / 100.0, System.currentTimeMillis()
                                    )
                                    DataSourceState.futures = "币安中继"
                                    inFlight.remove(symbol)
                                    return
                                }
                            }
                        }
                    } catch (e: Exception) {
                    }
                    if (fallback || code == 451) {
                        fetchGate(symbol, if (code == 451) "Gate(中继451)" else "Gate.io")
                    } else {
                        failPinned(symbol, if (code > 0) "HTTP $code" else "数据异常")
                    }
                }
            })
        } catch (e: Exception) {
            if (fallback) fetchGate(symbol) else failPinned(symbol, e.javaClass.simpleName)
        }
    }

    /** 回落源：Gate.io U 本位合约；label 用于在状态栏标明为什么回落 */
    private fun fetchGate(symbol: String, label: String = "Gate.io") {
        val g = gateSymbol(symbol)
        val url = RelayRouter.gate("/api/v4/futures/usdt/contracts/$g")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
            .build()
        try {
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    // 失败也记退避：否则洞察弹窗 5 秒刷新一次，每个失败币种每 5 秒打一次
                    failUntil[symbol] = System.currentTimeMillis() + FAIL_BACKOFF_MS
                    inFlight.remove(symbol)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    var ok = false
                    try {
                        response.use { r ->
                            if (r.isSuccessful) {
                                val info = parse(r.body?.string() ?: "")
                                if (info != null) {
                                    cache[symbol] = System.currentTimeMillis() to info
                                    MarketHistory.onFunding(
                                        symbol, info.ratePct / 100.0, System.currentTimeMillis()
                                    )
                                    DataSourceState.futures = label
                                    ok = true
                                }
                            }
                        }
                    } catch (e: Exception) {
                        // 解析失败就当没有数据
                    } finally {
                        inFlight.remove(symbol)
                        if (ok) {
                            failUntil.remove(symbol)
                        } else {
                            failUntil[symbol] = System.currentTimeMillis() + FAIL_BACKOFF_MS
                        }
                    }
                }
            })
        } catch (e: Exception) {
            failUntil[symbol] = System.currentTimeMillis() + FAIL_BACKOFF_MS
            inFlight.remove(symbol)
        }
    }

    /** BTCUSDT -> BTC_USDT（与行情/洞察共用同一份实现，避免四份拷贝各改各的） */
    fun gateSymbol(s: String): String = Sources.gateFuturesContract(s)

    fun parse(body: String): Info? {
        return try {
            val o = JSONObject(body)
            val rate = o.optString("funding_rate", "").toDoubleOrNull() ?: return null
            Info(
                ratePct = rate * 100.0,
                intervalSec = o.optInt("funding_interval", 0),
                nextApplySec = o.optLong("funding_next_apply", 0L)
            )
        } catch (e: Exception) {
            null
        }
    }

    /** 币安 fapi/premiumIndex 解析：lastFundingRate 为小数比例，需 ×100 成百分比 */
    fun parseBinance(body: String): Info? {
        return try {
            val o = JSONObject(body)
            val rate = o.optString("lastFundingRate", "").toDoubleOrNull() ?: return null
            val next = o.optLong("nextFundingTime", 0L)
            Info(
                ratePct = rate * 100.0,
                // premiumIndex 只给「下次结算时间」，没有 interval 字段。
                // 旧版把 nextFundingTime - time 当成间隔，界面会显示成「/ 2h」这种错误结果。
                intervalSec = 0,
                nextApplySec = next / 1000
            )
        } catch (e: Exception) {
            null
        }
    }
}
