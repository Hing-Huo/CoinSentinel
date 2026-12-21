package com.coinsentinel.oss.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 中继地址归一化。
 *
 * 用户经常只填 `xxx.example.test`，少了 `https://`。OkHttp 遇到没有 scheme 的 URL
 * 会直接抛 IllegalArgumentException，结果就是「中继失败」但看不出原因。
 * 这里统一补全并去掉尾部斜杠，所有用到 futuresApi / customApi 的地方都走它。
 *
 * 为什么要自己校验一遍，而不是"补完就直接用"：
 *  - `trimEnd('/')` 如果排在补 scheme 之前，`https://` 会被削成 `https:`，
 *    再补成 `https://https:` —— OkHttp 居然认这个串，把 `https` 当主机名，
 *    于是地址填错的表现是「DNS 失败」，日志里看不出是地址本身写错了；
 *  - 从聊天/文档里复制容易带引号，`"https://a.com"` 会被解析成主机 `"https`；
 *  - 带 query 的地址（`...?token=x`）拼上 `/fapi/batch` 后整段路径会掉进 query。
 *
 * 所以这里用 HttpUrl 解析后**重建**一个规范形式的 base URL（丢掉 query / fragment），
 * 并用主机白名单挡住怪字符。返回空串表示"这个地址没法用"，等价于未配置 ——
 * 调用方会走回落链路，而不是拿一个看起来能用的串去撞运气。
 */
object RelayUrl {

    /** 合法主机的字符集：字母数字、点、横线。中文域名已被 HttpUrl 转成 xn-- 形式 */
    private val HOST_CHARS = Regex("^[A-Za-z0-9.\\-]+$")

    /** IPv6 字面量，HttpUrl 会带方括号 */
    private val IPV6 = Regex("^\\[[0-9A-Fa-f:.]+\\]$")

    fun normalize(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return ""

        val lower = v.lowercase()
        val hasHttp = lower.startsWith("http://") || lower.startsWith("https://")
        // 以 http 开头但不是完整 scheme（`https:`、`http:/x.com`、光写个 `https`）都是写错了。
        // 放过它们会被拼成 `https://https:` 这种串，OkHttp 认、把 https 当主机名，
        // 表现成"DNS 失败"，完全看不出是地址本身的问题。
        if (!hasHttp && lower.startsWith("http")) return ""
        // ftp:// / ws:// 这些不是中继地址，别硬拼成 https://ftp//
        if (!hasHttp && lower.contains("://")) return ""

        val withScheme = if (hasHttp) v else "https://$v"

        // 端口越界、主机为空、畸形转义都由这里挡掉（返回 null 而不是抛）
        val url = withScheme.toHttpUrlOrNull() ?: return ""
        val host = url.host
        if (host.isEmpty()) return ""
        if (!IPV6.matches(host) && !HOST_CHARS.matches(host)) return ""

        val defaultPort = if (url.isHttps) 443 else 80
        val port = if (url.port == defaultPort) "" else ":${url.port}"
        val path = url.encodedPath.trimEnd('/')
        // 带 query 的地址没法用：所有调用点都会在 base 后面直接拼 "/fapi/..."，
        // 于是 "?token=xxx" 会被推进路径里（整段路径掉进 query）。以前是**静默丢掉** query，
        // 表现成"中继明明配了却 401"。这里改成明确拒绝并留日志，调用方按"未配置"回落。
        if (!url.encodedQuery.isNullOrEmpty() || !url.encodedFragment.isNullOrEmpty()) {
            android.util.Log.w(
                "RelayUrl",
                "中继地址不支持 query/fragment（会把路径拼进 query），已按未配置处理: $v"
            )
            return ""
        }
        // userinfo 保留：自建中继常用 https://user:pass@host 鉴权，丢掉就等于 401
        val userInfo = if (url.encodedUsername.isEmpty()) {
            ""
        } else if (url.encodedPassword.isEmpty()) {
            url.encodedUsername + "@"
        } else {
            url.encodedUsername + ":" + url.encodedPassword + "@"
        }
        return "${url.scheme}://$userInfo$host$port$path"
    }

    /**
     * 日志/界面摘要用：只保留 scheme://host，路径（可能含 token）一律隐藏。
     * 空串或无法解析时返回空串/`***`，绝不回显原文。
     */
    fun redact(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return ""
        return try {
            val u = withScheme(v).toHttpUrlOrNull() ?: return "***"
            "${u.scheme}://${u.host}"
        } catch (e: Exception) {
            "***"
        }
    }

    private fun withScheme(raw: String): String {
        val lower = raw.lowercase()
        return if (lower.startsWith("http://") || lower.startsWith("https://")) raw else "https://$raw"
    }

    /**
     * 盘口（深度）实际要用的地址。
     *
     * 优先用专用的 [depthApi]；留空则回退到合约中继 [futuresApi]（与以前的单地址行为一致）。
     * 单独开一个地址的典型用途：把深度挪到另一个函数上，因为盘口是单次响应最大的请求
     * （合约 1000 档约 42KB），而事件函数的「外网出流量」是免费额度里唯一会被用满的项。
     *
     * 两个地址都归一化后再比较/返回：用户可能只给其中一个补了 `https://`，
     * 直接比较原始串会误判成"两个不同地址"。
     */
    fun depthEndpoint(futuresApi: String, depthApi: String): String {
        val d = normalize(depthApi)
        if (d.isNotEmpty()) return d
        return normalize(futuresApi)
    }
}
