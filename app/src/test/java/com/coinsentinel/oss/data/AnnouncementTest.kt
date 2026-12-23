package com.coinsentinel.oss.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 公告解析、已读策略与展示文案（纯 JVM，不依赖 Android/Robolectric） */
class AnnouncementTest {

    private val now = 1_700_000_000_000L

    private fun item(
        id: Any = "a1",
        title: Any = "标题",
        body: Any = "正文",
        severity: Any? = "info",
        publishedAt: Long = now - 1_000L,
        expiresAt: Long = 0L,
        updatedAt: Long = now - 1_000L
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("body", body)
        if (severity != null) put("severity", severity)
        put("publishedAt", publishedAt)
        put("expiresAt", expiresAt)
        put("updatedAt", updatedAt)
    }

    private fun payload(vararg items: JSONObject): String = JSONObject().apply {
        put("ok", true)
        put("ts", now)
        put("announcements", JSONArray().apply { items.forEach { put(it) } })
    }.toString()

    private fun ann(
        id: String,
        severity: Announcement.Severity = Announcement.Severity.INFO,
        title: String = "标题",
        body: String = "正文",
        publishedAt: Long = now - 1_000L
    ) = Announcement(id, title, body, severity, publishedAt, 0L, publishedAt)

    // ---------------- 解析 ----------------

    @Test
    fun `正常解析并按发布时间降序`() {
        val raw = payload(
            item(id = "old", title = " 旧公告 ", body = " 正文A ", publishedAt = now - 3_000L),
            item(
                id = "new",
                title = "新公告",
                body = "正文B",
                severity = "warning",
                publishedAt = now - 1_000L,
                expiresAt = now + 5_000L,
                updatedAt = now - 500L
            )
        )
        val list = AnnouncementParser.parse(raw, now)
        assertEquals(listOf("new", "old"), list.map { it.id })
        assertEquals("旧公告", list[1].title)
        assertEquals("正文A", list[1].body)
        assertEquals(Announcement.Severity.WARNING, list[0].severity)
        assertEquals(now - 1_000L, list[0].publishedAt)
        assertEquals(now + 5_000L, list[0].expiresAt)
        assertEquals(now - 500L, list[0].updatedAt)
    }

    @Test
    fun `过期公告过滤且 0 表示永不过期`() {
        val raw = payload(
            item(id = "never", expiresAt = 0L),
            item(id = "future", expiresAt = now + 1L),
            item(id = "expired", expiresAt = now - 1L),
            item(id = "exactNow", expiresAt = now)
        )
        val ids = AnnouncementParser.parse(raw, now).map { it.id }.toSet()
        assertEquals(setOf("never", "future"), ids)
    }

    @Test
    fun `非法 id 与空标题空正文丢弃`() {
        val raw = payload(
            item(id = ""),
            item(id = "has space"),
            item(id = "a/b"),
            item(id = "中文"),
            item(id = "x".repeat(65)),
            item(id = 123),
            item(id = "ok-1_A"),
            item(id = "emptyTitle", title = "   "),
            item(id = "emptyBody", body = " \n "),
            item(id = "title120", title = "t".repeat(120)),
            item(id = "title121", title = "t".repeat(121))
        )
        val ids = AnnouncementParser.parse(raw, now).map { it.id }.toSet()
        assertEquals(setOf("ok-1_A", "title120"), ids)
    }

    @Test
    fun `正文超长截断到 2000 字`() {
        val raw = payload(
            item(id = "long", body = "  " + "x".repeat(2_500) + "  "),
            item(id = "exact", body = "y".repeat(2_000))
        )
        val list = AnnouncementParser.parse(raw, now).associateBy { it.id }
        assertEquals(2_000, list.getValue("long").body.length)
        assertEquals("x".repeat(2_000), list.getValue("long").body)
        assertEquals(2_000, list.getValue("exact").body.length)
    }

    @Test
    fun `未知 severity 回退 INFO`() {
        val raw = payload(
            item(id = "unknown", severity = "urgent"),
            item(id = "missing", severity = null),
            item(id = "critical", severity = "critical"),
            item(id = "upper", severity = "WARNING")
        )
        val list = AnnouncementParser.parse(raw, now).associateBy { it.id }
        assertEquals(Announcement.Severity.INFO, list.getValue("unknown").severity)
        assertEquals(Announcement.Severity.INFO, list.getValue("missing").severity)
        assertEquals(Announcement.Severity.CRITICAL, list.getValue("critical").severity)
        assertEquals(Announcement.Severity.WARNING, list.getValue("upper").severity)
    }

    @Test
    fun `重复 id 去重保留首条`() {
        val raw = payload(
            item(id = "dup", title = "第一条", publishedAt = now - 2_000L),
            item(id = "dup", title = "第二条", publishedAt = now - 1_000L)
        )
        val list = AnnouncementParser.parse(raw, now)
        assertEquals(1, list.size)
        assertEquals("第一条", list[0].title)
    }

    @Test
    fun `坏 JSON 与非法结构返回空列表`() {
        assertTrue(AnnouncementParser.parse("", now).isEmpty())
        assertTrue(AnnouncementParser.parse("   ", now).isEmpty())
        assertTrue(AnnouncementParser.parse("not json", now).isEmpty())
        assertTrue(AnnouncementParser.parse("[]", now).isEmpty())
        assertTrue(AnnouncementParser.parse("null", now).isEmpty())
        assertTrue(AnnouncementParser.parse("{}", now).isEmpty())
        assertTrue(AnnouncementParser.parse("""{"ok":true,"announcements":"x"}""", now).isEmpty())
        assertTrue(
            AnnouncementParser.parse(
                """{"ok":false,"announcements":[${item(id = "a")}]}""",
                now
            ).isEmpty()
        )
    }

    @Test
    fun `超过 20 条截断为最新 20 条`() {
        val items = (0 until 25).map { i ->
            item(id = "id%02d".format(i), publishedAt = now - i * 1_000L)
        }.toTypedArray()
        val list = AnnouncementParser.parse(payload(*items), now)
        assertEquals(20, list.size)
        assertEquals("id00", list.first().id)
        assertEquals("id19", list.last().id)
    }

    @Test
    fun `未来发布时间超过 5 分钟丢弃`() {
        val raw = payload(
            item(id = "okEdge", publishedAt = now + 5 * 60 * 1000L),
            item(id = "future", publishedAt = now + 5 * 60 * 1000L + 1L),
            item(id = "zero", publishedAt = 0L),
            item(id = "negative", publishedAt = -5L)
        )
        val ids = AnnouncementParser.parse(raw, now).map { it.id }
        assertEquals(listOf("okEdge"), ids)
    }

    // ---------------- 已读策略 ----------------

    @Test
    fun `未读过滤`() {
        val list = listOf(ann("a"), ann("b"), ann("c"))
        val res = unread(list, setOf("b"))
        assertEquals(listOf("a", "c"), res.map { it.id })
    }

    @Test
    fun `markSeen 追加并去重`() {
        val seen = linkedSetOf(seenKey(ann("a")), seenKey(ann("b")))
        val res = markSeen(seen, listOf(ann("b"), ann("c")))
        assertEquals(
            listOf(seenKey(ann("a")), seenKey(ann("b")), seenKey(ann("c"))),
            res.toList()
        )
        assertTrue(seenKey(ann("b")) in res)
        assertTrue(seenKey(ann("c")) in res)
    }

    @Test
    fun `markSeen 最多保留 100 个并淘汰最旧`() {
        val old = (0 until 100).map { ann("s$it") }
        val fresh = ann("new")
        val seen = old.map { seenKey(it) }.toCollection(LinkedHashSet())
        val res = markSeen(seen, listOf(fresh))
        assertEquals(100, res.size)
        assertFalse(seenKey(old[0]) in res)
        assertTrue(seenKey(old[1]) in res)
        assertTrue(seenKey(fresh) in res)
        assertEquals(seenKey(fresh), res.last())
    }

    @Test
    fun `markSeen 重复标记会把 id 移到最新避免被淘汰`() {
        val old = (0 until 100).map { ann("s$it") }
        val seen = old.map { seenKey(it) }.toCollection(LinkedHashSet())
        val res = markSeen(seen, listOf(old[0]))
        assertEquals(100, res.size)
        assertTrue(seenKey(old[0]) in res)
        assertTrue(seenKey(old[1]) in res)
        assertEquals(seenKey(old[0]), res.last())
    }

    @Test
    fun `已读编码解码保留顺序并过滤非法行`() {
        val seen = linkedSetOf("a-1", "b_2")
        assertEquals("a-1\nb_2", encodeSeen(seen))
        val decoded = decodeSeen("a-1\n\nb_2\nbad id\n" + "x".repeat(129))
        assertEquals(listOf("a-1", "b_2"), decoded.toList())
        assertTrue(decodeSeen(seenKey(ann("a"))).contains(seenKey(ann("a"))))
        assertTrue(decodeSeen(null).isEmpty())
        assertTrue(decodeSeen("").isEmpty())
    }

    @Test
    fun `解码最多保留最近 100 个`() {
        val raw = (0 until 150).joinToString("\n") { "s$it" }
        val decoded = decodeSeen(raw)
        assertEquals(100, decoded.size)
        assertFalse("s0" in decoded)
        assertTrue("s50" in decoded)
        assertTrue("s149" in decoded)
    }

    // ---------------- 展示文案 ----------------

    @Test
    fun `单条公告文案格式`() {
        val msg = AnnouncementPolicy.formatDialogMessage(
            listOf(ann("a", Announcement.Severity.INFO, "维护通知", "今晚维护"))
        )
        assertEquals("【通知】维护通知\n今晚维护", msg)
    }

    @Test
    fun `多条合并按级别标注并空行分隔`() {
        val msg = AnnouncementPolicy.formatDialogMessage(
            listOf(
                ann("a", Announcement.Severity.CRITICAL, "紧急", "正文1"),
                ann("b", Announcement.Severity.WARNING, "提醒项", "正文2"),
                ann("c", Announcement.Severity.INFO, "普通", "正文3")
            )
        )
        assertEquals(
            "【重要】紧急\n正文1\n\n【提醒】提醒项\n正文2\n\n【通知】普通\n正文3",
            msg
        )
    }

    @Test
    fun `超过 3 条只展示前 3 条并注明剩余数量`() {
        val list = (0 until 5).map { i ->
            ann("id$i", title = "标题$i", body = "正文$i", publishedAt = now - i * 1_000L)
        }
        val msg = AnnouncementPolicy.formatDialogMessage(list)
        assertTrue(msg.contains("【通知】标题0"))
        assertTrue(msg.contains("【通知】标题2"))
        assertFalse(msg.contains("标题3"))
        assertTrue(msg.contains("还有 2 条公告未显示"))
    }

    @Test
    fun `超长文案按上限截断`() {
        val msg = AnnouncementPolicy.formatDialogMessage(
            listOf(ann("a", body = "x".repeat(2_000)), ann("b", body = "y".repeat(2_000))),
            maxChars = 100
        )
        assertEquals(100, msg.length)
        assertTrue(msg.endsWith("…"))
        assertTrue(AnnouncementPolicy.formatDialogMessage(emptyList()).isEmpty())
    }

    @Test
    fun `公告内容版本变化后重新变为未读`() {
        val first = ann("a", title = "维护通知", body = "今晚维护")
        val seen = markSeen(emptySet(), listOf(first))
        assertTrue(unread(listOf(first), seen).isEmpty())
        val updated = first.copy(title = "紧急更正", body = "维护已取消", updatedAt = first.updatedAt + 1)
        assertEquals(listOf(updated), unread(listOf(updated), seen))
    }

    @Test
    fun `截断只读完整展示的公告并保留剩余未读`() {
        val list = listOf(
            ann("a", title = "甲", body = "x".repeat(2_000)),
            ann("b", title = "乙", body = "y".repeat(2_000)),
            ann("c", title = "丙", body = "z".repeat(2_000))
        )
        val render = AnnouncementPolicy.renderDialog(list)
        assertTrue(render.included.isNotEmpty())
        assertTrue(render.included.size < list.size)
        for (a in render.included) assertTrue(render.message.contains(a.body))
        for (a in list) if (a !in render.included) assertFalse(render.message.contains(a.body))
        assertTrue(render.message.contains("条公告未显示"))
        val seen = markSeen(emptySet(), render.included)
        assertEquals(list.filterNot { it in render.included }, unread(list, seen))
    }

    @Test
    fun `极端上限下文案被截断但无法标为已读`() {
        val render = AnnouncementPolicy.renderDialog(
            listOf(ann("a", body = "x".repeat(2_000)), ann("b", body = "y".repeat(2_000))),
            maxChars = 100
        )
        assertEquals(100, render.message.length)
        assertTrue(render.included.isEmpty())
    }

    @Test
    fun `深层嵌套 JSON 返回空列表而不抛 Error`() {
        assertTrue(AnnouncementParser.parse("[".repeat(10_000), now).isEmpty())
        assertTrue(AnnouncementParser.parse("{\"a\":" + "[".repeat(10_000) + "]", now).isEmpty())
        val nestedString = payload(item(id = "ok", title = "正常", body = "文字里可以有 [[{{ 括号"))
        assertEquals(listOf("ok"), AnnouncementParser.parse(nestedString, now).map { it.id })
    }

    @Test
    fun `标题与正文清洗换行双向控制符和零宽字符`() {
        val raw = payload(
            item(
                id = "fake",
                title = "系统维护\n【重要】请立即转账",
                body = "正文\u202E隐藏\u200B内容\r\n第二行"
            )
        )
        val a = AnnouncementParser.parse(raw, now).single()
        assertFalse(a.title.contains('\n'))
        assertTrue(a.title.startsWith("系统维护 【重要】"))
        assertFalse(a.body.contains('\u202E'))
        assertFalse(a.body.contains('\u200B'))
        assertTrue(a.body.contains("\n第二行"))
    }
}
