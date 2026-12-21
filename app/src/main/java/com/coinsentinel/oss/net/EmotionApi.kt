package com.coinsentinel.oss.net

import com.coinsentinel.oss.data.RelayConfig
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 市场情绪：只保留恐慌贪婪指数（0–100）。
 *
 * 优先走中继 `/emotion`（统一缓存）；未配置中继时直连公开的 alternative.me。
 * 只解析数值，不保留标签、历史、资金面等任何附加数据。
 */
object EmotionApi {

    data class Fear(val value: Int)

    private val http: OkHttpClient by lazy {
        Http.derive {
            connectTimeout(8, TimeUnit.SECONDS)
            readTimeout(8, TimeUnit.SECONDS)
            callTimeout(10, TimeUnit.SECONDS)
        }
    }

    private const val DIRECT_URL = "https://api.alternative.me/fng/?limit=1"

    fun fetch(cb: (Fear?, String?) -> Unit) {
        val base = RelayConfig.effectiveBase()
        val url = if (base.isNotEmpty()) "$base/emotion" else DIRECT_URL
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Http.USER_AGENT)
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                cb(null, e.message ?: "网络失败")
            }

            override fun onResponse(call: Call, response: Response) {
                val out = try {
                    response.use { r ->
                        if (!r.isSuccessful) null to ("HTTP ${r.code}")
                        else {
                            val body = r.body?.string() ?: ""
                            val f = parse(body)
                            if (f != null) f to null else null to "返回内容无法解析"
                        }
                    }
                } catch (e: Exception) {
                    null to "读取响应失败：${e.message}"
                }
                cb(out.first, out.second)
            }
        })
    }

    /** 同时兼容中继 `{fear:{value}}` 与 alternative.me `{data:[{value}]}`。 */
    fun parse(body: String): Fear? = try {
        val o = JSONObject(body)
        val v = when {
            o.optJSONObject("fear") != null -> o.optJSONObject("fear")?.optInt("value", -1) ?: -1
            else -> o.optJSONArray("data")?.optJSONObject(0)?.optString("value")?.toIntOrNull() ?: -1
        }
        if (v in 0..100) Fear(v) else null
    } catch (e: Exception) {
        null
    }
}
