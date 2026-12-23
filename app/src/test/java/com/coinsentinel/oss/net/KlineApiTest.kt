package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * K 线解析与多周期涨跌幅计算。
 *
 * 币安 klines 返回的是数组的数组，收盘价在第 5 个位置（下标 4）。
 * 三个周期都从同一批 25 根 1 小时 K 线里取基准，取错下标会得到完全错误的涨跌幅。
 */
class KlineApiTest {

    /** 构造一根 K 线：[开盘时间, 开, 高, 低, 收, 量, 收盘时间, ...] */
    private fun row(ts: Long, close: String): String =
        """[$ts,"100","110","90","$close","1234.5",$ts,"1000","10","5","0","0"]"""

    private fun closes(vararg v: Double): String {
        val rows = v.mapIndexed { i, c -> row(i * 3_600_000L, c.toString()) }
        return rows.joinToString(",", "[", "]")
    }

    @Test
    fun `收盘价取下标4并算出三个周期涨跌幅`() {
        // 25 根：index 0 = 24h 前 = 100，index 20 = 4h 前 = 104，
        // index 23 = 1h 前 = 98，index 24 = 现在 = 99
        val values = DoubleArray(25) { 100.0 }
        values[20] = 104.0
        values[23] = 98.0
        values[24] = 99.0

        val s = KlineApi.parse("BTCUSDT", closes(*values))!!
        assertEquals("BTCUSDT", s.symbol)
        assertEquals(25, s.closes.size)
        assertEquals(99.0, s.last, 1e-9)
        assertEquals(-1.0, s.change24h, 1e-9)          // 99 vs 100
        assertEquals((99.0 - 104.0) / 104.0 * 100.0, s.change4h, 1e-9)
        assertEquals((99.0 - 98.0) / 98.0 * 100.0, s.change1h, 1e-9)
    }

    /**
     * 区间必须取 K 线的「最高/最低」两列，不能拿收盘价的极值凑。
     *
     * 旧实现是 `closes.max()/min()`：一根 1h K 线最高冲到 130、收在 120，
     * 界面显示的区间上限就只有 120——插针被整段抹掉。
     */
    @Test
    fun `区间高低价取自最高最低列而不是收盘价`() {
        val rows = (0 until 25).map { i ->
            val c = when (i) {
                5 -> 88
                24 -> 120
                else -> 100
            }
            val h = if (i == 24) 130 else 110   // 最后一根冲到 130
            val l = if (i == 5) 70 else 90      // 第 5 根插到 70
            """[$i,"100","$h","$l","$c","1234.5",0,"1000","10","5","0","0"]"""
        }
        val s = KlineApi.parse("BTCUSDT", rows.joinToString(",", "[", "]"))!!
        assertEquals(70.0, s.low, 1e-9)
        assertEquals(130.0, s.high, 1e-9)
        // 收盘价极值只有 88/120，用它会把区间算窄
        assertEquals(88.0, s.closes.minOrNull()!!, 1e-9)
        assertEquals(120.0, s.closes.maxOrNull()!!, 1e-9)
    }

    @Test
    fun `两根以下的 K 线无法计算涨跌幅`() {
        assertNull(KlineApi.parse("BTCUSDT", "[]"))
        assertNull(KlineApi.parse("BTCUSDT", closes(100.0)))
    }

    @Test
    fun `非数组响应与错误对象都返回 null`() {
        assertNull(KlineApi.parse("BTCUSDT", """{"code":-1121,"msg":"Invalid symbol."}"""))
        assertNull(KlineApi.parse("BTCUSDT", "<html>502</html>"))
        assertNull(KlineApi.parse("BTCUSDT", ""))
    }

    @Test
    fun `单行数据缺失或收盘价非数字时返回 null`() {
        assertNull(KlineApi.parse("BTCUSDT", """[[1,"100","110","90"]]"""))
        assertNull(KlineApi.parse("BTCUSDT", """[[1,"100","110","90","abc","1",1,"1","1","1","1","1"]]"""))
    }

    @Test
    fun `基准价为0时不产生除零`() {
        // 24h 前收盘价为 0（异常数据），不应崩溃或给出 Infinity
        val values = DoubleArray(25) { 100.0 }
        values[0] = 0.0
        val s = KlineApi.parse("BTCUSDT", closes(*values))!!
        assertEquals(0.0, s.change24h, 1e-9)
    }
}
