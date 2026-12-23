package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史基准解析回归。
 *
 * 重点不是"能不能解析"，而是**缺数据不能被渲染成 0**：
 * 服务端 `current.ok=false`、`p10=null`、NaN 这几类输入一旦变成 0.0，
 * 界面就会出现「历史分位 0%」「当前变化 0%」这种看起来像结论的假信号。
 */
class BaselineApiParseTest {

    private fun body(extra: String = ""): String = """
    {
      "ok":true,"symbol":"BTCUSDT","window":"all","source":"archive",
      "note":"历史分布来自归档库",
      "kline1h":{"bars":80449,"from":1502942400000,"to":1793016000000,
        "retPct":{"n":80448,"p10":-0.614131,"p50":0.00672,"p90":0.633708,"min":-18.2,"max":17.3},
        "rangePct":{"n":80448,"p10":0.27,"p50":0.68,"p90":1.88,"min":0.0,"max":39.5}},
      "oi5m":{"points":426329,"from":1664582400000,"to":1793058900000,
        "chgPct":{"n":426328,"p10":-0.099875,"p50":0.003346,"p90":0.108098,"min":-8.0,"max":8.6}},
      "funding":{"points":4472,"rate":{"n":4472,"p10":-0.000011,"p50":0.000059,"p90":0.0001,"min":-0.001,"max":0.0008}},
      "current":{"ok":true,"ts":1794240300000,"oiChg5mPct":0.0937,
        "pxChg5mPct":-0.4154,"oiPercentile":88.2,
        "judgement":"持仓 5m 变化处于 4 年历史 88.2 分位 · 常态",
        "note":"实时值来自 market.db"}
      $extra
    }
    """.trimIndent()

    @Test
    fun `正常响应解析出分位与判断`() {
        val b = BaselineApi.parse(body())
        assertNotNull(b)
        b!!
        assertEquals("BTCUSDT", b.symbol)
        assertEquals(80449, b.klineBars)
        assertEquals(-0.614131, b.ret.p10!!, 1e-9)
        assertEquals(0.108098, b.oiChg.p90!!, 1e-9)
        assertEquals(88.2, b.current!!.oiPercentile!!, 1e-9)
        assertTrue(b.current!!.judgement!!.contains("88.2 分位"))
    }

    @Test
    fun `ok 为 false 时不返回基准`() {
        assertNull(BaselineApi.parse("""{"ok":false,"error":"bad window"}"""))
    }

    @Test
    fun `实时判断不可用时要保留原因`() {
        val raw = """
        {"ok":true,"symbol":"BTCUSDT","window":"all",
         "kline1h":{"bars":0,"from":null,"to":null,
           "retPct":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null},
           "rangePct":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null}},
         "oi5m":{"points":0,"from":null,"to":null,"chgPct":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null}},
         "funding":{"points":0,"rate":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null}},
         "current":{"ok":false,"reason":"实时 5m 样本不足 2 个桶"},"note":"x"}
        """.trimIndent()
        val b = BaselineApi.parse(raw)
        assertNotNull(b)
        assertEquals(false, b!!.current!!.ok)
        assertEquals("实时 5m 样本不足 2 个桶", b.current!!.reason)
        assertNull(b.current!!.oiPercentile)
    }

    @Test
    fun `null 与 NaN 都当缺数据而不是 0`() {
        val raw = """
        {"ok":true,"symbol":"ETHUSDT","window":"all",
         "kline1h":{"bars":1,"from":null,"to":null,
           "retPct":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null},
           "rangePct":{"n":0,"p10":"NaN","p50":null,"p90":null,"min":null,"max":null}},
         "oi5m":{"points":0,"from":null,"to":null,"chgPct":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null}},
         "funding":{"points":0,"rate":{"n":0,"p10":null,"p50":null,"p90":null,"min":null,"max":null}},
         "current":null,"note":"x"}
        """.trimIndent()
        val b = BaselineApi.parse(raw)
        assertNotNull(b)
        assertNull(b!!.ret.p10)
        assertNull(b.range.p10)
        assertNull(b.current)
    }

    @Test
    fun `坏 JSON 返回 null 不抛异常`() {
        assertNull(BaselineApi.parse("{not json"))
    }
}
