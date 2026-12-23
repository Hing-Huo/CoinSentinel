package com.coinsentinel.oss.net

import com.coinsentinel.oss.data.Ticker
import org.json.JSONArray
import org.json.JSONObject

/**
 * 多家交易所的公开行情源。全部免费、无需 API Key。
 * App 会按顺序尝试，哪个能通用哪个。
 */
class MarketSource(
    val name: String,
    val buildUrl: (symbol: String) -> String,
    val parse: (symbol: String, body: String) -> Ticker?,
    /** 可选：批量拉取。为 null 表示该源不支持批量，调用方退化为逐币请求 */
    val batchUrl: ((symbols: List<String>) -> String)? = null,
    val parseBatch: ((body: String) -> List<Ticker>)? = null
)

object Sources {

    private fun base(s: String): String =
        if (s.endsWith("USDT")) s.dropLast(4) else s

    private fun now() = System.currentTimeMillis()

    val all: List<MarketSource> = listOf(
        MarketSource("Binance", ::binanceUrl, ::parseBinance, ::binanceBatchUrl, ::parseBinanceBatch),
        MarketSource("Gate.io", ::gateUrl, ::parseGate),
        MarketSource("OKX", ::okxUrl, ::parseOkx),
        MarketSource("KuCoin", ::kucoinUrl, ::parseKucoin),
        MarketSource("MEXC", ::mexcUrl, ::parseMexc)
    )

    // ---------- Gate.io ----------
    private fun gateUrl(s: String) =
        "https://api.gateio.ws/api/v4/spot/tickers?currency_pair=${base(s)}_USDT"

    private fun parseGate(s: String, body: String): Ticker? = try {
        val arr = JSONArray(body)
        if (arr.length() == 0) null else {
            val o = arr.getJSONObject(0)
            val price = o.optString("last").toDoubleOrNull()
            if (price == null || price <= 0) null else Ticker(
                s, price,
                o.optString("change_percentage", "0").toDoubleOrNull() ?: 0.0,
                o.optString("high_24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("low_24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("quote_volume", "0").toDoubleOrNull() ?: 0.0,
                now()
            )
        }
    } catch (e: Exception) {
        null
    }

    // ---------- Binance（也是自定义中转的格式）----------
    private fun binanceUrl(s: String) =
        "https://data-api.binance.vision/api/v3/ticker/24hr?symbol=$s"

    fun parseBinance(s: String, body: String): Ticker? = try {
        val t = body.trim()
        val o: JSONObject? = if (t.startsWith("[")) {
            val arr = JSONArray(t)
            if (arr.length() == 0) null else arr.getJSONObject(0)
        } else {
            JSONObject(t)
        }
        val price = o?.optString("lastPrice")?.toDoubleOrNull()
        if (o == null || price == null || price <= 0) null else Ticker(
            // 始终使用请求时的 symbol，不信任响应体里的任意字符串（坏中继可借此污染历史/CSV）
            s, price,
            o.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0,
            o.optString("highPrice", "0").toDoubleOrNull() ?: 0.0,
            o.optString("lowPrice", "0").toDoubleOrNull() ?: 0.0,
            o.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0,
            now()
        )
    } catch (e: Exception) {
        null
    }

    // ---------- OKX ----------
    private fun okxUrl(s: String) =
        "https://www.okx.com/api/v5/market/ticker?instId=${base(s)}-USDT"

    private fun parseOkx(s: String, body: String): Ticker? = try {
        val arr = JSONObject(body).optJSONArray("data")
        if (arr == null || arr.length() == 0) null else {
            val o = arr.getJSONObject(0)
            val price = o.optString("last").toDoubleOrNull()
            val open = o.optString("open24h").toDoubleOrNull() ?: 0.0
            val pct = if (open > 0 && price != null) (price - open) / open * 100.0 else 0.0
            if (price == null || price <= 0) null else Ticker(
                s, price, pct,
                o.optString("high24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("low24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("volCcy24h", "0").toDoubleOrNull() ?: 0.0,
                now()
            )
        }
    } catch (e: Exception) {
        null
    }

    // ---------- KuCoin ----------
    private fun kucoinUrl(s: String) =
        "https://api.kucoin.com/api/v1/market/stats?symbol=${base(s)}-USDT"

    private fun parseKucoin(s: String, body: String): Ticker? = try {
        val data = JSONObject(body).optJSONObject("data")
        val price = data?.optString("last")?.toDoubleOrNull()
        if (data == null || price == null || price <= 0) null else Ticker(
            s, price,
            (data.optString("changeRate", "0").toDoubleOrNull() ?: 0.0) * 100.0,
            data.optString("high", "0").toDoubleOrNull() ?: 0.0,
            data.optString("low", "0").toDoubleOrNull() ?: 0.0,
            data.optString("volValue", "0").toDoubleOrNull() ?: 0.0,
            now()
        )
    } catch (e: Exception) {
        null
    }

    // ---------- MEXC ----------
    private fun mexcUrl(s: String) =
        "https://api.mexc.com/api/v3/ticker/24hr?symbol=$s"

    private fun parseMexc(s: String, body: String): Ticker? = try {
        val o = JSONObject(body)
        val price = o.optString("lastPrice").toDoubleOrNull()
        if (price == null || price <= 0) null else Ticker(
            s, price,
            o.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0,
            o.optString("highPrice", "0").toDoubleOrNull() ?: 0.0,
            o.optString("lowPrice", "0").toDoubleOrNull() ?: 0.0,
            o.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0,
            now()
        )
    } catch (e: Exception) {
        null
    }

    // ---------- 合约（币安 fapi / Gate futures）----------

    /**
     * 币安 fapi 批量取价。中继有几种返回格式，这里都要认：
     *   对象数组（老，`?symbols=...`）：`[{symbol,lastPrice,priceChangePercent,quoteVolume,highPrice,lowPrice}]`
     *   二维数组 v3（`?symbols=...&fmt=2`）：`[[symbol,lastPrice,pct,quoteVolume]]`
     *   二维数组 v4（同上，多两个值）：`[[symbol,lastPrice,pct,quoteVolume,high,low]]`
     * 二维数组省掉字段名。判断方式看首元素是不是数组，行内再按长度判断有没有高低价，
     * 所以中继没升级、或换别家的通用中继，都能自动落回老格式（代价是高低价用不上）。
     */
    fun parseBinanceFutures(body: String): List<Ticker> {
        val out = ArrayList<Ticker>(8)
        try {
            val t = body.trim()
            if (t.isEmpty()) return out
            val arr = if (t.startsWith("[")) JSONArray(t) else JSONArray().put(JSONObject(t))
            if (arr.length() == 0) return out
            val compact = arr.opt(0) is JSONArray
            for (i in 0 until arr.length()) {
                if (compact) {
                    val a = arr.optJSONArray(i) ?: continue
                    val sym = a.optString(0, "")
                    val price = a.optString(1).toDoubleOrNull() ?: continue
                    if (sym.isEmpty() || price <= 0) continue
                    // v4 中继多回 high/low 两个值（位置 4、5）；老中继只有 4 个值，
                    // 那就只能给 0 —— 此时 NEAR_HIGH/DRAWDOWN/REBOUND 在合约上不生效，
                    // 设置页的中继自检会提示需要升级中继。
                    val hasHL = a.length() >= 6
                    val high = if (hasHL) a.optString(4).toDoubleOrNull() ?: 0.0 else 0.0
                    val low = if (hasHL) a.optString(5).toDoubleOrNull() ?: 0.0 else 0.0
                    // v5 中继多回第 7 位：最近 5 分钟主动买占比（0–1）。
                    // 老中继没有这一位 → 给 0，TAKER_SURGE 规则自动不触发
                    val taker = if (a.length() >= 7) a.optString(6).toDoubleOrNull() ?: 0.0 else 0.0
                    out.add(
                        Ticker(
                            sym, price,
                            a.optString(2, "0").toDoubleOrNull() ?: 0.0,
                            high, low,
                            a.optString(3, "0").toDoubleOrNull() ?: 0.0,
                            now(),
                            taker
                        )
                    )
                    continue
                }
                val o = arr.optJSONObject(i) ?: continue
                val sym = o.optString("symbol", "")
                val price = o.optString("lastPrice").toDoubleOrNull() ?: continue
                if (sym.isEmpty() || price <= 0) continue
                out.add(
                    Ticker(
                        sym, price,
                        o.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("highPrice", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("lowPrice", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0,
                        now(),
                        o.optString("takerBuyRatio", "0").toDoubleOrNull() ?: 0.0
                    )
                )
            }
        } catch (e: Exception) {
            // 返回已解析的部分，由调用方决定是否降级
        }
        return out
    }

    /** BTCUSDT -> BTC_USDT */
    fun gateFuturesContract(s: String): String =
        if (s.endsWith("USDT")) s.dropLast(4) + "_USDT" else s

    /** Gate U 本位合约单币 ticker（接口返回数组，取第一条） */
    fun parseGateFutures(symbol: String, body: String): Ticker? = try {
        val arr = JSONArray(body)
        if (arr.length() == 0) null else {
            val o = arr.getJSONObject(0)
            val price = o.optString("last").toDoubleOrNull()
            if (price == null || price <= 0) null else Ticker(
                symbol, price,
                o.optString("change_percentage", "0").toDoubleOrNull() ?: 0.0,
                o.optString("high_24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("low_24h", "0").toDoubleOrNull() ?: 0.0,
                o.optString("volume_24h_quote", "0").toDoubleOrNull() ?: 0.0,
                now()
            )
        }
    } catch (e: Exception) {
        null
    }

    // ---------- 批量（币安格式，自定义中转同格式复用）----------

    /** 把 symbols 编成币安批量接口要求的 JSON 数组 query 参数 */
    fun encodeSymbols(symbols: List<String>): String =
        java.net.URLEncoder.encode(symbols.joinToString(",", "[", "]") { "\"$it\"" }, "UTF-8")

    private fun binanceBatchUrl(symbols: List<String>) =
        "https://data-api.binance.vision/api/v3/ticker/24hr?symbols=${encodeSymbols(symbols)}"

    /** 解析币安批量返回的数组；解析不出的条目跳过，返回成功解析的部分 */
    fun parseBinanceBatch(body: String): List<Ticker> {
        val out = ArrayList<Ticker>(8)
        try {
            val t = body.trim()
            if (!t.startsWith("[")) return out
            val arr = JSONArray(t)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sym = o.optString("symbol", "")
                val price = o.optString("lastPrice").toDoubleOrNull()
                if (sym.isEmpty() || price == null || price <= 0) continue
                out.add(
                    Ticker(
                        sym, price,
                        o.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("highPrice", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("lowPrice", "0").toDoubleOrNull() ?: 0.0,
                        o.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0,
                        now()
                    )
                )
            }
        } catch (e: Exception) {
            // 批量解析失败返回已有部分（可能为空，由调用方降级逐币）
        }
        return out
    }

    /** 只保留本轮请求过的币种，并把大小写规范回请求时的写法；未知/重复条目丢弃。 */
    fun onlyRequested(parsed: List<Ticker>, requested: List<String>): List<Ticker> {
        if (requested.isEmpty()) return emptyList()
        val wanted = requested.associateBy { it.uppercase() }
        val out = ArrayList<Ticker>(parsed.size)
        for (t in parsed) {
            val original = wanted[t.symbol.uppercase()] ?: continue
            out.add(if (t.symbol == original) t else t.copy(symbol = original))
        }
        return out
    }
}

/**
 * 统一数据出口。
 *
 * 有可用中继（用户自定义或 cloud 构建内置）时，行情/K 线/资金费率等走中继；
 * 没有中继（selfhosted 未配置）时回落交易所直连。中继地址只从 [RelayConfig] 读取。
 */
object RelayRouter {

    /**
     * 币安 USD-M 常规行情流（@ticker / @kline / @markPrice）的路由前缀。
     *
     * 直连与回落共用这一处定义：不带 `/market` 会握手 101 后静默零帧。
     */
    const val FUTURES_WS_ROUTE = "/market/stream?streams="

    /** 生效中继根地址（含路径前缀），未配置时为空串 */
    fun base(): String = com.coinsentinel.oss.data.RelayConfig.effectiveBase()

    fun configured(): Boolean = base().isNotEmpty()

    /** 现货 REST：`/api/v3/...` */
    fun spot(pathAndQuery: String): String =
        base().let { if (it.isEmpty()) "https://data-api.binance.vision$pathAndQuery" else it + pathAndQuery }

    /** 合约 REST：`/fapi/v1/...` 或 `/futures/data/...` */
    fun futures(pathAndQuery: String): String =
        base().let { if (it.isEmpty()) "https://fapi.binance.com$pathAndQuery" else it + pathAndQuery }

    /** Gate REST：服务器把 /gate 前缀转发到 api.gateio.ws */
    fun gate(pathAndQuery: String): String =
        base().let { if (it.isEmpty()) "https://api.gateio.ws$pathAndQuery" else it + "/gate" + pathAndQuery }

    /**
     * WS 地址前缀（调用方直接在后面拼 `btcusdt@ticker/ethusdt@ticker`）。
     *
     * @param futures true=合约（fstream），false=现货（data-stream.binance.vision）
     */
    fun wsBase(futures: Boolean): String {
        val b = base()
        if (b.isEmpty()) return if (futures) {
            "wss://fstream.binance.com" + FUTURES_WS_ROUTE
        } else {
            "wss://data-stream.binance.vision/stream?streams="
        }
        val host = b.removePrefix("https://").removePrefix("http://").trimEnd('/')
        val scheme = if (b.startsWith("http://")) "ws://" else "wss://"
        val route = if (futures) "/ws/fstream" else "/ws/dstream"
        return "$scheme$host$route?streams="
    }
}
