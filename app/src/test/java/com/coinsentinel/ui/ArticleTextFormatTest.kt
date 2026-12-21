package com.coinsentinel.ui

import com.coinsentinel.net.EventApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务器正文优先阅读器的纯函数口径。
 *
 * 锁住两件事：
 *  1. `/events/article` 的解析容错 —— 服务端字段缺失 / 段落为空 / fallback 语义，
 *     任何一条读错都会让阅读器「明明拿到了正文却退回 WebView」或「把摘要当全文」；
 *  2. 正文拼装与降级提示的逐字格式 —— 两处都在 companion 里，事件页与存档页共用同一实现，
 *     改格式时不会出现一处改了另一处没改。
 *
 * 纯字符串 / 纯列表进出，不联网、不碰 Android。
 */
class ArticleTextFormatTest {

    // ---------------- EventApi.parseArticle ----------------

    /** 币安公告的实测形态：26 段、fallback 为 null（真正的全文） */
    private val binanceBody = """
    {"ok":true,"id":"d57e1c2b7d0e4a5f6b8c9d01","title":"Binance Will Delist XYZ",
     "source":"binance","url":"https://www.binance.com/en/support/announcement/d57e",
     "published_at":1794000000000,
     "paragraphs":["第一段","第二段","第三段"],
     "images":[],
     "cached":false,"fetched_at":1794000001000,"fallback":null}
    """.trimIndent()

    @Test
    fun `完整正文解析出段落且 fallback 为 null`() {
        val a = EventApi.parseArticle(binanceBody)
        assertNotNull(a)
        a!!
        assertEquals("d57e1c2b7d0e4a5f6b8c9d01", a.id)
        assertEquals("Binance Will Delist XYZ", a.title)
        assertEquals("binance", a.source)
        assertEquals("https://www.binance.com/en/support/announcement/d57e", a.url)
        assertEquals(listOf("第一段", "第二段", "第三段"), a.paragraphs)
        assertTrue(a.images.isEmpty())
        // null 代表「这是真正的全文」，不能归一成空串
        assertNull(a.fallback)
        // 幂等：同一 body 反复解析结果相同
        assertEquals(a, EventApi.parseArticle(binanceBody))
    }

    @Test
    fun `paragraphs 缺失或非数组时给空列表`() {
        val missing = EventApi.parseArticle(
            """{"ok":true,"id":"e1","title":"t","source":"eqn","url":"u","fallback":null}"""
        )
        assertNotNull(missing)
        assertTrue(missing!!.paragraphs.isEmpty())
        assertTrue(missing.images.isEmpty())

        // 空白段落要丢掉：否则正文里会多出一整行空白
        val blanks = EventApi.parseArticle(
            """{"ok":true,"id":"e2","title":"t","source":"eqn","url":"u",
                "paragraphs":["  ","正文", "", " 第二段 "],"images":["","https://img/a.png"]}"""
        )
        assertEquals(listOf("正文", "第二段"), blanks!!.paragraphs)
        assertEquals(listOf("https://img/a.png"), blanks.images)
    }

    @Test
    fun `fallback 缺失与空串都归一成 null`() {
        val absent = EventApi.parseArticle(
            """{"ok":true,"id":"e3","title":"t","source":"eqn","url":"u"}"""
        )
        assertNull(absent!!.fallback)

        val empty = EventApi.parseArticle(
            """{"ok":true,"id":"e4","title":"t","source":"eqn","url":"u","fallback":"  "}"""
        )
        assertNull(empty!!.fallback)

        // JSON null 同样归一成 null
        val jsonNull = EventApi.parseArticle(
            """{"ok":true,"id":"e5","title":"t","source":"eqn","url":"u","fallback":null}"""
        )
        assertNull(jsonNull!!.fallback)
    }

    @Test
    fun `fallback 为 summary 时保留标记`() {
        val a = EventApi.parseArticle(
            """{"ok":true,"id":"e6","title":"t","source":"eqn","url":"u",
                "paragraphs":["摘要段落"],"images":[],"fallback":"summary"}"""
        )
        assertEquals("summary", a!!.fallback)
        assertEquals(listOf("摘要段落"), a.paragraphs)
    }

    @Test
    fun `ok 为 false 与非法 JSON 返回 null 并带中文原因`() {
        assertNull(EventApi.parseArticle("""{"ok":false,"error":"not found"}"""))
        assertEquals(
            "not found",
            EventApi.parseArticleDetailed("""{"ok":false,"error":"not found"}""").second
        )
        // error 缺失时给可读兜底，不能让调用方拿到空串
        assertEquals(
            "服务端返回失败",
            EventApi.parseArticleDetailed("""{"ok":false}""").second
        )
        assertNull(EventApi.parseArticle("{not json"))
        assertNull(EventApi.parseArticle(""))
        assertNull(EventApi.parseArticle("<html>502 Bad Gateway</html>"))
        val (a, err) = EventApi.parseArticleDetailed("")
        assertNull(a)
        assertFalse(err.isNullOrBlank())
    }

    @Test
    fun `paragraphs 为字符串写法时退回 CSV 解析`() {
        // 服务端某天若把数组改成 CSV 字符串，客户端不需要跟着发版
        val a = EventApi.parseArticle(
            """{"ok":true,"id":"e7","title":"t","source":"eqn","url":"u",
                "paragraphs":"第一段,第二段","images":"https://img/a.png"}"""
        )
        assertEquals(listOf("第一段", "第二段"), a!!.paragraphs)
        assertEquals(listOf("https://img/a.png"), a.images)
        assertNull(a.fallback)
    }

    // ---------------- articleBody ----------------

    @Test
    fun `段落之间空一行且空表返回空串`() {
        assertEquals("第一段\n\n第二段\n\n第三段", ArticleViewerPage.articleBody(
            listOf("第一段", "第二段", "第三段")
        ))
        // 单段不加多余空行
        assertEquals("只有一段", ArticleViewerPage.articleBody(listOf("只有一段")))
        assertEquals("", ArticleViewerPage.articleBody(emptyList()))
        // 空白段丢弃后不产生连续空行
        assertEquals("A\n\nB", ArticleViewerPage.articleBody(listOf(" A ", "", "  ", " B ")))
        assertEquals("", ArticleViewerPage.articleBody(listOf("", "   ")))
    }

    @Test
    fun `正文段落首尾空白被裁剪`() {
        assertEquals("正文", ArticleViewerPage.articleBody(listOf("  正文  ")))
        // 段内换行保留（服务端段落里可能有软换行），只 trim 两端
        assertEquals("第一行\n第二行", ArticleViewerPage.articleBody(listOf("\n第一行\n第二行\n")))
    }

    // ---------------- fallbackNotice ----------------

    @Test
    fun `summary 降级给出固定提示文案`() {
        assertEquals(
            "原文正文抓取失败，以下是新闻摘要",
            ArticleViewerPage.fallbackNotice("summary")
        )
        // 忽略大小写与首尾空白
        assertEquals(
            "原文正文抓取失败，以下是新闻摘要",
            ArticleViewerPage.fallbackNotice(" SUMMARY ")
        )
    }

    @Test
    fun `非 summary 的 fallback 不提示`() {
        assertEquals("", ArticleViewerPage.fallbackNotice(null))
        assertEquals("", ArticleViewerPage.fallbackNotice(""))
        assertEquals("", ArticleViewerPage.fallbackNotice("   "))
        // 未知标记不猜语义：宁可不提示，也不给错的说明
        assertEquals("", ArticleViewerPage.fallbackNotice("partial"))
        assertEquals("", ArticleViewerPage.fallbackNotice("summary_v2"))
    }
}