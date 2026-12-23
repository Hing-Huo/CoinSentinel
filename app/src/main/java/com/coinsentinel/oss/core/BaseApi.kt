package com.coinsentinel.oss.core

import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.net.Http
import com.coinsentinel.oss.net.NetError
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.json.JSONObject

/**
 * 网络层统一入口（重构 P2 公共层）。
 *
 * 为什么收编：依赖中继的接口各自实现
 * baseUrl 派生、query 拼接、错误文案与重试，写法漂移（曾有接口调用了
 * 不存在的 NetError.http）。统一后：接口只声明 path 与解析，传输与错误口径一致。
 *
 * base 统一来自 [com.coinsentinel.oss.data.RelayConfig]，
 * 与事件接口同一 DoH 种子保护，不另起第二套地址逻辑。
 */
object BaseApi {

    /** 统一 UA（版本号由 App 启动时注入，见 Http.USER_AGENT） */
    private val UA: String get() = com.coinsentinel.oss.net.Http.USER_AGENT

    /** 当前中继 base（每次现读配置，改完中继立刻生效） */
    fun baseUrl(): String = com.coinsentinel.oss.data.RelayConfig.effectiveBase()

    private const val NO_RELAY = "未配置中继，请到设置中填写"

    /**
     * GET：`cb(body, err)`，err 为可读中文原因（含服务端 error 字段）。
     *
     * body.string() 的读取异常统一在内部兜底：服务端 8s 掐断/切网时不会把异常
     * 冒到 OkHttp 线程导致 cb 永不执行（旧版因此永久「加载中」）。
     */
    fun get(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        client: OkHttpClient = Http.base,
        maxBodyBytes: Long = 0L,
        cb: (String?, String?) -> Unit
    ) {
        val base = baseUrl()
        if (base.isEmpty()) {
            cb(null, NO_RELAY)
            return
        }
        val root = base + path
        val url = try {
            val u = root.toHttpUrl()
            if (params.isEmpty()) u else {
                val b = u.newBuilder()
                for ((k, v) in params) b.addQueryParameter(k, v)
                b.build()
            }
        } catch (e: IllegalArgumentException) {
            cb(null, "地址格式不对（${e.message}）")
            return
        }
        val req = try {
            Request.Builder().url(url).header("User-Agent", UA).build()
        } catch (e: IllegalArgumentException) {
            cb(null, "地址格式不对（${e.message}）")
            return
        }
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                val msg = NetError.describe(e)
                Diag.error("api", "$path $msg")
                cb(null, msg)
            }

            override fun onResponse(call: Call, response: Response) {
                val out = try {
                    response.use { r ->
                        val body = readBody(r, maxBodyBytes)
                        if (r.isSuccessful) body to null else null to httpError(r.code, body)
                    }
                } catch (e: Exception) {
                    null to "读取响应失败（${e.message}）"
                }
                if (out.second != null) Diag.error("api", "$path ${out.second}")
                cb(out.first, out.second)
            }
        })
    }

    /** 有上限地读取响应体，防止异常/恶意中继返回超大响应拖垮客户端。 */
    private fun readBody(r: Response, maxBodyBytes: Long): String {
        val body = r.body ?: return ""
        if (maxBodyBytes <= 0L) return body.string()
        val source = body.source()
        val out = Buffer()
        val chunk = Buffer()
        while (true) {
            val n = source.read(chunk, 8192L)
            if (n == -1L) break
            if (out.size + n > maxBodyBytes) throw java.io.IOException("response too large")
            out.write(chunk, n)
        }
        return out.readUtf8()
    }

    /** JSON POST：与 [get] 同一错误口径与响应体上限 */
    fun postJson(
        path: String,
        payload: JSONObject,
        client: OkHttpClient = Http.base,
        maxBodyBytes: Long = 512 * 1024,
        cb: (String?, String?) -> Unit
    ) {
        val base = baseUrl()
        if (base.isEmpty()) {
            cb(null, NO_RELAY)
            return
        }
        val req = try {
            Request.Builder()
                .url(base + path)
                .header("User-Agent", UA)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
        } catch (e: IllegalArgumentException) {
            cb(null, "地址格式不对（${e.message}）")
            return
        }
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                val msg = NetError.describe(e)
                Diag.error("api", "$path $msg")
                cb(null, msg)
            }

            override fun onResponse(call: Call, response: Response) {
                val out = try {
                    response.use { r ->
                        val body = readBody(r, maxBodyBytes)
                        if (r.isSuccessful) body to null else null to httpError(r.code, body)
                    }
                } catch (e: Exception) {
                    null to "读取响应失败（${e.message}）"
                }
                if (out.second != null) Diag.error("api", "$path ${out.second}")
                cb(out.first, out.second)
            }
        })
    }

    /**
     * HTTP 状态码 → 可读原因（全站统一，替代各 Api 私有实现）。
     * 服务端 body 的 error 文案保留细节，不让用户去猜英文错误码。
     */
    fun httpError(code: Int, body: String): String {
        val detail = try {
            JSONObject(body).optString("error").trim()
        } catch (e: Exception) {
            ""
        }
        return when (code) {
            400 -> if (detail.isEmpty()) "参数错误（400）" else "参数错误：$detail"
            404 -> if (detail.isEmpty()) "接口或资源不存在（404）" else "接口或资源不存在：$detail"
            503 -> if (detail.isEmpty()) "服务不可用（503）" else "服务不可用：$detail"
            502 -> if (detail.isEmpty()) "上游抓取失败（502）" else "上游抓取失败：$detail"
            405 -> "接口不支持该请求（405）"
            429 -> "请求过于频繁（429）"
            else -> "HTTP $code"
        }
    }
}