package com.coinsentinel.oss.net

import android.os.Handler
import android.os.Looper
import com.coinsentinel.oss.data.Numbers
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.Store
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 背离雷达的取数层。
 *
 * 为什么在服务端算：客户端要算这个，每个币得发 2 个请求（持仓历史 + K 线），
 * 150 个币就是 300 次，手机上跑一轮一分半、还费电。服务端并发处理，
 * 2~3 秒出结果，客户端一次请求拿到全部榜单（响应约 2KB）。
 *
 * 服务端地址来自 [RelayConfig]，与其它中继接口共用同一 base。
 */
object DivergenceApi {

    /**
     * 解析实际要用的服务端地址。没有中继时返回空串，由 [fetch] 给出明确提示。
     * 每次调用现读，改完设置立刻生效。
     */
    fun resolveBase(configured: String): String =
        com.coinsentinel.oss.data.RelayConfig.effectiveBase(configured)

    private fun base(): String = com.coinsentinel.oss.data.RelayConfig.effectiveBase()

    /** 一条信号。div = oi - px，正值表示持仓领先价格 */
    data class Sig(
        val sym: String,
        val oi: Double,
        val px: Double,
        val div: Double,
        val vol: Long
    )

    /** 一个周期下的完整榜单。groups 的 key 固定为六类，顺序即展示顺序 */
    data class Result(
        val period: String,
        /**
         * 服务端实际用的窗口，格式「周期×N」。
         *
         * N 是参与计算的 K 线根数，跨度 = (N−1) × 周期：
         * 5m 用 5m×2（2 根 → 5 分钟），10m 用 5m×3（3 根 → 10 分钟）。
         */
        val window: String,
        val ts: Long,
        val sample: Int,
        val valid: Int,
        val ms: Long,
        /** "HIT" / "MISS"。HIT 时 ms 是上一次构建的耗时，不能当"本次延迟"给用户看 */
        val cache: String,
        /** 服务端当前生效的三个阈值，界面直接展示，避免"为什么这个币上榜了"的疑问 */
        val minOi: Double,
        val minDiv: Double,
        val minExt: Double,
        val groups: Map<String, List<Sig>>
    )

    /** 类别 key → 中文标题。顺序就是界面上的分组顺序 */
    val GROUPS = linkedMapOf(
        "planter" to "庄家建仓 · 持仓升、价格没跟",
        "pullback" to "回调压力 · 双涨但持仓涨更多",
        "resonance" to "多头共振 · 资金价格齐涨",
        "breakout" to "强势突破 · 价格涨、持仓反降",
        "panic" to "恐慌抛售 · 双杀",
        "extreme" to "极端背离"
    )

    private val main = Handler(Looper.getMainLooper())

    private val http: OkHttpClient = Http.derive {
        connectTimeout(10, TimeUnit.SECONDS)
        readTimeout(20, TimeUnit.SECONDS)
        callTimeout(25, TimeUnit.SECONDS)
    }

    /**
     * 拉 2 小时榜单（唯一保留周期）。
     * 回调都在主线程，调用方可以直接改 UI。
     */
    fun fetch(cb: (Result?, String?) -> Unit) {
        val base = base()
        if (base.isEmpty()) {
            cb(null, "未配置中继，背离雷达不可用")
            return
        }
        val req = Request.Builder()
            .url("$base/scan?period=2h&top=400")
            .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                main.post { cb(null, e.message ?: "网络失败") }
            }

            override fun onResponse(call: Call, response: Response) {
                // 整个响应处理都在 try 里：body.string() 在服务端 25s 掐断 / 切网时会抛
                // IOException，旧写法只有 parse() 在 try 内，异常会冒到 OkHttp 线程，
                // 下面的 cb 永不执行 → 页面永久"加载中"。
                val out = try {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            null to ("HTTP ${r.code}")
                        } else {
                            val s = r.body?.string() ?: ""
                            try {
                                parse(s)
                            } catch (e: Exception) {
                                null to ("解析失败：${e.message}")
                            }
                        }
                    }
                } catch (e: Exception) {
                    null to ("读取响应失败：${e.message}")
                }
                main.post { cb(out.first, out.second) }
            }
        })
    }

    /** 单独抽出来便于单测：纯字符串进、结构体出，不依赖网络 */
    fun parse(json: String): Pair<Result?, String?> {
        val o = JSONObject(json)
        if (!o.optBoolean("ok", false)) return null to (o.optString("error").ifEmpty { "服务端返回失败" })
        val b = o.optJSONObject("buckets") ?: return null to "缺少 buckets"
        val g = LinkedHashMap<String, List<Sig>>()
        for (k in GROUPS.keys) {
            val arr = b.optJSONArray(k) ?: continue
            val list = ArrayList<Sig>(arr.length())
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val sym = r.optString("sym")
                // 缺字段的条目会在榜上显示一行空白，直接跳过
                if (sym.isBlank()) continue
                // 走 sanitize：JSON 里出现 NaN（服务端某个除法除零）会让颜色判断全线失效，
                // 且 fmt 出来是 "NaN%" 直接显示在榜上
                list.add(
                    Sig(
                        sym = sym,
                        oi = Numbers.sanitize(r.optDouble("oi", 0.0), 0.0),
                        px = Numbers.sanitize(r.optDouble("px", 0.0), 0.0),
                        div = Numbers.sanitize(r.optDouble("div", 0.0), 0.0),
                        vol = r.optLong("vol", 0L)
                    )
                )
            }
            g[k] = list
        }
        return Result(
            period = o.optString("period", "5m"),
            window = o.optString("window", ""),
            ts = o.optLong("ts", System.currentTimeMillis()),
            sample = o.optInt("sample", 0),
            valid = o.optInt("valid", 0),
            ms = o.optLong("ms", 0L),
            cache = o.optString("cache", ""),
            // 阈值也要走 sanitize：服务端给 "NaN" 时界面会显示「阈值 ≥ NaN」
            minOi = Numbers.sanitize(o.optDouble("minOi", 0.0), 0.0),
            minDiv = Numbers.sanitize(o.optDouble("minDiv", 0.0), 0.0),
            minExt = Numbers.sanitize(o.optDouble("minExt", 0.0), 0.0),
            groups = g
        ) to null
    }
}
