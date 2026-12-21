package com.coinsentinel.data

import java.util.Locale

/**
 * 情感四列的**纯逻辑**定义与幂等迁移决策（无 Android 依赖，可在 JVM 单测里直接跑）。
 *
 * 为什么要单独抽出来：
 *  - 迁移是「一旦跑错就丢数据」的地方。`ALTER TABLE ... ADD COLUMN` 重复执行会抛
 *    `duplicate column name`，而升级事务失败会重试 —— 所以必须先读 `PRAGMA table_info`
 *    判断列是否存在，再决定 ALTER；
 *  - 这里把「已有列名集合 → 还需执行的 ALTER 语句」做成纯函数，单测可以断言
 *    「第一次补齐四列、第二次返回空表（幂等）」，不需要 Robolectric 或真机。
 *
 * 两处表共用同一份列定义（`event` 主表与 `event_archive` 归档表）：两处各写一份，
 * 换版本时漏改一处就会出现「主表有情感、归档没有」，归档页永远显示中性。
 *
 * 命名沿用 [EventArchiveCore]：`Core` = 纯函数，外层 [EventStore] 负责 IO 与线程。
 */
internal object EventSentimentCore {

    /** 主表（最近 30 天，事件页取数窗口） */
    const val TABLE_EVENT = "event"

    /** 归档表（超出保留期的本地历史） */
    const val TABLE_ARCHIVE = "event_archive"

    /**
     * 情感四列：列名 → 列定义。
     *
     * 默认值与服务端「缺字段」语义一致（中性 / 0 / 空 CSV），所以旧行被 ALTER
     * 补齐后立刻就是一条可渲染的中性事件，不需要回填脚本。
     *
     * 顺序固定，`SELECT` 列顺序与 [EventStore] 的 `row()` 索引一一对应。
     */
    val COLUMNS: List<Pair<String, String>> = listOf(
        "sentiment" to "sentiment TEXT DEFAULT 'neutral'",
        "sentiment_score" to "sentiment_score INTEGER DEFAULT 0",
        "sentiment_targets" to "sentiment_targets TEXT DEFAULT ''",
        "sentiment_hits" to "sentiment_hits TEXT DEFAULT ''"
    )

    /** 只取列名（用于断言 SELECT 列覆盖、以及表结构与定义一致） */
    val COLUMN_NAMES: List<String> get() = COLUMNS.map { it.first }

    /** 四列拼成的 CSV（新建表 DDL 与显式 INSERT 列名都用它，避免两处漂移） */
    val COLUMNS_CSV: String get() = COLUMN_NAMES.joinToString(",")

    /** 四列在 DDL 里的定义片段（`CREATE TABLE` 用） */
    val DDL_COLUMNS: String get() = COLUMNS.joinToString(",") { ",${it.second}" }

    /** 单条 ALTER：`ALTER TABLE event ADD COLUMN sentiment TEXT DEFAULT 'neutral'` */
    fun alterSql(table: String, columnDdl: String): String =
        "ALTER TABLE $table ADD COLUMN $columnDdl"

    /**
     * 算出还缺哪些列（纯函数，幂等的核心）。
     *
     * @param existing `PRAGMA table_info(<table>)` 读到的列名；大小写不敏感比较
     *                 （SQLite 自己也不区分列名大小写）
     * @return 需要执行的 ALTER 语句，顺序固定；全部存在时返回空表
     */
    fun pendingAlter(table: String, existing: Collection<String>): List<String> {
        val have = HashSet<String>(existing.size)
        for (name in existing) have.add(name.trim().lowercase(Locale.US))
        val out = ArrayList<String>(COLUMNS.size)
        for ((name, ddl) in COLUMNS) {
            if (!have.contains(name.lowercase(Locale.US))) out.add(alterSql(table, ddl))
        }
        return out
    }

    /** 表名是否在受管范围内（只给日志/断言用，防止把别的表也 ALTER） */
    fun isManagedTable(table: String): Boolean {
        val t = table.trim().lowercase(Locale.US)
        return t == TABLE_EVENT || t == TABLE_ARCHIVE
    }
}