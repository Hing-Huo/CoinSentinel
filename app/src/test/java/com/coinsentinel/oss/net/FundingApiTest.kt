package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 资金费率解析。
 *
 * Gate.io 返回的是小数费率（0.0001），界面与规则里统一用百分比（0.01），
 * 这个 100 倍换算写错就会让「费率 ≥ 0.05%」这类条件永远不成立或永远成立。
 */
class FundingApiTest {

    @Test
    fun `费率从小数换算成百分比`() {
        val body = """
            {"name":"BTC_USDT","funding_rate":"0.0001","funding_rate_indicative":"0.0001",
             "funding_interval":28800,"funding_next_apply":1792454400,
             "mark_price":"81937.51","index_price":"81969.64"}
        """.trimIndent()

        val info = FundingApi.parse(body)
        checkNotNull(info)
        assertEquals(0.01, info.ratePct, 1e-9)
        assertEquals(28800, info.intervalSec)
        assertEquals(1792454400L, info.nextApplySec)
    }

    @Test
    fun `负费率表示空头付费`() {
        val info = FundingApi.parse("""{"funding_rate":"-0.00025","funding_interval":28800}""")
        checkNotNull(info)
        assertEquals(-0.025, info.ratePct, 1e-9)
    }

    @Test
    fun `缺少费率字段时返回 null`() {
        assertNull(FundingApi.parse("""{"name":"BTC_USDT"}"""))
        assertNull(FundingApi.parse("""{"funding_rate":"abc"}"""))
        assertNull(FundingApi.parse(""))
        assertNull(FundingApi.parse("<html>502</html>"))
    }

    @Test
    fun `交易对转成 Gate 合约格式`() {
        assertEquals("BTC_USDT", FundingApi.gateSymbol("BTCUSDT"))
        assertEquals("ETH_USDT", FundingApi.gateSymbol("ETHUSDT"))
        assertEquals("SOL_USDT", FundingApi.gateSymbol("SOLUSDT"))
    }

    @Test
    fun `币安 premiumIndex 解析费率与结算时间`() {
        val body = """
            {"symbol":"BTCUSDT","markPrice":"81123.12","indexPrice":"81111.23",
             "lastFundingRate":"0.00010000","interestRate":"0.00010000",
             "nextFundingTime":1760976000000,"time":1760963890000}
        """.trimIndent()

        val info = FundingApi.parseBinance(body)
        checkNotNull(info)
        // 币安费率也是小数，同样要 ×100
        assertEquals(0.01, info.ratePct, 1e-9)
        // premiumIndex 不返回结算间隔，固定 0；
        // nextFundingTime - time = 12110s 只是「距下次结算」，不是 8 小时周期
        assertEquals(0, info.intervalSec)
        assertEquals(1760976000L, info.nextApplySec)
    }

    @Test
    fun `币安返回 451 或空时解析为 null 回落 Gate`() {
        assertNull(FundingApi.parseBinance(""))
        assertNull(FundingApi.parseBinance("<html>451</html>"))
        assertNull(FundingApi.parseBinance("""{"symbol":"BTCUSDT"}"""))
    }
}
