package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 五家行情源的解析。
 *
 * 第一条断言是回归保护：曾经把币安返回的 JSON 数组当对象解析，
 * 异常被吞掉后全线失败，排查方向被误导了整整一轮。
 */
class SourcesTest {

    private fun source(name: String) = Sources.all.first { it.name == name }

    // ---------- 源顺序 ----------

    @Test
    fun `币安排在第一优先`() {
        assertEquals("Binance", Sources.all.first().name)
    }

    @Test
    fun `五个源都在且顺序稳定`() {
        assertEquals(
            listOf("Binance", "Gate.io", "OKX", "KuCoin", "MEXC"),
            Sources.all.map { it.name }
        )
    }

    // ---------- 币安 ----------

    @Test
    fun `币安单个对象格式`() {
        val body = """
            {"symbol":"BTCUSDT","lastPrice":"65000.10","priceChangePercent":"2.35",
             "highPrice":"66000","lowPrice":"63000","quoteVolume":"1234567.8"}
        """.trimIndent()

        val t = Sources.parseBinance("BTCUSDT", body)
        assertNotNull(t)
        assertEquals("BTCUSDT", t!!.symbol)
        assertEquals(65000.10, t.price, 1e-9)
        assertEquals(2.35, t.changePercent, 1e-9)
        assertEquals(66000.0, t.high, 1e-9)
        assertEquals(63000.0, t.low, 1e-9)
    }

    @Test
    fun `币安数组格式也能解析_回归防护`() {
        val body = """[{"symbol":"BTCUSDT","lastPrice":"65000","priceChangePercent":"1.0"}]"""
        val t = Sources.parseBinance("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(65000.0, t!!.price, 1e-9)
    }

    @Test
    fun `币安错误响应返回 null 而不抛异常`() {
        assertNull(Sources.parseBinance("XXXUSDT", """{"code":-1121,"msg":"Invalid symbol."}"""))
        assertNull(Sources.parseBinance("BTCUSDT", """{"msg":"service unavailable"}"""))
    }

    @Test
    fun `价格为零或负数视为无效`() {
        assertNull(Sources.parseBinance("BTCUSDT", """{"lastPrice":"0"}"""))
        assertNull(Sources.parseBinance("BTCUSDT", """{"lastPrice":"-5"}"""))
    }

    @Test
    fun `缺省字段用 0 兜底而不是崩溃`() {
        val t = Sources.parseBinance("BTCUSDT", """{"lastPrice":"100"}""")
        assertNotNull(t)
        assertEquals("BTCUSDT", t!!.symbol)
        assertEquals(0.0, t.changePercent, 1e-9)
        assertEquals(0.0, t.high, 1e-9)
    }

    @Test
    fun `空响应体与非 JSON 内容不崩溃`() {
        assertNull(Sources.parseBinance("BTCUSDT", ""))
        assertNull(Sources.parseBinance("BTCUSDT", "<html>502 Bad Gateway</html>"))
        assertNull(Sources.parseBinance("BTCUSDT", "[]"))
    }

    // ---------- 币安批量 ----------

    @Test
    fun `批量解析正常条目`() {
        val body = """
            [
              {"symbol":"BTCUSDT","lastPrice":"65000","priceChangePercent":"1.0"},
              {"symbol":"ETHUSDT","lastPrice":"3200","priceChangePercent":"-0.5"}
            ]
        """.trimIndent()

        val list = Sources.parseBinanceBatch(body)
        assertEquals(2, list.size)
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), list.map { it.symbol })
        assertEquals(65000.0, list[0].price, 1e-9)
    }

    @Test
    fun `批量解析跳过坏条目`() {
        val body = """
            [
              {"symbol":"BTCUSDT","lastPrice":"65000"},
              {"symbol":"ETHUSDT"},
              {"symbol":"","lastPrice":"1"},
              {"symbol":"SOLUSDT","lastPrice":"-1"},
              {"symbol":"BNBUSDT","lastPrice":"400"}
            ]
        """.trimIndent()

        val list = Sources.parseBinanceBatch(body)
        assertEquals(listOf("BTCUSDT", "BNBUSDT"), list.map { it.symbol })
    }

    @Test
    fun `批量接口返回错误对象时给空列表_由调用方降级逐币`() {
        assertTrue(Sources.parseBinanceBatch("""{"code":-1,"msg":"err"}""").isEmpty())
        assertTrue(Sources.parseBinanceBatch("").isEmpty())
        assertTrue(Sources.parseBinanceBatch("[]").isEmpty())
    }

    @Test
    fun `批量请求把交易对编码成 JSON 数组`() {
        assertEquals(
            "%5B%22BTCUSDT%22%2C%22ETHUSDT%22%5D",
            Sources.encodeSymbols(listOf("BTCUSDT", "ETHUSDT"))
        )
    }

    @Test
    fun `批量 URL 使用 symbols 参数而不是 symbol`() {
        val src = source("Binance")
        val url = src.batchUrl!!.invoke(listOf("BTCUSDT", "ETHUSDT"))
        assertTrue(url.contains("symbols="))
        assertTrue(url.contains("%5B"))
    }

    // ---------- 其余四家 ----------

    @Test
    fun `Gate 解析`() {
        val body = """
            [{"currency_pair":"BTC_USDT","last":"65000","change_percentage":"-1.5",
              "high_24h":"66000","low_24h":"64000","quote_volume":"999"}]
        """.trimIndent()

        val t = source("Gate.io").parse("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(65000.0, t!!.price, 1e-9)
        assertEquals(-1.5, t.changePercent, 1e-9)
    }

    @Test
    fun `OKX 用 open24h 自算涨跌幅`() {
        val body = """
            {"code":"0","data":[{"instId":"BTC-USDT","last":"110","open24h":"100",
              "high24h":"120","low24h":"90","volCcy24h":"5"}]}
        """.trimIndent()

        val t = source("OKX").parse("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(110.0, t!!.price, 1e-9)
        assertEquals(10.0, t.changePercent, 1e-9)
    }

    @Test
    fun `KuCoin 的 changeRate 是小数需要乘 100`() {
        val body = """
            {"code":"200000","data":{"last":"100","changeRate":"0.05",
              "high":"110","low":"90","volValue":"5000"}}
        """.trimIndent()

        val t = source("KuCoin").parse("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(5.0, t!!.changePercent, 1e-9)
    }

    @Test
    fun `MEXC 解析`() {
        val body = """{"symbol":"BTCUSDT","lastPrice":"65000","priceChangePercent":"-2.0"}"""
        val t = source("MEXC").parse("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(65000.0, t!!.price, 1e-9)
        assertEquals(-2.0, t.changePercent, 1e-9)
    }

    @Test
    fun `OKX 返回空 data 时给 null`() {
        assertNull(source("OKX").parse("BTCUSDT", """{"code":"0","data":[]}"""))
    }

    @Test
    fun `KuCoin 缺少 data 字段时给 null`() {
        assertNull(source("KuCoin").parse("BTCUSDT", """{"code":"200000"}"""))
    }

    // ---------- 合约（币安 fapi / Gate futures）----------

    @Test
    fun `币安合约批量解析`() {
        val body = """
            [
              {"symbol":"BTCUSDT","lastPrice":"65000","priceChangePercent":"1.2",
               "highPrice":"66000","lowPrice":"64000","quoteVolume":"123.4"},
              {"symbol":"ETHUSDT","lastPrice":"3200","priceChangePercent":"-0.8"}
            ]
        """.trimIndent()

        val list = Sources.parseBinanceFutures(body)
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), list.map { it.symbol })
        assertEquals(65000.0, list[0].price, 1e-9)
        assertEquals(1.2, list[0].changePercent, 1e-9)
        assertEquals(66000.0, list[0].high, 1e-9)
        assertEquals(123.4, list[0].quoteVolume, 1e-9)
    }

    @Test
    fun `币安合约单对象也能解析`() {
        val list = Sources.parseBinanceFutures("""{"symbol":"BTCUSDT","lastPrice":"65000"}""")
        assertEquals(1, list.size)
        assertEquals(65000.0, list[0].price, 1e-9)
    }

    @Test
    fun `币安合约 fmt=2 二维数组也能解析`() {
        val body = """[["BTCUSDT","65000.5","1.2","123.4"],["ETHUSDT","3200","-0.8","99"]]"""
        val list = Sources.parseBinanceFutures(body)
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), list.map { it.symbol })
        assertEquals(65000.5, list[0].price, 1e-9)
        assertEquals(1.2, list[0].changePercent, 1e-9)
        assertEquals(123.4, list[0].quoteVolume, 1e-9)
        // 中继只回四个字段，高低价保持 0，和旧格式行为一致
        assertEquals(0.0, list[0].high, 1e-9)
        assertEquals(0.0, list[0].low, 1e-9)
    }

    @Test
    fun `币安合约 fmt=2 不丢小币种精度`() {
        // 中继把价格当字符串传就是为了这个：换成裸数字会变成 1.234e-5
        val list = Sources.parseBinanceFutures("""[["PEPEUSDT","0.00001234","5.6","1"]]""")
        assertEquals(0.00001234, list[0].price, 1e-15)
    }

    @Test
    fun `币安合约 fmt=2 跳过坏条目`() {
        // 依次是：正常 / 缺价格 / 空数组 / 空符号 / 价格为 0
        val body = """[["BTCUSDT","65000"],["ETHUSDT"],[],["","1"],["SOLUSDT","0"]]"""
        val list = Sources.parseBinanceFutures(body)
        assertEquals(listOf("BTCUSDT"), list.map { it.symbol })
    }

    @Test
    fun `币安合约 fmt=2 空数组返回空列表`() {
        assertTrue(Sources.parseBinanceFutures("[]").isEmpty())
        assertTrue(Sources.parseBinanceFutures(" [[]] ").isEmpty())
    }

    @Test
    fun `币安合约跳过坏条目与错误响应`() {
        val body = """[{"symbol":"BTCUSDT","lastPrice":"65000"},{"symbol":"ETHUSDT"},{"symbol":"","lastPrice":"1"}]"""
        assertEquals(listOf("BTCUSDT"), Sources.parseBinanceFutures(body).map { it.symbol })
        assertTrue(Sources.parseBinanceFutures("""{"code":-1,"msg":"err"}""").isEmpty())
        assertTrue(Sources.parseBinanceFutures("").isEmpty())
    }

    @Test
    fun `Gate 合约解析`() {
        val body = """
            [{"contract":"BTC_USDT","last":"82568.6","change_percentage":"0.90",
              "high_24h":"83400","low_24h":"81164.8","volume_24h_quote":"5617702140"}]
        """.trimIndent()

        val t = Sources.parseGateFutures("BTCUSDT", body)
        assertNotNull(t)
        assertEquals(82568.6, t!!.price, 1e-3)
        assertEquals(0.90, t.changePercent, 1e-9)
        assertEquals(5617702140.0, t.quoteVolume, 1e-3)
    }

    @Test
    fun `Gate 合约空数组或坏 JSON 返回 null`() {
        assertNull(Sources.parseGateFutures("BTCUSDT", "[]"))
        assertNull(Sources.parseGateFutures("BTCUSDT", "<html>"))
        assertNull(Sources.parseGateFutures("BTCUSDT", """[{"last":"0"}]"""))
    }

    @Test
    fun `合约交易对转换`() {
        assertEquals("BTC_USDT", Sources.gateFuturesContract("BTCUSDT"))
        assertEquals("ETH_USDT", Sources.gateFuturesContract("ETHUSDT"))
        assertEquals("BTC_USD", Sources.gateFuturesContract("BTC_USD"))
    }

    // ---------- URL 构造 ----------

    @Test
    fun `各家 URL 都带上了交易对`() {
        assertTrue(source("Binance").buildUrl("BTCUSDT").contains("BTCUSDT"))
        assertTrue(source("Gate.io").buildUrl("BTCUSDT").contains("BTC_USDT"))
        assertTrue(source("OKX").buildUrl("BTCUSDT").contains("BTC-USDT"))
        assertTrue(source("KuCoin").buildUrl("BTCUSDT").contains("BTC-USDT"))
        assertTrue(source("MEXC").buildUrl("BTCUSDT").contains("BTCUSDT"))
    }

    @Test
    fun `只有币安支持批量`() {
        assertEquals(listOf("Binance"), Sources.all.filter { it.batchUrl != null }.map { it.name })
    }

    @Test
    fun `单币解析忽略响应里被篡改的 symbol`() {
        val t = Sources.parseBinance("BTCUSDT", """{"symbol":"=HYPERLINK(\"http://evil\")","lastPrice":"100"}""")
        assertNotNull(t)
        assertEquals("BTCUSDT", t!!.symbol)
    }

    @Test
    fun `批量结果只保留请求过的 symbol 并规范大小写`() {
        val body = """
            [
              {"symbol":"btcusdt","lastPrice":"65000"},
              {"symbol":"=1+1","lastPrice":"1"},
              {"symbol":"ETHUSDT","lastPrice":"3000"}
            ]
        """.trimIndent()
        val parsed = Sources.parseBinanceBatch(body)
        val only = Sources.onlyRequested(parsed, listOf("BTCUSDT"))
        assertEquals(1, only.size)
        assertEquals("BTCUSDT", only[0].symbol)
        assertEquals(65000.0, only[0].price, 1e-9)
        assertTrue(Sources.onlyRequested(parsed, emptyList()).isEmpty())
    }
}
