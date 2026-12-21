package com.coinsentinel.oss.net

import com.coinsentinel.oss.data.SymbolAlias
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 市场洞察仅保留的三项数据：价格由界面从 TickerBus 读取，这里只取币安持仓量与资金费率。 */
data class Insight(
    val fundingRate: Double = 0.0,
    val hasFunding: Boolean = false,
    val openInterest: Double = 0.0,
    val openInterestUsd: Double = 0.0,
    val markPrice: Double = 0.0
)

/**
 * 市场洞察取数：币安 USD-M 永续的 openInterest + premiumIndex。
 *
 * 有中继走中继，无中继直连 fapi.binance.com；不回落 Gate、不做多交易所聚合。
 */
object InsightApi {

    private val http: OkHttpClient by lazy {
        Http.derive {
            connectTimeout(8, TimeUnit.SECONDS)
            readTimeout(12, TimeUnit.SECONDS)
            callTimeout(15, TimeUnit.SECONDS)
        }
    }

    fun fetch(symbol: String, cb: (Insight) -> Unit) {
        val exchangeSymbol = SymbolAlias.futures(symbol)
        val piUrl = RelayRouter.futures("/fapi/v1/premiumIndex?symbol=$exchangeSymbol")
        val oiUrl = RelayRouter.futures("/fapi/v1/openInterest?symbol=$exchangeSymbol")

        var fundingRate = 0.0
        var hasFunding = false
        var mark = 0.0
        var oiQty = 0.0
        val todo = AtomicInteger(2)
        val done = AtomicBoolean(false)

        fun finish() {
            if (todo.decrementAndGet() == 0 && done.compareAndSet(false, true)) {
                cb(
                    Insight(
                        fundingRate = fundingRate,
                        hasFunding = hasFunding,
                        openInterest = oiQty,
                        openInterestUsd = if (mark > 0) oiQty * mark else 0.0,
                        markPrice = mark
                    )
                )
            }
        }

        fun fail() {
            if (done.compareAndSet(false, true)) cb(Insight())
        }

        try {
            http.newCall(Request.Builder().url(piUrl).header("User-Agent", Http.USER_AGENT).build())
                .enqueue(object : Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) = fail()
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { r ->
                                if (!r.isSuccessful) { fail(); return }
                                val o = JSONObject(r.body?.string() ?: "")
                                fundingRate = (o.optString("lastFundingRate", "0").toDoubleOrNull() ?: 0.0) * 100.0
                                hasFunding = o.has("lastFundingRate")
                                mark = o.optString("markPrice", "0").toDoubleOrNull() ?: 0.0
                                finish()
                            }
                        } catch (e: Exception) {
                            fail()
                        }
                    }
                })

            http.newCall(Request.Builder().url(oiUrl).header("User-Agent", Http.USER_AGENT).build())
                .enqueue(object : Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) = fail()
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { r ->
                                if (!r.isSuccessful) { fail(); return }
                                val o = JSONObject(r.body?.string() ?: "")
                                oiQty = o.optString("openInterest", "0").toDoubleOrNull() ?: 0.0
                                finish()
                            }
                        } catch (e: Exception) {
                            fail()
                        }
                    }
                })
        } catch (e: Exception) {
            fail()
        }
    }
}
