package com.coinsentinel.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 事件接口解析口径固定测试（C-EVENT-MODEL@1）。
 *
 * 这里钉住的是「服务端少给 / 给错字段时不能崩、也不能把缺失读成合法值」：
 *  1. `next_before` 是 JSON null —— 用 optLong 直接读会变成 0，界面就会当成
 *     「下一页从前一毫秒开始」，翻页时反复拿到同一批条目；
 *  2. `symbols` 缺失 —— 必须退化成空列表，不能留 null 让调用方逐个判空；
 *  3. `ok:false` —— 必须把服务端文案透传出来（400/503/502 的错误原因要能显示在状态行）；
 *  4. 非法 JSON（反代返回 HTML 错误页、响应被截断）—— 返回 null 而不是抛到 OkHttp 线程。
 *
 * 纯字符串进、结构体出，不联网。
 */
class EventApiParseTest {

    /** 完整的一页：两个条目、next_before 有值（count == limit 的场景） */
    private val fullPage = """
    {
      "ok": true,
      "ts": 1731690000000,
      "count": 2,
      "next_before": 1731688800000,
      "items": [
        {
          "id": "3f9a1c2b7d0e4a5f6b8c9d01",
          "source": "binance",
          "channel": "listing",
          "title": "Binance Will List XYZ (XYZ)",
          "summary": "币安将于 2026-11-17 13:00 (UTC) 上线 XYZ，并开放 XYZ/USDT 交易对。",
          "url": "https://www.binance.com/en/support/announcement/3f9a1c2b7d0e4a5f6b8c9d01",
          "published_at": 1731689000000,
          "symbols": ["XYZ"],
          "importance": 2
        },
        {
          "id": "9b1e77aa00cc11dd22ee33ff",
          "source": "eqn",
          "channel": "korea",
          "title": "Upbit 将上线 ABC 韩元交易对",
          "summary": "据当地媒体，Upbit 公告将于今日 18:00 上线 ABC/KRW。",
          "url": "https://www.eqn.news/article/123456",
          "published_at": 1731688800000,
          "symbols": ["ABC"],
          "importance": 0
        }
      ]
    }
    """.trimIndent()

    @Test
    fun `完整页解析出全部字段与下一页游标`() {
        val p = EventApi.parsePage(fullPage)
        assertNotNull(p)
        p!!
        assertEquals(2, p.items.size)
        assertEquals(1731688800000L, p.nextBefore)

        val first = p.items[0]
        assertEquals("3f9a1c2b7d0e4a5f6b8c9d01", first.id)
        assertEquals("binance", first.source)
        assertEquals("listing", first.channel)
        assertEquals("Binance Will List XYZ (XYZ)", first.title)
        assertTrue(first.summary.contains("XYZ"))
        assertEquals(
            "https://www.binance.com/en/support/announcement/3f9a1c2b7d0e4a5f6b8c9d01",
            first.url
        )
        assertEquals(1731689000000L, first.publishedAt)
        assertEquals(listOf("XYZ"), first.symbols)
        assertEquals(2, first.importance)

        val second = p.items[1]
        assertEquals("eqn", second.source)
        assertEquals("korea", second.channel)
        assertEquals(listOf("ABC"), second.symbols)

        // 幂等：同一 body 反复解析结果相同（T10 依赖这一点）
        assertEquals(p, EventApi.parsePage(fullPage))
    }

    @Test
    fun `空 items 解析成空列表且没有下一页`() {
        val p = EventApi.parsePage(
            """{"ok":true,"ts":1731690000000,"count":0,"next_before":null,"items":[]}"""
        )
        assertNotNull(p)
        p!!
        assertTrue(p.items.isEmpty())
        assertNull(p.nextBefore)
    }

    @Test
    fun `next_before 为 null 时不能被读成 0`() {
        // items 缺失也走同一条路径：ok:true 下没有 items 视为空页，而不是解析失败
        val p = EventApi.parsePage("""{"ok":true,"ts":1,"count":0,"next_before":null}""")
        assertNotNull(p)
        p!!
        assertTrue(p.items.isEmpty())
        assertNull(p.nextBefore)

        // 有数据但 next_before 为 null（最后一页）时，游标同样必须是 null
        val last = EventApi.parsePage(
            """{"ok":true,"ts":1,"count":1,"next_before":null,"items":[
                 {"id":"a","source":"eqn","channel":"tier2","title":"t","summary":"",
                  "url":"u","published_at":10,"symbols":[],"importance":0}]}"""
        )
        assertNotNull(last)
        assertEquals(1, last!!.items.size)
        assertNull(last.nextBefore)
    }

    @Test
    fun `ok 为 false 时返回 null 并透传服务端错误文案`() {
        assertNull(EventApi.parsePage("""{"ok":false,"error":"bad param: limit"}"""))
        assertEquals(
            "bad param: limit",
            EventApi.parsePageDetailed("""{"ok":false,"error":"bad param: limit"}""").second
        )

        // stats 走同一套失败语义：db missing / 查询失败都要能被状态行显示
        assertNull(EventApi.parseStats("""{"ok":false,"error":"events db missing"}"""))
        assertEquals(
            "events db missing",
            EventApi.parseStatsDetailed("""{"ok":false,"error":"events db missing"}""").second
        )
        // error 字段缺失时给一个可读兜底，不能返回空串让界面显示「刷新失败：」
        assertEquals(
            "服务端返回失败",
            EventApi.parsePageDetailed("""{"ok":false}""").second
        )
    }

    @Test
    fun `symbols 缺失时退化为空列表而不是 null`() {
        val p = EventApi.parsePage(
            """{"ok":true,"ts":1,"count":1,"next_before":null,"items":[
                 {"id":"b","source":"cointelegraph","channel":"main","title":"BTC news",
                  "summary":"","url":"https://example.com/a","published_at":20,"importance":0}]}"""
        )
        assertNotNull(p)
        p!!
        assertEquals(1, p.items.size)
        assertTrue(p.items[0].symbols.isEmpty())
        // symbols 里的空白/空串元素要过滤掉，否则界面会渲染出一串空 tag
        val filtered = EventApi.parsePage(
            """{"ok":true,"ts":1,"count":1,"next_before":null,"items":[
                 {"id":"c","source":"eqn","channel":"tier3","title":"t","summary":"",
                  "url":"u","published_at":30,"symbols":["", "  ", "ETH"],"importance":0}]}"""
        )
        assertNotNull(filtered)
        assertEquals(listOf("ETH"), filtered!!.items[0].symbols)
    }

    @Test
    fun `非法 JSON 返回 null 不抛异常`() {
        assertNull(EventApi.parsePage("{not json"))
        assertNull(EventApi.parsePage(""))
        assertNull(EventApi.parsePage("<html><body>502 Bad Gateway</body></html>"))
        assertNull(EventApi.parseStats("[1,2,3]"))
        // 失败原因必须是可读中文，不能让调用方拿到 null 之后显示空白
        val (stats, err) = EventApi.parseStatsDetailed("")
        assertNull(stats)
        assertFalse(err.isNullOrBlank())
    }
}