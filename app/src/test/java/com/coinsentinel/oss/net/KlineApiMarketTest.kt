package com.coinsentinel.oss.net

import com.coinsentinel.oss.data.RelayConfig
import com.coinsentinel.oss.data.SymbolAlias
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 走势 K 线的市场路由。
 *
 * 核心回归：美股代币（SNDKUSDT 等）只在币安合约市场上市，现货接口返回 -1121；
 * 走势弹窗必须能走 `/fapi/v1/klines` 并在现货失败时自动回退到合约。
 */
class KlineApiMarketTest {

    @Test
    fun `现货路径使用 api v3 且保持用户符号`() {
        val url = KlineApi.klineUrl("SNDKUSDT", "1h", 25, futures = false)
        assertTrue(url, url.contains("/api/v3/klines?symbol=SNDKUSDT&interval=1h&limit=25"))
        assertTrue(url, url.startsWith(RelayConfig.effectiveBase().ifEmpty { "https://data-api.binance.vision" }))
    }

    @Test
    fun `合约路径使用 fapi 且支持美股代币符号`() {
        val url = KlineApi.klineUrl("SNDKUSDT", "1h", 25, futures = true)
        assertTrue(url, url.contains("/fapi/v1/klines?symbol=SNDKUSDT&interval=1h&limit=25"))
        assertTrue(url, url.startsWith(RelayConfig.effectiveBase().ifEmpty { "https://fapi.binance.com" }))
    }

    @Test
    fun `1000 前缀只在合约侧展开`() {
        SymbolAlias.markNeeds1000("PEPEUSDT")
        try {
            val fut = KlineApi.klineUrl("PEPEUSDT", "5m", 2, futures = true)
            val spot = KlineApi.klineUrl("PEPEUSDT", "5m", 2, futures = false)
            assertTrue(fut, fut.contains("symbol=1000PEPEUSDT"))
            assertTrue(spot, spot.contains("symbol=PEPEUSDT"))
        } finally {
            SymbolAlias.unmark("PEPEUSDT")
        }
    }
}