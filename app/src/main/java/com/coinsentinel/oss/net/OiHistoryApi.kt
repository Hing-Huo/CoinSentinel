package com.coinsentinel.oss.net

import com.coinsentinel.oss.core.BaseApi
import com.coinsentinel.oss.data.Numbers
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 服务器实时库（market.db）里的 5m 持仓/价格序列。
 *
 * 用途只有一个：**报警真实性验证**。报警是八所合计持仓，而这里是币安单所口径，
 * 两者不能直接比绝对量，只能比「同一时间窗内的变化方向与量级」——验证器按这个前提
 * 设计，结果说明里也会明确标注口径差异，绝不把单所数据说成「全市场」。
 *
 * `/history/oi` 只保留最近 30 天（720 小时），更早的报警直接返回「无法确认」，
 * 不去归档库里硬凑一条时间不连续的数据。
 */
object OiHistoryApi {

    data class Point(val t: Long, val oiUsd: Double, val px: Double)

    /**
     * @param hours 1–720；调用方按报警时间自行裁剪，避免无谓的整段传输
     */
    fun fetch(symbol: String, hours: Int, cb: (List<Point>?, String?) -> Unit) {
        BaseApi.get(
            "/history/oi",
            listOf("symbol" to symbol, "hours" to hours.coerceIn(1, 720).toString()),
            // 验证是用户主动点击的短请求：给 20 秒总超时，避免服务器慢时永远停在「验证中」
            client = Http.derive { callTimeout(20, TimeUnit.SECONDS) }
        ) { body, err ->
            when {
                body == null -> cb(null, err ?: "请求失败")
                else -> {
                    val points = parse(body)
                    if (points == null) cb(null, "历史数据返回无法解析") else cb(points, null)
                }
            }
        }
    }

    /**
     * 解析 `{"symbol":"BTCUSDT","points":[{"t":…,"oiUsd":…,"px":…}]}`。
     *
     * 缺字段/NaN/非正数的点直接丢弃；同一时间戳重复时保留后出现的。
     * 返回 null 表示响应不是可识别的历史结构（例如服务端 error），
     * 返回空列表表示结构正确但确实没有数据——两者在验证结果里文案不同。
     */
    fun parse(body: String): List<Point>? = try {
        val o = JSONObject(body)
        if (o.has("error")) {
            null
        } else {
            val arr = o.optJSONArray("points")
            if (arr == null) {
                null
            } else {
                val byTs = LinkedHashMap<Long, Point>()
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val t = row.optLong("t", 0L)
                    val oi = Numbers.parse(row.opt("oiUsd")?.toString())
                    val px = Numbers.parse(row.opt("px")?.toString())
                    if (t <= 0L || oi == null || px == null || oi <= 0.0 || px <= 0.0) continue
                    byTs[t] = Point(t, oi, px)
                }
                byTs.values.sortedBy { it.t }
            }
        }
    } catch (e: Exception) {
        null
    }
}
