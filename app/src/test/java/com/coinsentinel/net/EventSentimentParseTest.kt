package com.coinsentinel.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 情感四列（`sentiment` / `sentiment_score` / `sentiment_targets` / `sentiment_hits`）的解析口径。
 *
 * 服务端给的是 **CSV 字符串**而不是数组，且这四列是后加的：
 *  - 旧服务端 / 灰度期间少给字段 → 必须落到 `neutral / 0 / 空`，不能把整页判成解析失败；
 *  - `sentiment` 出现未知取值（拼写错误、未来新增类型）→ 归一成 `neutral`，
 *    否则筛选与着色会各拿一份未归一字符串做比较，出现「筛不到但显示红色」；
 *  - CSV 里的空白段 / 空串 → 丢弃，不能生成空 tag；
 *  - `sentiment_score` 超出 -3..+3 → 收敛，界面不显示 `利好 +99` 这种明显错误。
 *
 * 纯字符串进、结构体出，不联网。
 */
class EventSentimentParseTest {

    private fun one(item: String) =
        EventApi.parsePage("""{"ok":true,"ts":1,"count":1,"next_before":null,"items":[$item]}""")

    @Test
    fun `完整情感四列按 CSV 解析成列表`() {
        val p = one(
            """{"id":"e1","source":"eqn","channel":"news","title":"Lighter pauses withdrawals",
                "summary":"s","url":"https://example.com/a","published_at":10,
                "symbols":["BTC"],"importance":1,
                "sentiment":"bearish","sentiment_score":-3,
                "sentiment_targets":"BTC,BNB","sentiment_hits":"rule:delisting,target:primary"}"""
        )
        val e = p!!.items[0]
        assertEquals("bearish", e.sentiment)
        assertEquals(-3, e.sentimentScore)
        assertEquals(listOf("BTC", "BNB"), e.sentimentTargets)
        assertEquals(listOf("rule:delisting", "target:primary"), e.sentimentHits)
    }

    @Test
    fun `缺字段一律落中性与空列表`() {
        val p = one(
            """{"id":"e2","source":"binance","channel":"listing","title":"t","summary":"",
                "url":"u","published_at":20,"symbols":[],"importance":0}"""
        )
        val e = p!!.items[0]
        assertEquals(EventApi.SENTIMENT_NEUTRAL, e.sentiment)
        assertEquals(0, e.sentimentScore)
        assertTrue(e.sentimentTargets.isEmpty())
        assertTrue(e.sentimentHits.isEmpty())
        // 缺字段不能影响其它字段（旧服务端兼容）
        assertEquals("e2", e.id)
        assertEquals("binance", e.source)
    }

    @Test
    fun `非法 sentiment 与大小写空白都归一`() {
        val cases = mapOf(
            "bullish" to "bullish",
            " BULLISH " to "bullish",
            "Bearish" to "bearish",
            "neutral" to "neutral",
            "NA" to "neutral",
            "positive" to "neutral",
            "" to "neutral",
            "bull" to "neutral"
        )
        for ((raw, want) in cases) {
            assertEquals("sentiment=$raw", want, EventApi.normalizeSentiment(raw))
        }
        // 走完整解析链路也要归一：非法值不能让界面拿到原串
        val p = one(
            """{"id":"e3","source":"eqn","channel":"main","title":"t","summary":"",
                "url":"u","published_at":30,"symbols":[],"importance":0,
                "sentiment":"STRONG_BUY","sentiment_score":9}"""
        )
        val e = p!!.items[0]
        assertEquals(EventApi.SENTIMENT_NEUTRAL, e.sentiment)
        // 越界评分收敛到 +3
        assertEquals(EventApi.SCORE_MAX, e.sentimentScore)
    }

    @Test
    fun `CSV 空串与空白段解析成干净的列表`() {
        assertTrue(EventApi.parseCsvList("").isEmpty())
        assertTrue(EventApi.parseCsvList("   ").isEmpty())
        assertTrue(EventApi.parseCsvList(null).isEmpty())
        assertEquals(listOf("BTC"), EventApi.parseCsvList("BTC"))
        assertEquals(listOf("BTC", "BNB"), EventApi.parseCsvList(" BTC , BNB "))
        // 中间的空段不能变成空 tag（否则界面会渲染出一串空白）
        assertEquals(listOf("BTC", "BNB"), EventApi.parseCsvList("BTC,,BNB,"))
        // 命中规则里的冒号与连字符原样保留
        assertEquals(
            listOf("rule:delisting", "target:primary"),
            EventApi.parseCsvList("rule:delisting,target:primary")
        )
    }

    @Test
    fun `CSV 解析兼容 JSON 数组写法`() {
        // 服务端若改成数组，optString 会给出 `["BTC","BNB"]` 字面量：
        // 客户端不该因此把标的全部丢掉（只有格式变化，语义没变）
        assertEquals(listOf("BTC", "BNB"), EventApi.parseCsvList("[\"BTC\",\"BNB\"]"))
        assertEquals(listOf("BTC"), EventApi.parseCsvList("[\"BTC\"]"))
    }

    @Test
    fun `评分下界同样收敛到 -3`() {
        val p = one(
            """{"id":"e4","source":"eqn","channel":"news","title":"t","summary":"",
                "url":"u","published_at":40,"symbols":[],"importance":0,
                "sentiment":"bearish","sentiment_score":-99}"""
        )
        assertEquals(EventApi.SCORE_MIN, p!!.items[0].sentimentScore)
        assertEquals(-3, EventApi.SCORE_MIN)
        assertEquals(3, EventApi.SCORE_MAX)
    }

    @Test
    fun `sentiment 字段为 JSON null 时落中性`() {
        val p = one(
            """{"id":"e5","source":"eqn","channel":"news","title":"t","summary":"",
                "url":"u","published_at":50,"symbols":[],"importance":0,
                "sentiment":null,"sentiment_score":null,
                "sentiment_targets":null,"sentiment_hits":null}"""
        )
        val e = p!!.items[0]
        assertEquals(EventApi.SENTIMENT_NEUTRAL, e.sentiment)
        assertEquals(0, e.sentimentScore)
        assertTrue(e.sentimentTargets.isEmpty())
        assertTrue(e.sentimentHits.isEmpty())
    }
}