package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecondDataTest {

    @Test
    fun `解析币安十二列数组并统一秒级时间戳`() {
        val text = """
            [
              [1700000000, "100.0", "101.0", "99.0", "100.5", "12.5", 1700000000999, "1250", 10, "6", "600", "0"],
              [1700000001, "100.5", "101.5", "100.0", "101.0", "8.0", 1700000001999, "808", 8, "4", "404", "0"]
            ]
        """.trimIndent()
        val s = SecondData.parse(text, fallbackSymbol = "BTCUSDT")
        assertEquals(2, s.bars.size)
        assertEquals(1_700_000_000_000L, s.bars[0].t)
        assertEquals(100.5, s.bars[0].close, 1e-9)
        assertEquals(12.5, s.bars[0].volume, 1e-9)
    }

    @Test
    fun `解析带 symbol 和 bars 的对象`() {
        val text = """
            {"symbol":"ETHUSDT","bars":[
              {"t":1700000000,"open":100,"high":101,"low":99,"close":100.5,"volume":2}
            ]}
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals("ETHUSDT", s.symbol)
        assertEquals(1, s.bars.size)
        assertEquals(100.5, s.bars[0].close, 1e-9)
    }

    @Test
    fun `解析对象数组并自动识别毫秒时间`() {
        val text = """
            [
              {"time":1700000000000,"o":100,"h":101,"l":99,"c":100.5,"v":2},
              {"time":1700000001000,"o":100.5,"h":102,"l":100,"c":101.5,"v":3}
            ]
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(2, s.bars.size)
        assertEquals(1_700_000_001_000L, s.bars[1].t)
    }

    @Test
    fun `解析带表头的 CSV`() {
        val text = """
            open_time,open,high,low,close,volume
            1700000000,100,101,99,100.5,2
            1700000001,100.5,102,100,101.5,3
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(2, s.bars.size)
        assertEquals(101.5, s.bars[1].close, 1e-9)
        assertEquals(1_700_000_001_000L, s.bars[1].t)
    }

    @Test
    fun `无表头的六列 CSV 按币安列序解析`() {
        val text = "1700000000,100,101,99,100.5,2\n1700000001,100.5,102,100,101.5,3"
        val s = SecondData.parse(text)
        assertEquals(2, s.bars.size)
        assertEquals(100.5, s.bars[0].close, 1e-9)
    }

    @Test
    fun `同一时间戳保留最后一条并丢弃非法行`() {
        val text = """
            [
              [1700000000, "100", "101", "99", "100.0", "1"],
              [1700000000, "100", "101", "99", "100.9", "1"],
              [1700000001, "100", "99", "101", "100.0", "1"],
              [1700000002, "0", "1", "1", "1", "1"]
            ]
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(1, s.bars.size)
        assertEquals(1, s.duplicates)
        assertEquals(2, s.dropped)
        assertEquals(100.9, s.bars[0].close, 1e-9)
    }

    @Test
    fun `空文件给出明确错误`() {
        try {
            SecondData.parse("   ")
            fail("应当抛异常")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
            assertTrue(e.message!!.contains("空"))
        }
    }

    @Test
    fun `时间戳归一化覆盖秒毫秒微秒纳秒`() {
        assertEquals(1_700_000_000_000L, SecondData.normalizeTs(1_700_000_000L))
        assertEquals(1_700_000_000_000L, SecondData.normalizeTs(1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, SecondData.normalizeTs(1_700_000_000_000_000L))
        assertEquals(1_700_000_000_000L, SecondData.normalizeTs(1_700_000_000_000_000_000L))
    }
}
