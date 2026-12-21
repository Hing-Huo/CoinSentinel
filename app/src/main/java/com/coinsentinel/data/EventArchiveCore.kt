package com.coinsentinel.data

/**
 * 本地事件归档的纯逻辑（**无 Android 依赖**，可在 JVM 单测里直接跑）。
 *
 * 为什么要单独抽一层：归档的搬迁 SQL、分批、容量裁剪、`LIKE` 转义都是
 * 「参数拼错一个字符就静默丢数据」的地方——搬迁 SQL 里少一个占位符会让
 * `archived_at` 绑到 id 上，删错行不会报错但数据真没了。这些逻辑不依赖
 * `SQLiteDatabase`，抽出来就能用普通字符串断言钉住（`EventArchiveTest`）。
 *
 * 命名沿用 [MarketHistoryCore] 的做法：`Core` = 纯函数，外层 object 负责 IO 与线程。
 */
internal object EventArchiveCore {

    const val TABLE = "event_archive"

    /**
     * 归档容量上限：10 万条。
     *
     * 容量估算：每条约 300–400 字节（标题 + 摘要 + 来源/频道/币种 + 行开销），
     * 10 万条正文约 **30–40 MB**（含 `idx_arch_pub` / `idx_arch_sym` 索引与 SQLite 页开销；
     * 这是按 schema 推算的上界，**未在真机实测**——实际以
     * [EventStore.archiveStats] 的 `bytes` 为准）。
     *
     * 超出后按 `published_at` 从旧到新滚动删除（每批 ≤2000 行），
     * 保证「本地不会无限膨胀」；`event` 表（最近 30 天）仍然独立保留。
     */
    const val CAP = 100_000

    /**
     * 归档占用告警阈值（150 MB）。
     *
     * **仅用于 UI 提示，不触发任何自动删除**：`ArchiveStats.warn = bytes >= ARCHIVE_WARN_BYTES`
     * 时界面可以显示「本地存档占用偏大」。删除策略只由 [CAP] 决定，
     * 避免「体积到了就静默丢数据」这种用户不可预期的行为。
     */
    const val WARN_BYTES = 150L * 1024 * 1024

    /** 单批搬迁上限：一次清理不超过 2000 行，避免长事务把唯一的写线程占太久 */
    const val BATCH = 2_000

    /** 一条 SQL 里 `IN (...)` 的占位符上限（SQLite 默认 999 个变量，留余量） */
    const val SQL_CHUNK = 400

    /** 归档关键词上限（与主表 `q` 一致） */
    const val MAX_Q = 64

    /** 归档分页上限 */
    const val MAX_LIMIT = 100

    /** 归档表列顺序（与 [SELECT_COLS] 一致） */
    val DDL_TABLE: String
        get() = "CREATE TABLE IF NOT EXISTS event_archive(" +
            "id TEXT PRIMARY KEY," +
            "source TEXT NOT NULL," +
            "channel TEXT NOT NULL," +
            "title TEXT NOT NULL," +
            "summary TEXT NOT NULL DEFAULT ''," +
            "url TEXT NOT NULL DEFAULT ''," +
            "published_at INTEGER NOT NULL," +
            "fetched_at INTEGER NOT NULL," +
            "symbols TEXT NOT NULL DEFAULT ''," +
            "importance INTEGER NOT NULL DEFAULT 0" +
            // 情感四列与主表共用同一份定义（见 EventSentimentCore），老库由升级路径 ALTER 补齐
            EventSentimentCore.DDL_COLUMNS +
            ",dup_key TEXT NOT NULL DEFAULT ''," +
            "archived_at INTEGER NOT NULL DEFAULT 0)"

    const val DDL_IDX_PUB = "CREATE INDEX IF NOT EXISTS idx_arch_pub ON event_archive(published_at DESC)"
    const val DDL_IDX_SYM = "CREATE INDEX IF NOT EXISTS idx_arch_sym ON event_archive(symbols)"

    /**
     * 翻页复合游标（published_at, id）的配套索引。
     *
     * 旧实现只按 published_at 翻页（严格小于），同一毫秒批量入库的快讯跨页时会被
     * 永久跳过；复合游标需要 `ORDER BY published_at DESC, id DESC`，没有这条索引
     * 时 10 万条会退化成全表排序——索引与游标必须一起上。
     */
    const val DDL_IDX_PUB_ID =
        "CREATE INDEX IF NOT EXISTS idx_arch_pub_id ON event_archive(published_at DESC, id DESC)"

    /** 建归档区要执行的全部语句；全部 `IF NOT EXISTS`，可重复执行（升级重试也安全） */
    val DDL: List<String> get() = listOf(DDL_TABLE, DDL_IDX_PUB, DDL_IDX_SYM, DDL_IDX_PUB_ID)

    /**
     * 归档表读取列（顺序与 [EventStore.row] 一致，可直接复用行解析）。
     *
     * 末尾四个情感列与主表同序：`row()` 是两张表共用的，任何一处顺序不同
     * 都会让「币种」被读成「情感」而不会报错。
     */
    val SELECT_COLS: String
        get() = "id,source,channel,title,summary,url,published_at,symbols,importance," +
            EventSentimentCore.COLUMNS_CSV

    /**
     * 搬迁语句：把 `event` 表中选定的 id 复制进归档表。
     *
     * 两处字段映射：
     *  - `event` 没有 `fetched_at`，用写入时刻 `seen_at` 充当（语义都是「客户端拿到这条的时间」）；
     *  - 客户端没有服务端的 `dup_key`（那是跨源去重用的），归档时写空串。
     *
     * 参数顺序：`?` 按出现顺序绑定，`archived_at` 在 `id IN (...)` 之前，
     * 所以绑定数组必须是 `[now, *ids]`（[moveArgs] 就是这么组的）。
     *
     * @param count id 个数（只用来生成占位符，不参与绑定）
     */
    fun moveSql(count: Int): String = "INSERT OR REPLACE INTO event_archive(" +
        "id,source,channel,title,summary,url,published_at,fetched_at,symbols,importance," +
        "${EventSentimentCore.COLUMNS_CSV},dup_key,archived_at) " +
        "SELECT id,source,channel,title,summary,url,published_at,seen_at,symbols,importance," +
        "${EventSentimentCore.COLUMNS_CSV},'',? " +
        "FROM event WHERE id IN (${placeholders(count)})"

    /** [moveSql] 的绑定参数：归档时间在前，随后是 id 列表 */
    fun moveArgs(ids: List<String>, archivedAt: Long): Array<Any?> =
        arrayOf<Any?>(archivedAt, *ids.toTypedArray())

    /** 删主表行的语句（搬完之后才执行，避免搬一半就删） */
    fun deleteSql(count: Int): String = "DELETE FROM event WHERE id IN (${placeholders(count)})"

    // ---------------- 回填直写归档 ----------------

    /** 归档表全部列（写入顺序，与 [insertArchiveSql] 的占位符一一对应） */
    val INSERT_ARCHIVE_COLS: String
        get() = "id,source,channel,title,summary,url,published_at,fetched_at,symbols,importance," +
            "${EventSentimentCore.COLUMNS_CSV},dup_key,archived_at"

    /**
     * 回填时**直接把服务端的一页写进归档表**的语句。
     *
     * 为什么不经过主表 `event`：回填的历史通常是 30 天以外，写进主表只会：
     *  1. 污染事件页的「最近」口径（主表按 published_at 倒序取前 N 条）；
     *  2. 让下一次 `archiveNow` 白跑一趟搬运；
     *  3. 主表为空时还会把「本地最早」游标瞬间改到很旧，影响事件页增量。
     * 所以回填页直接落地归档区，`queryArchive` 立即可见。
     *
     * 占位符数量由 [INSERT_ARCHIVE_COLS] 的列数推导（不写死 12/16）：加列时
     * 少改一处就会「列数与值数不一致」而整批写入失败，推导写法让加列只剩一处改动。
     * 绑定顺序与列顺序完全一致，见 [insertArchiveArgs]。
     */
    fun insertArchiveSql(): String =
        "INSERT OR REPLACE INTO event_archive($INSERT_ARCHIVE_COLS) " +
            "VALUES(${placeholders(INSERT_ARCHIVE_COLS.count { it == ',' } + 1)})"

    /**
     * [insertArchiveSql] 的绑定参数。
     *
     * `fetchedAt` 用「本机写入时刻」：`EventApi.Event` 没有抓取时刻字段（服务端
     * `items[]` 不下发），用当前时间比写 0 更符合 `fetched_at` 的语义。
     * 参数顺序错位会把 `published_at` 写进 `summary` 之类的文本列而不报错，
     * 所以由单测逐位断言。
     */
    fun insertArchiveArgs(
        id: String,
        source: String,
        channel: String,
        title: String,
        summary: String,
        url: String,
        publishedAt: Long,
        fetchedAt: Long,
        symbolsCsv: String,
        importance: Int,
        sentiment: String,
        sentimentScore: Int,
        sentimentTargetsCsv: String,
        sentimentHitsCsv: String,
        archivedAt: Long
    ): Array<Any?> = arrayOf<Any?>(
        id, source, channel, title, summary, url, publishedAt, fetchedAt,
        symbolsCsv, importance, sentiment, sentimentScore, sentimentTargetsCsv,
        sentimentHitsCsv, "", archivedAt
    )

    /**
     * 回填下一页的游标。
     *
     * 服务端 `next_before` 为空时用**本页最早一条**兜底：服务端理论上在 `count == limit`
     * 时必给游标，但漏给时如果不兜底，回填就会误判「已到最早」，剩下的一半历史永远拉不到。
     */
    fun backfillCursor(nextBefore: Long?, earliestInPage: Long): Long =
        nextBefore ?: earliestInPage

    /**
     * 回填是否已到最早一条。
     *
     * 四种情况都必须停：
     *  - 空页；
     *  - 服务端没给下一页游标且本页不足一页（已经取完）；
     *  - 游标无效（<=0）；
     *  - **游标没有前移**（`cursor >= before`）：否则同一页会被无限重拉。
     */
    fun backfillDone(
        before: Long?,
        count: Int,
        nextBefore: Long?,
        pageLimit: Int,
        cursor: Long
    ): Boolean {
        if (count <= 0) return true
        if (nextBefore == null && count < pageLimit) return true
        if (cursor <= 0L) return true
        if (before != null && cursor >= before) return true
        return false
    }

    fun deleteArchiveSql(count: Int): String =
        "DELETE FROM event_archive WHERE id IN (${placeholders(count)})"

    /** 选最旧归档行做容量裁剪 */
    fun oldestArchiveSql(): String =
        "SELECT id FROM event_archive ORDER BY published_at ASC, id ASC LIMIT ?"

    private fun placeholders(n: Int): String =
        if (n <= 0) "NULL" else List(n) { "?" }.joinToString(",")

    /** 按 [max] 切分 id 列表；`max <= 0` 时按 [SQL_CHUNK] 处理 */
    fun chunkIds(ids: List<String>, max: Int = SQL_CHUNK): List<List<String>> {
        if (ids.isEmpty()) return emptyList()
        val size = if (max > 0) max else SQL_CHUNK
        return ids.chunked(size)
    }

    /** 超出容量需要删除的条数（不足容量时为 0） */
    fun overflowCount(count: Int, cap: Int = CAP): Int = if (count > cap) count - cap else 0

    /**
     * 从「按 published_at 升序」的 id 列表里选出要删的最旧条目。
     *
     * 单独抽成函数是为了让「删哪些」可以脱离 SQLite 断言：
     * 一旦排序方向写反（DESC 写成 ASC），删掉的就是最新的归档，用户会以为数据丢了。
     */
    fun oldestToTrim(idsOldestFirst: List<String>, excess: Int): List<String> {
        if (excess <= 0) return emptyList()
        return idsOldestFirst.take(excess)
    }

    /**
     * `LIKE` 通配符转义。
     *
     * 用户搜索 `100%` 或 `a_b` 时，`%`/`_` 是 LIKE 的通配符，不转义会命中全部行；
     * 反斜杠本身也要先转，否则 `\%` 会被拆成「转义符 + 通配符」。
     * 配合 SQL 里的 `ESCAPE '\'` 使用。
     */
    fun likeEscape(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    /**
     * 币种匹配参数：`(','||symbols||',') LIKE ? ESCAPE '\'`。
     *
     * 两头加逗号保证边界精确：`BTC` 命中 `BTC,ETH`，不会命中 `WBTC`。
     */
    fun symbolPattern(symbol: String): String = "%,${likeEscape(symbol.trim().uppercase())},%"

    /** 关键词参数：标题/摘要两边都套同一个 pattern；超长截断到 [MAX_Q]，不做报错 */
    fun qPattern(q: String): String = "%${likeEscape(q.trim().take(MAX_Q))}%"
}