package com.coinsentinel.oss.net

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.coinsentinel.oss.data.Ticker
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

class BinanceSocket(
    private val onTicker: (Ticker) -> Unit,
    private val onState: (connected: Boolean, message: String) -> Unit,
    private val onFail: (reason: String) -> Unit = {}
) {
    companion object {
        private const val TAG = "BinanceSocket"

        private val SPOT_HOSTS = listOf(
            "wss://data-stream.binance.vision/stream?streams=",
            "wss://stream.binance.com:443/stream?streams=",
            "wss://stream.binance.com:9443/stream?streams="
        )
        /**
         * 合约直连必须带 `/market` 路由前缀。
         *
         * 币安把 USD-M 的 WS 拆成 `/public`（高频盘口）、`/market`（常规行情）、
         * `/private`（用户数据）：不带前缀的组合流只投递 /public，握手照样回 101，
         * 之后一个字节都不推，**不报错**，表现就是「连上了但永远没行情」，
         * 只能靠每秒一次的 REST 轮询兜底。
         *
         * 2026-11-09 在中继服务器实测（8 秒窗口）：
         *   /stream?streams=btcusdt@ticker          → 0 帧
         *   /market/stream?streams=btcusdt@ticker   → 4 帧 24hrTicker
         *   /market/stream?streams=!miniTicker@arr  → 8 帧 / 737 币
         *
         * 走中继时由服务端 `futuresUpstreamPath` 按流名分流，不经过这里；
         * 这里只在用户清空中继地址、回落直连时生效。现货没有路由拆分，别一起改。
         */
        private val FUTURES_HOSTS = listOf(
            "wss://fstream.binance.com" + RelayRouter.FUTURES_WS_ROUTE,
            "wss://fstream.binance.com:443" + RelayRouter.FUTURES_WS_ROUTE,
            "wss://fstream.binance.com:9443" + RelayRouter.FUTURES_WS_ROUTE
        )
        private const val STALE_MS = 60_000L
    }

    private val main = Handler(Looper.getMainLooper())

    // 与 REST 共用连接池/调度器；WebSocket 必须 readTimeout=0（永久等）
    private val client: OkHttpClient = Http.derive {
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(0, TimeUnit.MILLISECONDS)
        pingInterval(20, TimeUnit.SECONDS)
    }

    private var ws: WebSocket? = null

    /**
     * 连接代际：每次 [open] 自增，所有回调先校验"自己是不是当前这一条"。
     *
     * 没有它的时候：`open()` 先 `ws?.cancel()` 再赋新连接，而**被取消那条**的 onFailure
     * 稍后到达，会把 `ws` 置空——抹掉的是新连接；再排一次重连，2 秒后 `open()` 见
     * `ws == null` 不会取消任何东西，于是第三条连接建立，第二条无人引用却仍在推行情。
     * 每改一次自选就多一条永不回收的连接，同一 tick 被解析两次（重复告警的来源之一）。
     */
    @Volatile
    private var gen = 0
    private var symbols: List<String> = emptyList()
    private var futures = false
    @Volatile
    private var stopped = true
    private var retry = 0

    /** 由 WS 线程写、主线程看门狗读，必须可见 */
    @Volatile
    private var lastMsgAt = 0L
    private var lastUrl = ""
    private var hostIdx = 0

    private val watchdog = object : Runnable {
        override fun run() {
            if (stopped) return
            val silent = System.currentTimeMillis() - lastMsgAt
            if (lastMsgAt > 0 && silent > STALE_MS) {
                Log.w(TAG, "stream silent ${silent}ms, reconnecting")
                reconnectNow("数据中断，重连中")
            }
            main.postDelayed(this, 15_000L)
        }
    }

    fun start(symList: List<String>, useFutures: Boolean) {
        val normalized = symList.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (normalized.isEmpty()) {
            onState(false, "未添加币种")
            return
        }
        val sameTarget = normalized == symbols && useFutures == futures && ws != null
        symbols = normalized
        futures = useFutures
        if (sameTarget && !stopped) return
        stopped = false
        retry = 0
        // 复位看门狗基线：否则重启后 15 秒内会把「尚未收到新消息」误判成数据中断，
        // 在一次正常连接刚建立时就 cancel 重连
        lastMsgAt = 0L
        open()
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 15_000L)
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(watchdog)
        try {
            ws?.close(1000, "bye")
        } catch (e: Exception) {
            // ignore
        }
        ws = null
    }

    private fun buildUrl(): String {
        val streams = symbols.joinToString("/") { it.lowercase() + "@ticker" }
        // 配了中继就走服务器（大陆到币安的 WS 经常连不上，到自己的服务器是通的）。
        // 服务器做的是字节级透明转发，所以这里的协议、解析、重连逻辑全都不用改。
        val relay = RelayRouter.wsBase(futures)
        if (RelayRouter.configured()) return relay + streams
        val hosts = if (futures) FUTURES_HOSTS else SPOT_HOSTS
        return hosts[hostIdx % hosts.size] + streams
    }

    private fun rotateHost() {
        val hosts = if (futures) FUTURES_HOSTS else SPOT_HOSTS
        hostIdx = (hostIdx + 1) % hosts.size
    }

    private fun open() {
        try {
            ws?.cancel()
        } catch (e: Exception) {
            // ignore
        }
        ws = null
        val url = buildUrl()
        lastUrl = url
        val req = Request.Builder().url(url).build()
        val g = ++gen
        ws = client.newWebSocket(req, listenerFor(g))
        postState(false, "连接中…")
    }

    private fun reconnectNow(reason: String) {
        if (stopped) return
        try {
            ws?.cancel()
        } catch (e: Exception) {
            // ignore
        }
        ws = null
        // 重置静默基线：否则下一拍看门狗（15 秒后）仍会认为"已静默 60 秒+"，
        // 把正在握手的连接 cancel 掉，形成"每 15 秒掐一次、永远连不上"。
        lastMsgAt = System.currentTimeMillis()
        postState(false, reason)
        // 必须走 onFail：上层（MonitorService.handleWsFail）靠它拉起 REST 轮询兜底。
        // 只 postState 的话，「握手成功但数据不流动」（透明代理 / 运营商丢包 / IPv6 黑洞）
        // 会让 REST 永远不启动 —— 状态在"已连接/重连中"之间跳，行情却一行不动。
        main.post { onFail(reason) }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (stopped) return
        val delaySec = min(30.0, 2.0.pow(retry.toDouble())).toLong().coerceAtLeast(2L)
        retry++
        Log.i(TAG, "reconnect in ${delaySec}s (attempt $retry)")
        main.removeCallbacks(reconnectRunnable)
        main.postDelayed(reconnectRunnable, delaySec * 1000L)
    }

    private val reconnectRunnable = Runnable {
        if (!stopped) open()
    }

    private fun postState(connected: Boolean, msg: String) {
        main.post { onState(connected, msg) }
    }

    /**
     * 为第 [g] 代连接构造回调。迟到的旧连接回调一律丢弃，绝不改 `ws`、不排重连。
     */
    private fun listenerFor(g: Int) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (g != gen) return
            retry = 0
            lastMsgAt = System.currentTimeMillis()
            Log.i(TAG, "ws open: ${symbols.size} streams")
            postState(true, "已连接 · 币安 · ${symbols.size} 个币种")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (g != gen) return
            lastMsgAt = System.currentTimeMillis()
            parse(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(
                    TAG,
                    "ws fail(gen=$g/${gen}): ${t.javaClass.simpleName} " +
                        com.coinsentinel.oss.data.RelayConfig.sanitize(t.message ?: "")
                )
            // 旧连接被 open() cancel 掉的回调：它已经不代表当前链路，只把自己关掉。
            if (g != gen) {
                try {
                    webSocket.cancel()
                } catch (e: Exception) {
                    // ignore
                }
                return
            }
            ws = null
            if (stopped) return
            val reason = NetError.describe(t)
            main.post { onFail(reason) }
            rotateHost()
            postState(false, "连接失败：$reason")
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(TAG, "ws closed(gen=$g/${gen}): $code $reason")
            if (g != gen) return
            ws = null
            if (stopped) return
            postState(false, "连接关闭，重连中")
            scheduleReconnect()
        }
    }

    private fun parse(text: String) {
        try {
            if (!text.startsWith("{")) return
            val root = JSONObject(text)
            val d = root.optJSONObject("data") ?: return
            val event = d.optString("e", "")
            if (event != "24hrTicker" && event != "24hrMiniTicker") return
            var sym = d.optString("s", "")
            if (sym.isEmpty()) return
            // 合约流（fstream）会用 1000 前缀符号推送 meme 币（1000PEPEUSDT），
            // 而用户的规则/缓存都按输入符号（PEPEUSDT）索引。不还原的话
            // TickerBus 里会多出一个没人认的 1000PEPEUSDT，该币的规则永远不触发。
            // 现货流通常不返回前缀符号，还原函数对无前缀输入是恒等，无副作用。
            sym = com.coinsentinel.oss.data.SymbolAlias.toUserSymbol(sym)
            val priceStr = d.optString("c", "")
            val price = priceStr.toDoubleOrNull() ?: return
            if (price <= 0.0) return
            val pct = d.optString("P", "0").toDoubleOrNull() ?: 0.0
            val high = d.optString("h", "0").toDoubleOrNull() ?: 0.0
            val low = d.optString("l", "0").toDoubleOrNull() ?: 0.0
            val qv = d.optString("q", "0").toDoubleOrNull() ?: 0.0
            onTicker(Ticker(sym, price, pct, high, low, qv, System.currentTimeMillis()))
        } catch (e: Exception) {
            Log.w(TAG, "parse error: ${e.message}")
        }
    }
}
