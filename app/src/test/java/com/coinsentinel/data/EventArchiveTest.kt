package com.coinsentinel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地事件归档的纯逻辑回归（[EventArchiveCore]）。
 *
 * 归档区最容易出的问题不是崩溃，而是**静默丢数据**：
 *  - 搬迁 SQL 少一个占位符 → `archived_at` 绑到 id 上，`DELETE` 删错行，不报错；
 *  - 容量裁剪排序写反 → 删掉最新的归档，用户以为「本地存了但看不到」；
 *  - `%`/`_` 没转义 → 搜 `100%` 命中全部行；
 *  - 币种用 `LIKE '%BTC%'` → 搜 BTC 把 `WBTC` 也带出来。
 *
 * 这些逻辑都在纯函数里，用字符串断言钉住，不需要 Robolectric / 真机。
 */
class EventArchiveTest {

    // ---------------- 搬迁 SQL 与分批 ----------------

    @Test
    fun `搬迁 SQL 把 seen_at 映射成 fetched_at 并带独立归档时间`() {
        val ids = listOf("id-a", "id-b", "id-c")
        val sql = EventArchiveCore.moveSql(ids.size)

        assertTrue(sql.startsWith("INSERT OR REPLACE INTO event_archive("))
        // 客户端主表没有 fetched_at / dup_key：前者用 seen_at 充当，后者写空串
        assertTrue(sql.contains("seen_at"))
        assertTrue(sql.contains("'',?"))
        assertTrue(sql.contains("FROM event WHERE id IN (?,?,?)"))
        // 参数个数 = 归档时间 1 个 + id 3 个；顺序错了就会把时间写进 id 列
        assertEquals(4, sql.count { it == '?' })

        val args = EventArchiveCore.moveArgs(ids, 1_731_700_000_000L)
        assertEquals(4, args.size)
        assertEquals(1_731_700_000_000L, args[0])
        assertEquals(ids, args.drop(1))
    }

    @Test
    fun `删除语句与归档裁剪语句的占位符数量一致`() {
        assertEquals(3, EventArchiveCore.deleteSql(3).count { it == '?' })
        assertTrue(EventArchiveCore.deleteSql(3).contains("DELETE FROM event WHERE id IN (?,?,?)"))
        assertEquals(2, EventArchiveCore.deleteArchiveSql(2).count { it == '?' })
        assertTrue(EventArchiveCore.deleteArchiveSql(2).contains("DELETE FROM event_archive"))
        // 0 条时生成合法 SQL（IN (NULL) 命中空集），而不是 `IN ()` 这种语法错误
        assertEquals("DELETE FROM event WHERE id IN (NULL)", EventArchiveCore.deleteSql(0))
    }

    @Test
    fun `id 列表按 SQLite 变量上限分批且顺序不变`() {
        // 默认每批 400：400 + 1 个归档时间占位符，仍低于 SQLite 的 999 变量上限
        assertEquals(400, EventArchiveCore.SQL_CHUNK)
        val ids = (1..1000).map { "id$it" }
        val chunks = EventArchiveCore.chunkIds(ids)
        assertEquals(3, chunks.size)
        assertEquals(400, chunks[0].size)
        assertEquals(400, chunks[1].size)
        assertEquals(200, chunks[2].size)
        // 分批不能打乱顺序：搬迁与删除依赖同一批 id 一一对应
        assertEquals(ids, chunks.flatten())
        assertTrue(EventArchiveCore.chunkIds(emptyList()).isEmpty())
        assertEquals(2, EventArchiveCore.chunkIds(listOf("a", "b", "c"), 2).size)
    }

    // ---------------- 容量裁剪 ----------------

    @Test
    fun `超出容量的部分只删最旧的那些`() {
        // 10 万条上限（用户追加上限后的口径）
        assertEquals(100_000, EventArchiveCore.CAP)
        assertEquals(100_000, EventStore.ARCHIVE_CAP)
        assertEquals(150L * 1024 * 1024, EventArchiveCore.WARN_BYTES)
        assertEquals(EventArchiveCore.WARN_BYTES, EventStore.ARCHIVE_WARN_BYTES)

        assertEquals(0, EventArchiveCore.overflowCount(100_000))
        assertEquals(1, EventArchiveCore.overflowCount(100_001))
        assertEquals(500, EventArchiveCore.overflowCount(100_500))

        // 传入的列表必须按 published_at 升序（最旧在前），裁剪取的是前 N 条
        val oldestFirst = listOf("old-1", "old-2", "old-3")
        assertEquals(listOf("old-1", "old-2"), EventArchiveCore.oldestToTrim(oldestFirst, 2))
        assertTrue(EventArchiveCore.oldestToTrim(oldestFirst, 0).isEmpty())
        assertTrue(EventArchiveCore.oldestToTrim(oldestFirst, -5).isEmpty())
        // 要删的比现有还多时只删现有的，不越界
        assertEquals(oldestFirst, EventArchiveCore.oldestToTrim(oldestFirst, 99))

        // 排序方向写反就会删最新：这里直接钉住 SQL 的 ORDER BY
        assertTrue(EventArchiveCore.oldestArchiveSql().contains("ORDER BY published_at ASC"))
        assertTrue(EventArchiveCore.oldestArchiveSql().contains("LIMIT ?"))
    }

    // ---------------- 关键词 LIKE 转义 ----------------

    @Test
    fun `关键词里的 LIKE 通配符被转义`() {
        assertEquals("\\%", EventArchiveCore.likeEscape("%"))
        assertEquals("\\_", EventArchiveCore.likeEscape("_"))
        // 反斜杠必须先转，否则 `\%` 会被拆成「转义符 + 通配符」
        assertEquals("\\\\", EventArchiveCore.likeEscape("\\"))
        assertEquals("a\\%b\\_c\\\\d", EventArchiveCore.likeEscape("a%b_c\\d"))

        // pattern 两头是真正的通配符，用户输入里的 % / _ 是字面量
        assertEquals("%50\\%%", EventArchiveCore.qPattern(" 50% "))
        assertEquals("%100\\_x%", EventArchiveCore.qPattern("100_x"))
        // 超长关键词截断到 64 字符（不报错，也不让 LIKE 跑一个超长串）
        val long = "a".repeat(100)
        assertEquals("%${"a".repeat(64)}%", EventArchiveCore.qPattern(long))
        assertEquals(64, EventArchiveCore.MAX_Q)
    }

    // ---------------- 币种边界 ----------------

    @Test
    fun `币种按逗号边界精确匹配不串 WBTC`() {
        assertEquals("%,BTC,%", EventArchiveCore.symbolPattern("BTC"))
        // 大小写与空白归一化后再拼（服务端 symbols 是大写 CSV）
        assertEquals("%,BTC,%", EventArchiveCore.symbolPattern(" btc "))

        // 模拟 `(','||symbols||',') LIKE '%,BTC,%'` 的语义
        fun hit(symbols: String, pat: String): Boolean {
            val literal = pat.removePrefix("%").removeSuffix("%")
            return ",$symbols,".contains(literal)
        }
        assertTrue(hit("BTC", EventArchiveCore.symbolPattern("BTC")))
        assertTrue(hit("ETH,BTC", EventArchiveCore.symbolPattern("BTC")))
        assertFalse(hit("WBTC", EventArchiveCore.symbolPattern("BTC")))
        assertFalse(hit("BTCUSDT", EventArchiveCore.symbolPattern("BTC")))
        assertFalse(hit("WBTC,BTCUSDT", EventArchiveCore.symbolPattern("BTC")))

        // 币种里出现下划线时按字面匹配，不能当成单字符通配（A_B 不会命中 AXB）
        assertEquals("%,A\\_B,%", EventArchiveCore.symbolPattern("a_b"))
    }

    // ---------------- DDL ----------------

    @Test
    fun `归档 DDL 幂等且列与查询列一致`() {
        // 4 条：建表 + published_at 索引 + symbols 索引 + 复合游标索引（published_at, id）
        assertEquals(4, EventArchiveCore.DDL.size)
        for (sql in EventArchiveCore.DDL) {
            // onCreate 与 onUpgrade 共用同一份 DDL，升级重试时必须幂等
            assertTrue("缺少 IF NOT EXISTS: $sql", sql.contains("IF NOT EXISTS"))
        }
        val table = EventArchiveCore.DDL_TABLE
        assertTrue(table.contains("CREATE TABLE IF NOT EXISTS event_archive"))
        for (col in EventArchiveCore.SELECT_COLS.split(",")) {
            assertTrue("归档表缺少列 $col", table.contains("$col "))
        }
        // 归档专属列：归档时刻、抓取时刻、跨源去重键
        assertTrue(table.contains("archived_at INTEGER NOT NULL DEFAULT 0"))
        assertTrue(table.contains("fetched_at INTEGER NOT NULL"))
        assertTrue(table.contains("dup_key TEXT NOT NULL DEFAULT ''"))
        // 分页靠 published_at 索引，10 万条下不能退化成全表扫描
        assertTrue(EventArchiveCore.DDL_IDX_PUB.contains("idx_arch_pub ON event_archive(published_at DESC)"))
        // 复合游标（同毫秒批量事件跨页不丢）必须有配套索引，否则追加 id 排序会退化全表排序
        assertTrue(
            EventArchiveCore.DDL_IDX_PUB_ID.contains(
                "idx_arch_pub_id ON event_archive(published_at DESC, id DESC)"
            )
        )
        assertEquals(100, EventArchiveCore.MAX_LIMIT)
    }

    // ---------------- 回填直写归档 ----------------

    @Test
    fun `回填页的归档写入 SQL 与参数顺序固定`() {
        val sql = EventArchiveCore.insertArchiveSql()
        assertTrue(sql.startsWith("INSERT OR REPLACE INTO event_archive("))
        val cols = EventArchiveCore.INSERT_ARCHIVE_COLS.split(",")
        // 16 列 = 16 个占位符（v3 新增 4 个情感列）：dup_key 也显式绑定空串，
        // 列数与占位符数一致才不会错位
        assertEquals(16, cols.size)
        assertEquals(cols.size, sql.count { it == '?' })
        assertTrue(sql.contains("dup_key,archived_at"))
        // 情感四列必须在写入列里：漏一列会让归档页的标签永远显示「中性」
        assertEquals(
            listOf("sentiment", "sentiment_score", "sentiment_targets", "sentiment_hits"),
            EventSentimentCore.COLUMN_NAMES
        )
        for (col in EventSentimentCore.COLUMN_NAMES) {
            assertTrue("归档写入缺少列 $col", cols.contains(col))
        }

        val args = EventArchiveCore.insertArchiveArgs(
            id = "id-1",
            source = "eqn",
            channel = "tier2",
            title = "标题",
            summary = "摘要",
            url = "https://example.com/a",
            publishedAt = 1_700_000_000_000L,
            fetchedAt = 1_700_000_500_000L,
            symbolsCsv = "BTC,ETH",
            importance = 1,
            sentiment = "bearish",
            sentimentScore = -3,
            sentimentTargetsCsv = "BTC,BNB",
            sentimentHitsCsv = "rule:delisting,target:primary",
            archivedAt = 1_700_000_900_000L
        )
        // 逐位断言：published_at 与 fetched_at 错位会把时间写进文本列且不报错
        assertEquals(cols.size, args.size)
        assertEquals(0, cols.indexOf("id"))
        assertEquals("id-1", args[cols.indexOf("id")])
        assertEquals("eqn", args[cols.indexOf("source")])
        assertEquals("标题", args[cols.indexOf("title")])
        assertEquals(1_700_000_000_000L, args[cols.indexOf("published_at")])
        assertEquals(1_700_000_500_000L, args[cols.indexOf("fetched_at")])
        assertEquals("BTC,ETH", args[cols.indexOf("symbols")])
        assertEquals(1, args[cols.indexOf("importance")])
        assertEquals("bearish", args[cols.indexOf("sentiment")])
        assertEquals(-3, args[cols.indexOf("sentiment_score")])
        assertEquals("BTC,BNB", args[cols.indexOf("sentiment_targets")])
        assertEquals("rule:delisting,target:primary", args[cols.indexOf("sentiment_hits")])
        assertEquals("", args[cols.indexOf("dup_key")])
        assertEquals(1_700_000_900_000L, args[cols.indexOf("archived_at")])
    }

    @Test
    fun `回填游标优先用服务端 next_before 并在缺失时用页内最早兜底`() {
        assertEquals(1_000L, EventArchiveCore.backfillCursor(1_000L, 900L))
        // 服务端漏给游标（count==limit 的极端情况）时用本页最早兜底，
        // 否则会误判「已到最早」，剩下的一半历史永远拉不到
        assertEquals(900L, EventArchiveCore.backfillCursor(null, 900L))

        // 第一页（主表为空）：before=null，一页满量 -> 继续
        assertFalse(EventArchiveCore.backfillDone(null, 100, 900L, 100, 900L))
        // 服务端没给游标且不足一页 -> 到头
        assertTrue(EventArchiveCore.backfillDone(null, 37, null, 100, 37L))
        // 游标没有前移（同毫秒边界）-> 到头，防死循环
        assertTrue(EventArchiveCore.backfillDone(900L, 100, 900L, 100, 900L))
        assertTrue(EventArchiveCore.backfillDone(900L, 100, 950L, 100, 950L))
        // 正常前移 -> 继续
        assertFalse(EventArchiveCore.backfillDone(900L, 100, 500L, 100, 500L))
        // 空页 / 无效游标 -> 到头
        assertTrue(EventArchiveCore.backfillDone(900L, 0, 500L, 100, 500L))
        assertTrue(EventArchiveCore.backfillDone(900L, 100, 0L, 100, 0L))
    }

    @Test
    fun `回填写入同样受归档容量上限约束`() {
        // 回填 20 页 × 100 条 = 2000 条，写入后必须走同一套裁剪逻辑（CAP 仍是 10 万）
        val afterBackfill = EventArchiveCore.CAP + 10
        assertEquals(10, EventArchiveCore.overflowCount(afterBackfill))
        val oldestFirst = (1..10).map { "old-$it" }
        assertEquals(oldestFirst, EventArchiveCore.oldestToTrim(oldestFirst, 10))
        assertTrue(EventArchiveCore.oldestArchiveSql().contains("ORDER BY published_at ASC"))
    }
}