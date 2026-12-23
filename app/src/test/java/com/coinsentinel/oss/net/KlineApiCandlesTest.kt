package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** K 线解析：回测与回看都靠它，字段下标错了会算出完全错误的结论 */
class KlineApiCandlesTest {

    private val sample = """
        [
          [1700000000000,"100.0","101.5","99.5","101.0","12.0",1700000299999,"1234567.5",100,"6.0","0","0"],
          [1700000300000,"101.0","102.0","100.0","100.2","8.0",1700000599999,"800000.0",90,"4.0","0","0"]
        ]
    """.trimIndent()

    @Test
    fun `解析出时间与收盘价`() {
        val list = KlineApi.parseCandles(sample)
        assertEquals(2, list.size)
        assertEquals(1700000000000L, list[0].t)
        assertEquals(101.0, list[0].close, 1e-9)
        assertEquals(101.5, list[0].high, 1e-9)
        assertEquals(99.5, list[0].low, 1e-9)
        // 下标 7 是成交额
        assertEquals(1234567.5, list[0].qv, 1e-9)
    }

    @Test
    fun `坏数据跳过而不是崩溃`() {
        val body = """[[1,"x","y","z","notanumber"],[1700000300000,"1","2","0.5","1.5"]]"""
        val list = KlineApi.parseCandles(body)
        assertEquals(1, list.size)
        assertEquals(1.5, list[0].close, 1e-9)
    }

    @Test
    fun `非数组响应返回空`() {
        assertTrue(KlineApi.parseCandles("""{"code":-1121,"msg":"Invalid symbol"}""").isEmpty())
        assertTrue(KlineApi.parseCandles("").isEmpty())
        assertTrue(KlineApi.parseCandles("oops").isEmpty())
    }

    @Test
    fun `价格为 0 的 K 线被丢弃`() {
        val body = """[[1700000000000,"0","0","0","0"],[1700000300000,"1","2","0.5","1.5"]]"""
        val list = KlineApi.parseCandles(body)
        assertEquals(1, list.size)
        assertEquals(1.5, list[0].close, 1e-9)
    }
}
