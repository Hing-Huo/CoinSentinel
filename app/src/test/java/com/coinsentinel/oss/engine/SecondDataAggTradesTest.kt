package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逐笔成交（aggTrades，微秒时间戳）导入的回归用例。
 *
 * 为什么单独测：这类文件没有表头、8 列、第 6 列是 16 位微秒时间戳，
 * 与「六列 K 线 CSV」只差两列，很容易被当成 K 线解析，从而把
 * `transact_time` 当成收盘价、把每一笔成交当成一根 K 线——回测结果会完全失真。
 */
class SecondDataAggTradesTest {

    @Test
    fun `无表头八列逐笔成交按秒聚合成 K 线`() {
        val text = """
            4027420997,62887.88000000,0.00007000,6550162200,6550162200,1785542400207874,False,True
            4027420998,62887.87000000,0.00017000,6550162201,6550162201,1785542400422324,True,True
            4027420999,62887.88000000,0.00007000,6550162202,6550162202,1785542400481671,False,True
            4027421000,62887.90000000,0.00911000,6550162203,6550162203,1785542401518011,True,True
            4027421001,62887.80000000,0.01749000,6550162204,6550162204,1785542401781166,False,True
        """.trimIndent()
        val s = SecondData.parse(text, "BTCUSDT", "逐笔")
        assertEquals(2, s.bars.size)
        // 第一秒：3 笔，开 62887.88、高 62887.88、低 62887.87、收 62887.88
        val b0 = s.bars[0]
        assertEquals(1_785_542_400_000L, b0.t)
        assertEquals(62887.88, b0.open, 1e-9)
        assertEquals(62887.88, b0.high, 1e-9)
        assertEquals(62887.87, b0.low, 1e-9)
        assertEquals(62887.88, b0.close, 1e-9)
        assertEquals(0.00031, b0.volume, 1e-9)
        // 第二秒：2 笔
        val b1 = s.bars[1]
        assertEquals(1_785_542_401_000L, b1.t)
        assertEquals(62887.90, b1.open, 1e-9)
        assertEquals(62887.90, b1.high, 1e-9)
        assertEquals(62887.80, b1.low, 1e-9)
        assertEquals(62887.80, b1.close, 1e-9)
    }

    @Test
    fun `带表头的逐笔成交也能识别`() {
        val text = """
            agg_trade_id,price,quantity,first_trade_id,last_trade_id,transact_time,is_buyer_maker,is_best_match
            1,100.50,2.0,1,1,1700000000123456,False,True
            2,100.60,3.0,2,2,1700000000987654,True,True
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(1, s.bars.size)
        assertEquals(100.50, s.bars[0].open, 1e-9)
        assertEquals(100.60, s.bars[0].close, 1e-9)
        assertEquals(5.0, s.bars[0].volume, 1e-9)
    }

    @Test
    fun `逐笔成交里的坏行被计入 dropped`() {
        val text = """
            1,100.50,2.0,1,1,1700000000123456,False,True
            2,0,3.0,2,2,1700000000987654,True,True
            3,100.60,3.0,3,3,不是时间,True,True
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(1, s.bars.size)
        assertEquals(2, s.dropped)
    }

    @Test
    fun `真实逐笔文件片段可解析且秒数合理`() {
        val text = javaClass.classLoader!!
            .getResourceAsStream("agg_sample_3k.csv")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val s = SecondData.parse(text, "BTCUSDT", "真实逐笔")
        // 3000 笔成交跨约 367 秒，按秒聚合后应得到数百根、且时间严格递增
        assertTrue("聚合后的秒数太少：${s.bars.size}", s.bars.size in 200..400)
        for (i in 1 until s.bars.size) {
            assertTrue("时间未递增", s.bars[i].t > s.bars[i - 1].t)
            assertTrue("high 小于 low", s.bars[i].high >= s.bars[i].low)
        }
        assertEquals(0, s.dropped)
    }

    @Test
    fun `微秒时间戳排序去重后仍按秒聚合`() {
        val text = """
            1,100.50,2.0,1,1,1700000000123456,False,True
            2,100.60,3.0,2,2,1700000000987654,True,True
            3,100.70,1.0,3,3,1700000000000001,False,True
        """.trimIndent()
        val s = SecondData.parse(text)
        assertEquals(1, s.bars.size)
        // 第三笔时间最早，应成为该秒开盘价
        assertEquals(100.70, s.bars[0].open, 1e-9)
        assertEquals(100.60, s.bars[0].close, 1e-9)
        assertTrue(s.bars[0].high >= 100.70)
    }
}