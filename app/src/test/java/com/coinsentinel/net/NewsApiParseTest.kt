package com.coinsentinel.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新闻接口（/news/search、/news/push）解析口径固定测试（C-NEWS-API@1）。
 *
 * 钉住三件事：
 *  1. 模型字段完整时逐项映射（importance_label / importance_score / filter_reason / model_version）；
 *  2. 旧服务端缺字段时按 low / neutral 降级，不能让整页解析失败；
 *  3. ok:false 和非法 JSON 都返回 null + 原因，不抛到 OkHttp 线程。
 */
class NewsApiParseTest {

    private val page = """
    {
      "ok": true,
      "ts": 1795500000000,
      "count": 2,
      "next_before": 1795490000000,
      "items": [
        {
          "id": "aa11bb22cc33",
          "source": "eqn",
          "channel": "main",
          "title": "美国准备提高对中国及其他国家的关税",
          "summary": "华尔街日报消息，美方准备提高关税。",
          "url": "https://eqn.news/article/1",
          "published_at": 1795500000000,
          "symbols": ["BTC"],
          "importance_label": "high",
          "importance_score": 96.5,
          "sentiment": "bearish",
          "filter_reason": "",
          "model_version": "roberta-small-v2",
          "publisher": "华尔街日报"
        },
        {
          "id": "dd44ee55ff66",
          "source": "eqn",
          "channel": "earn",
          "title": "理财活动：USDT 年化 30%",
          "summary": "",
          "url": "https://eqn.news/article/2",
          "published_at": 1795490000000,
          "symbols": [],
          "importance_label": "low",
          "importance_score": 5,
          "sentiment": "neutral",
          "filter_reason": "market_data",
          "model_version": "rule-v2",
          "publisher": ""
        }
      ]
    }
    """.trimIndent()

    @Test
    fun `完整页解析出模型字段与过滤原因`() {
        val items = EventApi.parseNews(page)
        assertEquals(2, items?.size)
        val a = items!![0]
        assertEquals("aa11bb22cc33", a.id)
        assertEquals("high", a.importanceLabel)
        assertEquals(96.5, a.importanceScore, 0.001)
        assertEquals("bearish", a.sentiment)
        assertEquals("roberta-small-v2", a.modelVersion)
        assertEquals(listOf("BTC"), a.symbols)
        assertEquals("", a.filterReason)
        val b = items[1]
        assertEquals("low", b.importanceLabel)
        assertEquals("market_data", b.filterReason)
        assertEquals("rule-v2", b.modelVersion)
        assertTrue(b.summary.isEmpty())
    }

    @Test
    fun `缺失模型字段按 low 与 neutral 降级`() {
        val body = """
        {"ok":true,"items":[{"id":"x","title":"某条旧接口新闻","published_at":1}]}
        """.trimIndent()
        val items = EventApi.parseNews(body)
        assertEquals(1, items?.size)
        assertEquals("low", items!![0].importanceLabel)
        assertEquals("neutral", items[0].sentiment)
        assertEquals("", items[0].filterReason)
        assertEquals(0.0, items[0].importanceScore, 0.001)
    }

    @Test
    fun `ok false 透传服务端错误`() {
        val (items, err) = EventApi.parseNewsDetailed("""{"ok":false,"error":"bad param: limit"}""")
        assertNull(items)
        assertEquals("bad param: limit", err)
    }

    @Test
    fun `非法 JSON 返回解析失败而不是抛异常`() {
        val (items, err) = EventApi.parseNewsDetailed("<html>502 Bad Gateway</html>")
        assertNull(items)
        assertEquals("返回内容无法解析", err)
    }
}
