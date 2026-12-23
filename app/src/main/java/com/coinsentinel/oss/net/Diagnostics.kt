package com.coinsentinel.oss.net

import android.os.Handler
import android.os.Looper
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.Store
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 五级网络诊断：DNS → TCP 端口 → TLS 握手 → REST 接口 → WebSocket 升级。
 * 用来定位"连接中但连不上"到底卡在哪一步。
 */
object Diagnostics {

    private val main = Handler(Looper.getMainLooper())

    private val http: OkHttpClient by lazy {
        Http.derive {
            connectTimeout(10, TimeUnit.SECONDS)
            readTimeout(12, TimeUnit.SECONDS)
            // 单次读超时挡不住“每几秒滴一个字节”；总超时 + HttpResponse 的全局 2 MiB 上限
            // 保证恶意/故障中继不能长期占住诊断线程或耗尽内存。
            callTimeout(15, TimeUnit.SECONDS)
        }
    }

    fun run(callback: (String) -> Unit) {
        val t = Thread {
            val report = buildReport()
            main.post { callback(report) }
        }
        t.isDaemon = true
        t.start()
    }

    private fun buildReport(): String {
        // App 实际取价只走 vision 这两个域名，诊断就测它们；
        // binance.com 主站在国内是 SNI 阻断，测了必然红，只会误导人以为「拿不到币安数据」。
        val sysVision = dns("data-api.binance.vision")
        val dohVision = DohResolver.dohLookupText("data-api.binance.vision")
        val tcpVision = tcp("data-api.binance.vision", 443)
        val tlsVision = tls("data-api.binance.vision", 443)
        val restPing = https("https://data-api.binance.vision/api/v3/ping")
        val restTicker = https("https://data-api.binance.vision/api/v3/ticker/24hr?symbol=BTCUSDT")
        val wsSingle = ws("wss://data-stream.binance.vision/stream?streams=btcusdt@ticker")
        val wsMulti = ws("wss://data-stream.binance.vision/stream?streams=btcusdt@ticker/ethusdt@ticker/solusdt@ticker/bnbusdt@ticker")

        val tickerOk = restTicker.startsWith("HTTP 200")
        val restOk = restPing.startsWith("HTTP 200")
        val wsOk = wsSingle.contains("成功") || wsMulti.contains("成功")
        val tlsOk = tlsVision.startsWith("OK")
        val relayText = relayReport()
        val relayOk = relayText.contains("未配置") || relayText.contains("HTTP 200")

        // 五项全通时只给一句结论。
        // 诊断页的作用是「坏了时定位卡在哪」，一切正常时把七段读数铺出来只是噪音——
        // 用户看不懂，还会以为有这么多项要关心。
        if (tickerOk && restOk && wsOk && tlsOk && relayOk) {
            val tlsMs = tlsVision.removePrefix("OK ").trim()
            val priceMs = restTicker.removePrefix("HTTP 200 ").trim()
            return buildString {
                append("币哨 诊断 · ").append(Fmt.timeFull(System.currentTimeMillis())).append("\n\n")
                append("✅ 一切正常：实时推送可用，价格即币安现货价。\n\n")
                append("TLS ").append(tlsMs)
                append(" · 取价 ").append(priceMs)
                append(" · 中继 ").append(relayShort(relayText)).append("\n")
                append("\n五项探测（DNS / TLS / 行情接口 / 实时推送 / 合约中继）全部通过。")
                append("\n一旦有环节出问题，这里会自动展开成逐项报告。")
            }
        }

        val sb = StringBuilder()
        sb.append("币哨 网络诊断  ").append(Fmt.timeFull(System.currentTimeMillis())).append("\n\n")

        sb.append("══ 结论 ══\n")
        when {
            tickerOk && wsOk -> sb.append("币安官方通道正常：实时推送可用，价格即币安现货价。\n")
            tickerOk -> sb.append("推送不可用，已改为 HTTP 轮询币安，约 3 秒延迟。\n")
            restOk -> sb.append("币安行情接口可达，但 ticker 取价失败，请把下面截图发我。\n")
            else -> sb.append("币安通道当前不可达，App 会暂用备用源（Gate.io/OKX 等），恢复后自动切回。\n")
        }
        sb.append("\n")

        sb.append("[1] DNS 解析（data-api.binance.vision）\n")
        sb.append("  系统 → ").append(sysVision).append("\n")
        sb.append("  DoH  → ").append(dohVision).append("\n")
        sb.append("  当前模式 → ").append(DohResolver.lastMode).append("\n")
        if (isVirtualIp(sysVision) || isVirtualIp(dohVision)) {
            sb.append("  注：198.18/19 网段＝代理接管了 DNS（正常）\n")
        } else if (looksPoisoned(sysVision)) {
            sb.append("  注：系统 DNS 返回的是污染地址，App 已改用 DoH / 内置种子 IP\n")
        } else if (!dohVision.startsWith("失败") && sysVision != dohVision) {
            sb.append("  注：系统与 DoH 给出不同的 AWS 线路，属正常；App 会自动选最快的一条\n")
        }

        sb.append("\n[2] TCP / TLS\n")
        sb.append("  TCP :443   ").append(tcpVision).append("\n")
        sb.append("  TLS 手     ").append(tlsVision).append("\n")

        sb.append("\n[3] REST 接口（币安现货）\n")
        sb.append("  ping            ").append(restPing).append("\n")
        sb.append("  ticker 实际取价  ").append(restTicker).append("\n")

        sb.append("\n[4] WebSocket 升级（币安现货推送）\n")
        sb.append("  单流        ").append(wsSingle).append("\n")
        sb.append("  四流合并    ").append(wsMulti).append("\n")

        sb.append("\n[5] 内置种子 IP（DNS 全挂时的兜底）\n")
        for (ip in DohResolver.seedsOf("data-api.binance.vision")) {
            sb.append("  ").append(ip).append("   ").append(tcp(ip, 443)).append("\n")
        }

        sb.append("\n[6] App 最近一次取价\n")
        sb.append("  ").append(com.coinsentinel.oss.data.RelayConfig.sanitize(RestPoller.lastRequestInfo).replace("\n", "\n  ")).append("\n")

        // 旧版这里还有一段「api.binance.com 主站」参考测试。App 从来不请求主站
        // （现货走 data-api.binance.vision，合约走中继），那段在国内必然报红，
        // 只会让用户以为「币安连不上」——删掉，诊断页只测实际用到的通道。
        sb.append("\n[7] 合约中继（币安 fapi）\n")
        sb.append(relayText)

        return sb.toString()
    }

    /** 从中继报告里抽一句结论，给「全通」时的一行摘要用 */
    private fun relayShort(text: String): String {
        if (text.contains("未配置")) return "未配置（合约走 Gate）"
        val api = Regex("api\\s+(\\S+)").find(text)?.groupValues?.get(1)
        return if (api != null) "正常（api $api）" else "正常"
    }

    /**
     * 合约中继体检：/__capabilities 看能力与协议版本，premiumIndex 看实际取数通不通。
     * 地址留空时说明合约走 Gate.io，不算异常。
     */
    private fun relayReport(): String {
        val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        if (base.isEmpty()) return "  未配置（合约数据直连交易所）\n"

        val sb = StringBuilder()
        sb.append("  来源          ").append(com.coinsentinel.oss.data.RelayConfig.displayName()).append("\n")

        val caps = getText("$base/__capabilities", 6000)
        sb.append("  /__capabilities ").append(caps.first)
        if (caps.second.isNotEmpty()) {
            try {
                val o = JSONObject(caps.second)
                val api = o.opt("api")
                if (api != null && api != JSONObject.NULL) sb.append("  api ").append(api)
                val features = o.optJSONArray("features")
                if (features != null) {
                    val list = ArrayList<String>()
                    for (i in 0 until features.length()) {
                        features.optString(i, "").takeIf { it.isNotEmpty() }?.let { list.add(it) }
                    }
                    if (list.isNotEmpty()) sb.append("  ").append(list.joinToString(","))
                }
            } catch (e: Exception) {
                // 非 JSON 就只显示 HTTP 状态
            }
        }
        sb.append("\n")

        val batchProbe = getText("$base/fapi/batch?symbols=BTCUSDT&fmt=2", 8000)
        val fields = compactRowLen(batchProbe.second)
        sb.append("  batch 自检    ").append(batchProbe.first)
        if (fields > 0) sb.append("  每行 ").append(fields).append(" 个值")
        sb.append("\n")
        if (fields in 1..5) {
            sb.append("  ⚠ 中继偏旧：合约的「距高低点 / 回撤 / 反弹」不会触发，请更新中继\n")
        }

        val pi = getText("$base/fapi/v1/premiumIndex?symbol=BTCUSDT", 8000)
        sb.append("  premiumIndex  ").append(pi.first)
        if (pi.second.isNotEmpty()) {
            try {
                val o = JSONObject(pi.second)
                val rate = o.optString("lastFundingRate", "").toDoubleOrNull()
                val mark = o.optString("markPrice", "")
                if (rate != null) sb.append("  BTC 费率 ").append(Fmt.f("%+.4f%%", rate * 100.0))
                if (mark.isNotEmpty()) sb.append("  标记 ").append(mark)
            } catch (e: Exception) {
                // 被地区限制时返回的是 HTML，保留原始状态码即可
            }
        }
        sb.append("\n")
        return sb.toString()
    }

    /** fmt=2 响应里每行的元素个数（判断中继是否带 high/low）；解析不出来返回 0 */
    private fun compactRowLen(body: String): Int = try {
        val arr = JSONArray(body.trim())
        if (arr.length() == 0) 0 else (arr.opt(0) as? JSONArray)?.length() ?: 0
    } catch (e: Exception) {
        0
    }

    /** 同步 GET，返回 (状态+耗时, 正文) */
    private fun getText(url: String, timeoutMs: Int): Pair<String, String> {
        return try {
            val client = http.newBuilder()
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
            val t0 = System.currentTimeMillis()
            client.newCall(
                Request.Builder().url(url).header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT).build()
            ).execute().use { r ->
                val ms = System.currentTimeMillis() - t0
                "HTTP ${r.code} ${ms}ms" to (r.body?.string() ?: "")
            }
        } catch (e: Exception) {
            ("失败（" + NetError.describe(e) + "）") to ""
        }
    }

    private fun isVirtualIp(s: String): Boolean = s.contains("198.18.") || s.contains("198.19.")

    /** 国内投毒常见落点：Facebook / Twitter / Dropbox 等不相干的段 */
    private fun looksPoisoned(s: String): Boolean {
        val bad = listOf("69.63.", "31.13.", "104.244.", "108.160.", "65.49.", "202.160.", "2001::")
        return bad.any { s.contains(it) }
    }

    private fun dns(host: String): String {
        return try {
            val list = InetAddress.getAllByName(host)
            if (list.isEmpty()) "解析失败" else list.take(2).joinToString(", ") { it.hostAddress ?: "?" }
        } catch (e: Exception) {
            "解析失败（" + NetError.describe(e) + "）"
        }
    }

    private fun tcp(host: String, port: Int): String {
        return try {
            Socket().use { s ->
                val t0 = System.currentTimeMillis()
                s.connect(InetSocketAddress(host, port), 6000)
                "通 ${System.currentTimeMillis() - t0}ms"
            }
        } catch (e: Exception) {
            "不通（" + NetError.describe(e) + "）"
        }
    }

    private fun tls(host: String, port: Int): String {
        var plain: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            val t0 = System.currentTimeMillis()
            plain = Socket()
            plain.connect(InetSocketAddress(host, port), 6000)
            val f = SSLSocketFactory.getDefault() as SSLSocketFactory
            ssl = f.createSocket(plain, host, port, true) as SSLSocket
            ssl.soTimeout = 8000
            // 必须做主机名校验：透明代理可以用任意合法 CA 签一张别的域名的证书，
            // 只验链不验主机名时 startHandshake() 会成功 → 诊断报"TLS 握手 OK"，
            // 而 OkHttp 的真实请求因主机名不符全部失败（假绿，最难查的一类）。
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()
            val ms = System.currentTimeMillis() - t0
            "OK ${ms}ms"
        } catch (e: Exception) {
            "失败（" + NetError.describe(e) + "）"
        } finally {
            // 失败路径也必须关：旧写法异常时直接跳出，每点一次诊断漏一个 fd
            try {
                ssl?.close()
            } catch (e: Exception) {
                // ignore
            }
            try {
                plain?.close()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun https(url: String): String {
        return try {
            val t0 = System.currentTimeMillis()
            http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val ms = System.currentTimeMillis() - t0
                "HTTP ${r.code} ${ms}ms"
            }
        } catch (e: Exception) {
            "失败（" + NetError.describe(e) + "）"
        }
    }

    private fun ws(url: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference("超时（12s 无响应）")
        var socket: WebSocket? = null
        try {
            val req = Request.Builder().url(url).build()
            socket = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    result.set("握手成功 101")
                    latch.countDown()
                    try {
                        webSocket.close(1000, "diag")
                    } catch (e: Exception) {
                        // ignore
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    result.set("失败（" + NetError.describe(t) + "）")
                    latch.countDown()
                }
            })
            latch.await(12, TimeUnit.SECONDS)
        } catch (e: Exception) {
            result.set("异常（" + NetError.describe(e) + "）")
        } finally {
            try {
                socket?.cancel()
            } catch (e: Exception) {
                // ignore
            }
        }
        return result.get()
    }
}
