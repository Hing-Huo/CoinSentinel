package com.coinsentinel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DB v2 → v3 的迁移口径（[EventSentimentCore]，纯逻辑）。
 *
 * 这一层没有 Robolectric，跑不了真的 SQLite，所以把「迁移决策」抽成纯函数后断言：
 *  - 空表（v2 旧库）→ 恰好 4 条 `ALTER TABLE ... ADD COLUMN`；
 *  - 已补齐（重复升级 / 事务重试）→ 返回空表，**幂等**，不会再撞 `duplicate column name`；
 *  - 只缺一列 → 只补那一列，不重复 ALTER 已有的三列；
 *  - `event` 与 `event_archive` 共用同一份列定义：两处各写一份，换版本时漏改一处
 *    就会出现「主表有情感、归档永远中性」。
 *
 * 真机路径（`PRAGMA table_info` 读取 + `execSQL`）由 [EventStore] 的
 * `ensureSentimentColumns` 负责，这里只锁「读了之后该做什么」。
 */
class EventSentimentMigrationTest {

    private val columns = listOf("sentiment", "sentiment_score", "sentiment_targets", "sentiment_hits")

    @Test
    fun `v3 新增的四个情感列名与默认值固定`() {
        assertEquals(columns, EventSentimentCore.COLUMN_NAMES)
        val ddl = EventSentimentCore.COLUMNS.associate { it.first to it.second }
        assertEquals("sentiment TEXT DEFAULT 'neutral'", ddl["sentiment"])
        assertEquals("sentiment_score INTEGER DEFAULT 0", ddl["sentiment_score"])
        assertEquals("sentiment_targets TEXT DEFAULT ''", ddl["sentiment_targets"])
        assertEquals("sentiment_hits TEXT DEFAULT ''", ddl["sentiment_hits"])
        // 默认值必须与「缺字段」语义一致：旧行补齐后立刻就是一条可渲染的中性事件
        for (name in columns) {
            assertTrue("$name 缺少默认值", ddl.getValue(name).contains("DEFAULT"))
        }
    }

    @Test
    fun `v2 旧库升级补四列`() {
        val pending = EventSentimentCore.pendingAlter(
            EventSentimentCore.TABLE_EVENT,
            listOf("id", "source", "channel", "title", "summary", "url",
                "published_at", "symbols", "importance", "seen_at")
        )
        assertEquals(4, pending.size)
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment TEXT DEFAULT 'neutral'",
            pending[0]
        )
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment_score INTEGER DEFAULT 0",
            pending[1]
        )
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment_targets TEXT DEFAULT ''",
            pending[2]
        )
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment_hits TEXT DEFAULT ''",
            pending[3]
        )
        // 归档表走同一套列定义，只是表名不同
        val arch = EventSentimentCore.pendingAlter(
            EventSentimentCore.TABLE_ARCHIVE,
            listOf("id", "source", "channel", "title", "summary", "url",
                "published_at", "fetched_at", "symbols", "importance", "dup_key", "archived_at")
        )
        assertEquals(4, arch.size)
        assertTrue(arch[0].startsWith("ALTER TABLE event_archive ADD COLUMN sentiment "))
    }

    @Test
    fun `升级重试幂等：列已存在时不再 ALTER`() {
        val full = listOf(
            "id", "source", "channel", "title", "summary", "url", "published_at",
            "symbols", "importance", "seen_at"
        ) + columns
        assertTrue(
            EventSentimentCore.pendingAlter(EventSentimentCore.TABLE_EVENT, full).isEmpty()
        )
        assertTrue(
            EventSentimentCore.pendingAlter(EventSentimentCore.TABLE_ARCHIVE, full).isEmpty()
        )
        // 大小写不敏感（SQLite 自己也不区分列名大小写）
        assertTrue(
            EventSentimentCore.pendingAlter(
                EventSentimentCore.TABLE_EVENT, listOf("SENTIMENT", "Sentiment_Score")
            ).map { it.substringAfter("ADD COLUMN ").substringBefore(" ") }
                .none { it == "sentiment" || it == "sentiment_score" }
        )
    }

    @Test
    fun `只缺一列时只补那一列`() {
        val pending = EventSentimentCore.pendingAlter(
            EventSentimentCore.TABLE_EVENT,
            listOf("id", "sentiment", "sentiment_score", "sentiment_hits")
        )
        assertEquals(1, pending.size)
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment_targets TEXT DEFAULT ''",
            pending[0]
        )
        // 一列都没有（表结构异常）→ 四列全补，不会漏
        assertEquals(4, EventSentimentCore.pendingAlter("event", emptyList()).size)
    }

    @Test
    fun `只对两张受管表做迁移`() {
        assertTrue(EventSentimentCore.isManagedTable("event"))
        assertTrue(EventSentimentCore.isManagedTable(" EVENT_ARCHIVE "))
        assertFalse(EventSentimentCore.isManagedTable("event_meta"))
        assertFalse(EventSentimentCore.isManagedTable(""))
        // 表名会被原样拼进 ALTER：受管范围之外的调用方也要自己保证表名干净
        assertEquals(
            "ALTER TABLE event ADD COLUMN sentiment TEXT DEFAULT 'neutral'",
            EventSentimentCore.alterSql("event", "sentiment TEXT DEFAULT 'neutral'")
        )
    }

    // ---------------- 新建库直接带列（onCreate 路径） ----------------

    @Test
    fun `归档表 DDL 与读取列都包含情感四列`() {
        val ddl = EventArchiveCore.DDL_TABLE
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS event_archive"))
        for ((name, def) in EventSentimentCore.COLUMNS) {
            assertTrue("归档 DDL 缺少列 $name", ddl.contains(def))
        }
        // 读取列顺序：前 9 列不变，末尾四列与 row() 的 9..12 索引对应
        val cols = EventArchiveCore.SELECT_COLS.split(",")
        assertEquals(13, cols.size)
        assertEquals("importance", cols[8])
        assertEquals(columns, cols.drop(9))
        // 读取列必须是 DDL 的子集，否则查询会在老库上报 no such column
        for (col in cols) {
            assertTrue("归档表缺少读取列 $col", ddl.contains("$col "))
        }
    }

    @Test
    fun `搬迁 SQL 把情感四列一起带进归档`() {
        val sql = EventArchiveCore.moveSql(2)
        for (col in columns) {
            assertTrue("搬迁 SQL 缺少列 $col", sql.contains(col))
        }
        // 占位符仍然只有「归档时间 1 个 + id 2 个」，情感列是 SELECT 复制不是绑定
        assertEquals(3, sql.count { it == '?' })
        assertTrue(sql.contains("FROM event WHERE id IN (?,?)"))
        // dup_key 仍是空串（客户端没有服务端的跨源去重键）
        assertTrue(sql.contains("sentiment_hits,'',?"))
    }
}