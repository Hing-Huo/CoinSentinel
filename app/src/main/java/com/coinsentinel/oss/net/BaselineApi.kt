package com.coinsentinel.oss.net

import com.coinsentinel.oss.data.Numbers
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.Store
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/**
 * 历史基准：服务器上 4 年归档库的分位分布，以及服务端给出的「当前值 vs 历史」判断。
 *
 * 数据来自 `/history/baseline`（`archive_query.py`），归档库与实时 `market.db`
 * **时间不连续**，服务端只做同口径横向比对、不拼接时间序列；App 不重算任何分位。
 *
 * 口径红线：`null` 表示「没有数据」，绝不渲染成 0。所有数字走 `Numbers.parse`，
 * NaN / Infinity 一律当缺数据（项目硬规则，见 data/Numbers.kt）。
 */
object BaselineApi {

    data class Q(
        val n: Int,
        val p10: Double?,
        val p50: Double?,
        val p90: Double?,
        val min: Double?,
        val max: Double?
    )

    data class Current(
        val ok: Boolean,
        val ts: Long,
        val oiChg5mPct: Double?,
        val pxChg5mPct: Double?,
        val oiPercentile: Double?,
        val judgement: String?,
        val reason: String?
    )

    data class Baseline(
        val symbol: String,
        val window: String,
        val klineBars: Int,
        val klineFrom: Long?,
        val klineTo: Long?,
        val ret: Q,
        val range: Q,
        val oiPoints: Int,
        val oiFrom: Long?,
        val oiTo: Long?,
        val oiChg: Q,
        val fundingPoints: Int,
        val fundingRate: Q,
        val current: Current?,
        val note: String
    )

    private fun base(): String = com.coinsentinel.oss.data.RelayConfig.effectiveBase()

    /** 只读 JSON 数字：null / NaN / Infinity / 非数字一律返回 null，不回退 0。 */
    private fun d(o: JSONObject, key: String): Double? =
        if (o.isNull(key)) null else Numbers.parse(o.opt(key)?.toString())

    private fun l(o: JSONObject, key: String): Long? =
        if (o.isNull(key)) null else o.optLong(key, 0L)

    private fun q(o: JSONObject?): Q = if (o == null) {
        Q(0, null, null, null, null, null)
    } else {
        Q(
            n = o.optInt("n", 0),
            p10 = d(o, "p10"), p50 = d(o, "p50"), p90 = d(o, "p90"),
            min = d(o, "min"), max = d(o, "max")
        )
    }

    fun fetch(symbol: String, window: String, cb: (Baseline?, String?) -> Unit) {
        // 传输与错误口径统一走 BaseApi（重构 P2 公共层）
        com.coinsentinel.oss.core.BaseApi.get(
            "/history/baseline", listOf("symbol" to symbol, "window" to window)
        ) { body, err ->
            val b = if (body != null) parse(body) else null
            when {
                b != null -> cb(b, null)
                err != null -> cb(null, err)
                else -> cb(null, "返回内容无法解析")
            }
        }
    }

    fun parse(body: String): Baseline? = try {
        val o = JSONObject(body)
        if (!o.optBoolean("ok", false)) {
            null
        } else {
            val k = o.optJSONObject("kline1h")
            val oi = o.optJSONObject("oi5m")
            val f = o.optJSONObject("funding")
            val cur = o.optJSONObject("current")?.let {
                Current(
                    ok = it.optBoolean("ok", false),
                    ts = it.optLong("ts", 0L),
                    oiChg5mPct = d(it, "oiChg5mPct"),
                    pxChg5mPct = d(it, "pxChg5mPct"),
                    oiPercentile = d(it, "oiPercentile"),
                    judgement = if (it.isNull("judgement")) null else it.optString("judgement"),
                    reason = if (it.isNull("reason")) null else it.optString("reason")
                )
            }
            Baseline(
                symbol = o.optString("symbol"),
                window = o.optString("window"),
                klineBars = k?.optInt("bars", 0) ?: 0,
                klineFrom = if (k == null) null else l(k, "from"),
                klineTo = if (k == null) null else l(k, "to"),
                ret = q(k?.optJSONObject("retPct")),
                range = q(k?.optJSONObject("rangePct")),
                oiPoints = oi?.optInt("points", 0) ?: 0,
                oiFrom = if (oi == null) null else l(oi, "from"),
                oiTo = if (oi == null) null else l(oi, "to"),
                oiChg = q(oi?.optJSONObject("chgPct")),
                fundingPoints = f?.optInt("points", 0) ?: 0,
                fundingRate = q(f?.optJSONObject("rate")),
                current = cur,
                note = o.optString("note", "")
            )
        }
    } catch (e: Exception) {
        null
    }
}
