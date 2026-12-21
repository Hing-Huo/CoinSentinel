package com.coinsentinel.data

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.coinsentinel.net.EventApi
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 客户端事件缓存（`events.db`）。
 *
 * 职责边界（C-EVENT-STORE@1）：只做本地持久化与查询，**不发网络、不做 UI**。
 *  - 事件页（T5）冷启动无网时先渲染这里的内容（R3.7）；
 *  - 告警详情（T6）在 ±30 分钟窗口内查本地事件做归因（R4.1–R4.4），不联网。
 *
 * 设计取舍：
 *  - **单表单线程**。事件量级很小（30 天保留期 × 每天几百条），一条
 *    `Executors.newSingleThreadExecutor()` 就够；所有读写串行化，不需要额外锁，
 *    也不会出现「边删边写」把游标搞乱。
 *  - **超出保留期的数据不删，搬进归档区**。服务端 `/events` 只返最近 50–100 条，
 *    直接 DELETE 等于永久丢失。`trim` 现在走「先搬后删」：过期行先复制到
 *    `event_archive`，再从 `event` 删除。归档区单独统计与容量上限
 *    （[ARCHIVE_CAP] 条滚动），可长期查看（[queryArchive]），也可从前一页
 *    `before` 游标继续向前回填历史（[backfillBefore]）。
 *  - **库打不开时全部安全空转**。`ready=false`，所有方法返回空表 / 0 / 默认值，
 *    不能因为一个建库失败把事件页或告警详情打崩（R4.3）。
 *  - **打开是异步的，但顺序有保证**。`init` 先提交建库任务，之后 `query`/`upsert`
 *    提交的任务在同一单线程队列里排在它后面，所以它们执行时库已经就绪。
 *  - **lastSync 用独立 SharedPreferences**，不写 [Store]：迁移、备份、清数据
 *    都不该和用户配置绑在一起（R3.7 只需要「上次同步时刻」这一个数字）。
 */
object EventStore {

    private const val TAG = "EventStore"
    private const val DB = "events.db"

    /**
     * 库版本。
     *  - v1：只有 `event` 主表；
     *  - v2：新增 `event_archive` 归档表；
     *  - v3：`event` 与 `event_archive` 各补 4 个情感列（见 [EventSentimentCore]），
     *        迁移走幂等 `PRAGMA table_info` + `ALTER TABLE`，**不 DROP 不重建**。
     */
    private const val VER = 3

    private const val THREAD = "EventStore"

    private const val PREF = "events_sync"
    private const val K_LAST = "last"

    /** 告警详情最多展示 5 条，多出来的对用户没有价值（C-EVENT-STORE@1） */
    private const val AROUND_MAX = 5

    /** 单批搬迁上限 2000 行；一次 trim 最多处理 5 批，剩余的下次继续 */
    private const val TRIM_MAX = EventArchiveCore.BATCH
    private const val TRIM_ROUNDS = 5

    /** 历史回填：单页 100 条（服务端 `/events` 的 limit 上限） */
    private const val BACKFILL_PAGE = 100
    private const val BACKFILL_MAX_PAGES = 200

    /** `IN (...)` 的占位符个数：SQLite 默认变量上限是 999，留足余量 */
    private const val SQL_CHUNK = EventArchiveCore.SQL_CHUNK

    /** 归档容量上限（10 万条）：超出后按 `published_at` 从旧到新滚动删除 */
    const val ARCHIVE_CAP = EventArchiveCore.CAP

    /** 归档占用告警阈值（150 MB）：只给 UI 提示用，不自动删数据 */
    const val ARCHIVE_WARN_BYTES = EventArchiveCore.WARN_BYTES

    /**
     * 读取列。
     *
     * 列顺序必须与 [row] 的索引一一对应；末尾四个情感列与
     * [EventArchiveCore.SELECT_COLS] 保持同序（两张表共用 [row]）。
     */
    private val SELECT_COLS: String
        get() = "id,source,channel,title,summary,url,published_at,symbols,importance," +
            EventSentimentCore.COLUMNS_CSV

    private var helper: Helper? = null

    @Volatile
    private var db: SQLiteDatabase? = null

    @Volatile
    private var exec: ExecutorService? = null

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var failed = false

    @Volatile
    private var ready = false

    private var sp: SharedPreferences? = null

    /**
     * 初始化（幂等）。
     *
     * 在 [App.onCreate] 里紧跟 `MarketHistory.init(this)` 调用一行；重复调用直接返回，
     * 不会重建执行器、不会重开库。
     */
    fun init(context: Context) {
        synchronized(this) {
            if (exec != null) return
            val ctx = context.applicationContext
            appCtx = ctx
            val e = Executors.newSingleThreadExecutor { r ->
                Thread(r, THREAD).apply { isDaemon = true }
            }
            exec = e
            try {
                sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            } catch (ex: Exception) {
                // 存储不可用（分区被卸载等）只影响「缓存于 …」文案，不影响读写事件
                Log.w(TAG, "open prefs failed", ex)
            }
            // 建库任务先入队：同一线程的 FIFO 保证后续 query/upsert 一定能看到 db
            try {
                e.execute { openDb() }
            } catch (ex: Exception) {
                Log.w(TAG, "queue open failed", ex)
            }
        }
        Log.i(TAG, "init")
    }

    /** 库是否可用。库打不开时恒为 false，调用方据此把事件页标成「缓存不可用」 */
    fun ready(): Boolean = ready

    private fun openDb() {
        if (db != null) return
        try {
            val app = appCtx ?: return
            val h = helper ?: Helper(app).also { helper = it }
            val d = h.writableDatabase
            // PRAGMA 返回结果集，execSQL 会抛 "Queries can be performed..."，必须走 rawQuery
            d.rawQuery("PRAGMA busy_timeout=3000", null).use { it.moveToFirst() }
            db = d
            failed = false
            ready = true
            Log.i(TAG, "db ready")
        } catch (ex: Exception) {
            // 磁盘满 / 库文件损坏：保持 ready=false，读写方法安全空转（不抛到调用方）
            failed = true
            ready = false
            db = null
            try {
                helper?.close()
            } catch (ignored: Exception) {
            }
            helper = null
            Log.w(TAG, "open db failed", ex)
        }
    }

    // ---------------- 写入 ----------------

    /**
     * 写入/更新一批事件，回调**本次新增条数**（`id` 原先不存在的条数）。
     *
     * 为什么要区分「新增」与「更新」：事件页用这个数字判断要不要刷新列表并更新 `lastSync`；
     * 服务端每轮采集都会重发同一批条目，若把更新也计数，界面会一直以为「有新事件」。
     *
     * 实现方式：事务内先按 id 批量查已存在的集合，再 `INSERT OR REPLACE` 全量写入。
     *  - 不使用 `insertWithOnConflict` 的返回值判断：`CONFLICT_REPLACE` 是先删后插，
     *    返回的 rowId 对「新增」和「替换」都非 -1，无法区分；
     *  - 同批内可能重复（服务端分页边界），先按 id 去重，重复的只算一次新增。
     *
     * 服务端为权威：同一 id 再写一次会用最新 `summary` 覆盖本地（原文更正场景）。
     * 回调在 EventStore 自己的单线程上，调用方需要切主线程时自行 `runOnUiThread`。
     */
    fun upsert(items: List<EventApi.Event>, cb: (Int) -> Unit = {}) {
        if (items.isEmpty()) {
            cb(0)
            return
        }
        val e = exec
        if (e == null) {
            cb(0)
            return
        }
        try {
            e.execute {
                var added = 0
                try {
                    added = upsertSync(items)
                } catch (ex: Exception) {
                    Log.w(TAG, "upsert failed", ex)
                }
                cb(added)
            }
        } catch (ex: Exception) {
            // 执行器已关闭（进程退出中）：按 0 条处理，不把异常抛给调用方
            Log.w(TAG, "queue upsert failed", ex)
            cb(0)
        }
    }

    private fun upsertSync(items: List<EventApi.Event>): Int {
        val d = db ?: return 0
        val uniq = LinkedHashMap<String, EventApi.Event>()
        for (it in items) {
            if (it.id.isNotBlank()) uniq[it.id] = it
        }
        if (uniq.isEmpty()) return 0

        val now = System.currentTimeMillis()
        var added = 0
        d.beginTransaction()
        try {
            // 一次事务、一次批量查询：200 条事件时比逐条 SELECT 少一个数量级的往返
            val exists = HashSet<String>(uniq.size)
            for (chunk in uniq.keys.chunked(SQL_CHUNK)) {
                val placeholders = chunk.joinToString(",") { "?" }
                d.rawQuery(
                    "SELECT id FROM event WHERE id IN ($placeholders)",
                    chunk.toTypedArray()
                ).use { c ->
                    while (c.moveToNext()) exists.add(c.getString(0))
                }
            }
            val st = d.compileStatement(
                "INSERT OR REPLACE INTO event($SELECT_COLS,seen_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
            )
            for ((id, ev) in uniq) {
                if (!exists.contains(id)) added++
                st.clearBindings()
                st.bindString(1, id)
                st.bindString(2, ev.source)
                st.bindString(3, ev.channel)
                st.bindString(4, ev.title)
                st.bindString(5, ev.summary)
                st.bindString(6, ev.url)
                st.bindLong(7, ev.publishedAt)
                st.bindString(8, symbolsCsv(ev.symbols))
                st.bindLong(9, ev.importance.toLong())
                st.bindString(10, sentimentOf(ev))
                st.bindLong(11, ev.sentimentScore.toLong())
                st.bindString(12, targetsCsv(ev.sentimentTargets))
                st.bindString(13, hitsCsv(ev.sentimentHits))
                st.bindLong(14, now)
                st.executeInsert()
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        return added
    }

    /**
     * symbols 存 CSV（无空格、大写、去重升序）。
     *
     * 查询侧用 `(','||symbols||',') LIKE '%,BTC,%'` 精确匹配，
     * 保证 `BTC` 不会命中 `WBTC`，也不依赖 `LIKE '%BTC%'` 的模糊语义。
     */
    private fun symbolsCsv(list: List<String>): String =
        list.asSequence()
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString(",")

    /**
     * 入库前把情感归一（纯函数已在 [EventApi.normalizeSentiment] 里做过一遍）。
     *
     * 这里再归一一次的原因：`EventStore.upsert` 是公开入口，调用方可能自己 new
     * [EventApi.Event]（单测、以后的新页面），不能让一个非法字符串落库后
     * 变成「筛选不到、也不显示中性」的幽灵行。
     */
    private fun sentimentOf(ev: EventApi.Event): String =
        EventApi.normalizeSentiment(ev.sentiment)

    /**
     * 判定标的存 CSV（大写、保序去重，不排序）。
     *
     * 与 [symbolsCsv] 的区别：标的顺序本身有语义（服务端按 BTC / BNB 优先），
     * 界面要按这个顺序拼 `BTC·BNB·` 前缀，排序会把优先级打乱。
     */
    private fun targetsCsv(list: List<String>): String =
        list.asSequence()
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")

    /** 命中规则存 CSV：保留服务端原文（`rule:delisting` 这类键大小写有意义），只去空去重 */
    private fun hitsCsv(list: List<String>): String =
        list.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")

    // ---------------- 查询 ----------------

    /**
     * 按币种 / 频道取最近事件（`published_at DESC`）。
     *
     * @param symbol 大写后精确匹配 `symbols` 列；null/空串表示不筛
     * @param channel UI 频道桶（`listing`/`delisting`/`news`/`flash`/`korea`）；
     *                null/`all` 不筛；其它值按**具体服务端频道名**精确匹配
     * @param limit 返回上限；<=0 直接返回空表
     *
     * 回调在 EventStore 的单线程上，调用方自行切主线程。
     */
    fun query(symbol: String?, channel: String?, limit: Int, cb: (List<EventApi.Event>) -> Unit) {
        if (limit <= 0) {
            cb(emptyList())
            return
        }
        val e = exec
        if (e == null) {
            cb(emptyList())
            return
        }
        try {
            e.execute {
                val out = try {
                    querySync(symbol, channel, limit)
                } catch (ex: Exception) {
                    Log.w(TAG, "query failed", ex)
                    emptyList()
                }
                cb(out)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue query failed", ex)
            cb(emptyList())
        }
    }

    /** [query] 的参数顺序别名（任务书里写的是 `recent(limit, channel, symbol)`） */
    fun recent(limit: Int, channel: String? = null, symbol: String? = null, cb: (List<EventApi.Event>) -> Unit = {}) {
        query(symbol, channel, limit, cb)
    }

    private fun querySync(symbol: String?, channel: String?, limit: Int): List<EventApi.Event> {
        val d = db ?: return emptyList()
        val where = StringBuilder()
        val args = ArrayList<String>(4)

        val sym = symbol?.trim()?.uppercase().orEmpty()
        if (sym.isNotEmpty()) {
            where.append(" AND (','||symbols||',') LIKE ? ESCAPE '\\'")
            args.add("%,${likeEscape(sym)},%")
        }
        appendChannel(where, args, channel)

        return d.rawQuery(
            "SELECT $SELECT_COLS FROM event WHERE 1=1$where " +
                "ORDER BY published_at DESC, id DESC LIMIT ?",
            (args + limit.toString()).toTypedArray()
        ).use { c ->
            val out = ArrayList<EventApi.Event>(minOf(limit, 64))
            while (c.moveToNext()) out.add(row(c))
            out
        }
    }

    /**
     * 阻塞式窗口查询（给告警详情用，UI 线程）。
     *
     * [symbols] 任一命中即可（`OR`），时间窗 `[from, to]` 闭区间，按时间倒序。
     * 最多等 [timeoutMs]；超时返回当前已取到的结果（通常是空表），**不抛异常**：
     * 告警详情必须照常渲染，不能因为本地库慢一行就卡住（R4.3）。
     *
     * @param limit 上限 5（再多对详情文本没有意义）
     */
    fun aroundBlocking(
        symbols: List<String>,
        from: Long,
        to: Long,
        limit: Int,
        timeoutMs: Long = 200L
    ): List<EventApi.Event> {
        val syms = symbols.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (syms.isEmpty()) return emptyList()
        if (to <= 0L || from > to) return emptyList()
        val cap = limit.coerceIn(1, AROUND_MAX)

        val e = exec ?: return emptyList()
        // 已经在 EventStore 线程上再提交并等待会自锁（T6 理论上可能在回调里调用），直接查
        if (Thread.currentThread().name == THREAD) return aroundSync(syms, from, to, cap)

        val ref = AtomicReference<List<EventApi.Event>>(emptyList())
        val latch = CountDownLatch(1)
        try {
            e.execute {
                try {
                    ref.set(aroundSync(syms, from, to, cap))
                } catch (ex: Exception) {
                    Log.w(TAG, "around failed", ex)
                } finally {
                    // finally 里 countDown：查询异常时也必须放行等待方
                    latch.countDown()
                }
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue around failed", ex)
            return emptyList()
        }
        try {
            latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        // 超时（await 返回 false）时 ref 仍是空表：语义上就是「没有可归因的事件」
        return ref.get()
    }

    /**
     * [aroundBlocking] 的另一种描述方式（任务书：`aroundBlocking(symbol, tsMs, windowMs, limit)`）。
     *
     * 单个币种 + 以 [tsMs] 为中心、左右各 [windowMs] 的窗口，与契约版本等价。
     */
    fun aroundBlocking(
        symbol: String,
        tsMs: Long,
        windowMs: Long,
        limit: Int,
        timeoutMs: Long = 200L
    ): List<EventApi.Event> {
        val w = if (windowMs > 0L) windowMs else 0L
        return aroundBlocking(listOf(symbol), tsMs - w, tsMs + w, limit, timeoutMs)
    }

    private fun aroundSync(symbols: List<String>, from: Long, to: Long, limit: Int): List<EventApi.Event> {
        val d = db ?: return emptyList()
        val where = StringBuilder(" AND published_at >= ? AND published_at <= ?")
        val args = ArrayList<String>(symbols.size + 3)
        args.add(from.toString())
        args.add(to.toString())
        where.append(" AND (")
        for ((i, s) in symbols.withIndex()) {
            if (i > 0) where.append(" OR ")
            where.append("(','||symbols||',') LIKE ? ESCAPE '\\'")
            args.add("%,${likeEscape(s)},%")
        }
        where.append(")")
        args.add(limit.toString())
        return d.rawQuery(
            "SELECT $SELECT_COLS FROM event WHERE 1=1$where " +
                "ORDER BY published_at DESC, id DESC LIMIT ?",
            args.toTypedArray()
        ).use { c ->
            val out = ArrayList<EventApi.Event>(limit)
            while (c.moveToNext()) out.add(row(c))
            out
        }
    }

    /**
     * 频道桶 → SQL 条件（对应 C-EVENT-STORE@1 的「频道映射」）。
     *
     * 「上新」同时包含币安公告的 `listing` 与方程式 `binance` 频道，且要求
     * `importance>=1`：方程式的普通快讯也用 `binance` 频道，不加重要度会把快讯混进上新。
     */
    private fun appendChannel(where: StringBuilder, args: ArrayList<String>, channel: String?) {
        when (channel?.trim()?.lowercase()) {
            null, "", "all" -> Unit
            "listing" -> where.append(" AND channel IN ('listing','binance') AND importance >= 1")
            "delisting" -> where.append(" AND channel = 'delisting'")
            "news" -> where.append(" AND channel = 'news'")
            "flash" -> where.append(" AND channel IN ('tier2','tier3','alpha','pricechange','main')")
            "korea" -> where.append(" AND channel = 'korea'")
            else -> {
                // 其它值按具体频道名精确匹配：UI 若直接传 `tier2` / `main` 也能用
                where.append(" AND channel = ?")
                args.add(channel.trim().lowercase())
            }
        }
    }

    /** `LIKE` 通配符转义：币种里出现 `_` / `%` 时不能当成通配符 */
    private fun likeEscape(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    /**
     * 一行 → [EventApi.Event]（主表与归档表共用）。
     *
     * 情感四列用「列数够才读」的防御写法：v3 之前的库如果因为磁盘错误导致 ALTER
     * 未完成，查询仍能按中性降级渲染，而不是让整页抛 `CursorIndexOutOfBoundsException`。
     * 读到 NULL（理论上 ALTER 的 DEFAULT 会填值）同样按中性处理。
     */
    private fun row(c: android.database.Cursor): EventApi.Event {
        val n = c.columnCount
        val sentiment = if (n > 9) EventApi.normalizeSentiment(c.getString(9)) else EventApi.SENTIMENT_NEUTRAL
        val score = when {
            n <= 10 -> 0
            c.isNull(10) -> 0
            else -> c.getInt(10).coerceIn(EventApi.SCORE_MIN, EventApi.SCORE_MAX)
        }
        return EventApi.Event(
            id = c.getString(0),
            source = c.getString(1),
            channel = c.getString(2),
            title = c.getString(3),
            summary = c.getString(4),
            url = c.getString(5),
            publishedAt = c.getLong(6),
            symbols = csvToList(c.getString(7)),
            importance = c.getInt(8),
            sentiment = sentiment,
            sentimentScore = score,
            sentimentTargets = if (n > 11) csvToList(c.getString(11)) else emptyList(),
            sentimentHits = if (n > 12) csvToList(c.getString(12)) else emptyList()
        )
    }

    private fun csvToList(csv: String?): List<String> {
        if (csv.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>(4)
        for (s in csv.split(',')) {
            val v = s.trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    // ---------------- 同步时刻 / 清理 / 统计 ----------------

    /** 上次成功同步时刻（毫秒），0 表示从未同步。用于增量 `since` 与「缓存于 …」文案 */
    fun lastSync(): Long = try {
        sp?.getLong(K_LAST, 0L) ?: 0L
    } catch (e: Exception) {
        0L
    }

    /** 写入同步时刻；用 `apply()` 异步落盘，主线程调用不会卡 IO */
    fun setLastSync(v: Long) {
        try {
            sp?.edit()?.putLong(K_LAST, v)?.apply()
        } catch (e: Exception) {
            Log.w(TAG, "setLastSync failed", e)
        }
    }

    /**
     * 把超过保留期的事件**搬进归档区**（不再直接删除）。
     *
     * 与 [archiveNow] 等价，只是不关心搬入条数：「页面刷新后顺手清理」只需要
     * fire-and-forget，而「用户主动归档」需要知道搬了多少条。
     */
    fun trim(keepDays: Int) {
        archiveNow(keepDays)
    }

    /**
     * 立即执行一次「先搬后删」，回调本次**搬入归档的条数**。
     *
     * 每批 ≤[TRIM_MAX] 行、一次最多 [TRIM_ROUNDS] 批；剩余的下次调用继续——
     * 事件页每轮刷新都会触发 trim，积压总会被消化，不会出现一个长事务把写线程占死。
     * 回调在 EventStore 的单线程上，调用方自行切主线程。
     */
    fun archiveNow(keepDays: Int, cb: ((Int) -> Unit)? = null) {
        val days = keepDays.coerceIn(1, 365)
        val e = exec
        if (e == null) {
            cb?.invoke(0)
            return
        }
        try {
            e.execute {
                var moved = 0
                try {
                    moved = archiveSync(days)
                } catch (ex: Exception) {
                    Log.w(TAG, "archiveNow failed", ex)
                }
                cb?.invoke(moved)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue archiveNow failed", ex)
            cb?.invoke(0)
        }
    }

    /**
     * 先搬后删（同步，只在 EventStore 线程上调用）。
     *
     * 顺序不能反：必须先把行 INSERT 进归档、再 DELETE 主表，且两步在**同一事务**里。
     * 反过来（先删后搬）一旦中途失败，数据就真的没了——归档区存在的意义就是避免这个。
     */
    private fun archiveSync(days: Int): Int {
        val d = db ?: return 0
        val cut = System.currentTimeMillis() - days * 86_400_000L
        var moved = 0
        var rounds = 0
        do {
            val ids = selectExpiredIds(d, cut, TRIM_MAX)
            if (ids.isEmpty()) break
            d.beginTransaction()
            try {
                val now = System.currentTimeMillis()
                // 先搬：分批是为了不超过 SQLite 的绑定变量上限（999）
                for (chunk in EventArchiveCore.chunkIds(ids, SQL_CHUNK)) {
                    d.execSQL(EventArchiveCore.moveSql(chunk.size), EventArchiveCore.moveArgs(chunk, now))
                }
                // 后删；搬与删是同一批 id，中途异常会一起回滚
                for (chunk in EventArchiveCore.chunkIds(ids, SQL_CHUNK)) {
                    d.execSQL(EventArchiveCore.deleteSql(chunk.size), chunk.toTypedArray())
                }
                d.setTransactionSuccessful()
                moved += ids.size
            } finally {
                d.endTransaction()
            }
            // 每次搬迁后检查容量：超出部分按 published_at 最旧开始滚动删除
            pruneArchive(d)
            rounds++
        } while (rounds < TRIM_ROUNDS)
        // 没有过期行时也要查一次：容量上限可能因为换版本/手工改配置而在上一轮失效
        if (moved == 0) pruneArchive(d)
        return moved
    }

    /** 按 published_at 升序取一批过期 id（走 `idx_event_pub`） */
    private fun selectExpiredIds(d: SQLiteDatabase, cut: Long, limit: Int): List<String> =
        d.rawQuery(
            "SELECT id FROM event WHERE published_at < ? ORDER BY published_at ASC, id ASC LIMIT ?",
            arrayOf(cut.toString(), limit.toString())
        ).use { c ->
            val out = ArrayList<String>(minOf(limit, 256))
            while (c.moveToNext()) out.add(c.getString(0))
            out
        }

    /**
     * 归档容量裁剪：超过 [ARCHIVE_CAP] 的部分按 `published_at ASC` 删除最旧条目。
     *
     * 分批取 id、分批删（每批 ≤[SQL_CHUNK]），既不超绑定变量上限，也不会一个
     * DELETE 锁住整表。[EventArchiveCore.oldestToTrim] 是纯函数，单测可断言「删的是最旧的」。
     */
    /**
     * @param exclude 受保护的 id（本次回填写入的那批）：CAP 满时回填的都是更旧历史，
     * 不排除的话刚写完就会被「删最旧」误删——UI 显示回填成功，列表里却看不到
     */
    private fun pruneArchive(d: SQLiteDatabase, exclude: Set<String> = emptySet()) {
        var excess = EventArchiveCore.overflowCount(countArchive(d))
        while (excess > 0) {
            val take = minOf(excess + exclude.size, SQL_CHUNK)
            val ids = d.rawQuery(
                EventArchiveCore.oldestArchiveSql(),
                arrayOf(take.toString())
            ).use { c ->
                val out = ArrayList<String>(take)
                while (c.moveToNext()) out.add(c.getString(0))
                out
            }
            // 取回的已是最旧在前；这里再走一次纯函数，保证「删最旧」这条语义有单测兜底
            val victims = EventArchiveCore.oldestToTrim(ids, excess).filter { it !in exclude }
            if (victims.isEmpty()) break
            d.beginTransaction()
            try {
                for (chunk in EventArchiveCore.chunkIds(victims, SQL_CHUNK)) {
                    d.execSQL(EventArchiveCore.deleteArchiveSql(chunk.size), chunk.toTypedArray())
                }
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
            excess -= victims.size
        }
    }

    private fun countArchive(d: SQLiteDatabase): Int =
        d.rawQuery("SELECT COUNT(*) FROM event_archive", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    // ---------------- 归档查询 / 统计 / 回填 ----------------

    /** 归档统计。`warn` 只表示「占用偏大」（≥ [ARCHIVE_WARN_BYTES]），不代表要删数据 */
    data class ArchiveStats(
        val count: Int,
        val oldest: Long,
        val newest: Long,
        val bytes: Long,
        val warn: Boolean = false
    )

    /**
     * 分页查询归档区（`published_at DESC`）。
     *
     * @param before 翻页游标：上一页最后一条的 `publishedAt`，只取更早的；null 表示第一页
     * @param limit 上限 100（[EventArchiveCore.MAX_LIMIT]）
     * @param symbol 币种精确匹配（`(','||symbols||',') LIKE`，`BTC` 不会命中 `WBTC`）
     * @param q 关键词（标题或摘要，≤64 字符，`%`/`_` 已转义）
     *
     * 无过滤条件时走 `idx_arch_pub` 的倒序扫描，10 万条下也只读 `limit` 行；
     * 带 `symbol` 时 `(','||symbols||',')` 是表达式，用不上 `idx_arch_sym`，
     * 带 `q` 时 `LIKE '%kw%'` 前缀是通配符同样无法走索引（LIKE 的固有限制）——
     * 这两种过滤会在 EventStore 线程上扫一遍归档表，异步执行不阻塞界面；
     * 10 万条下的实际耗时**未在真机实测**，量级随数据量线性增长。
     *
     * 回调在 EventStore 的单线程上，调用方自行切主线程。
     */
    fun queryArchive(
        before: Long?,
        limit: Int,
        symbol: String?,
        q: String?,
        beforeId: String? = null,
        cb: (List<EventApi.Event>) -> Unit
    ) {
        if (limit <= 0) {
            cb(emptyList())
            return
        }
        val e = exec
        if (e == null) {
            cb(emptyList())
            return
        }
        try {
            e.execute {
                val out = try {
                    queryArchiveSync(before, limit, symbol, q, beforeId)
                } catch (ex: Exception) {
                    Log.w(TAG, "queryArchive failed", ex)
                    emptyList()
                }
                cb(out)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue queryArchive failed", ex)
            cb(emptyList())
        }
    }

    private fun queryArchiveSync(
        before: Long?,
        limit: Int,
        symbol: String?,
        q: String?,
        beforeId: String? = null
    ): List<EventApi.Event> {
        val d = db ?: return emptyList()
        val cap = limit.coerceIn(1, EventArchiveCore.MAX_LIMIT)
        val where = StringBuilder()
        val args = ArrayList<String>(6)

        if (before != null && before > 0L) {
            if (!beforeId.isNullOrEmpty()) {
                // 复合游标：同一毫秒批量入库的事件跨页时，单凭「published_at < ?」
                // 会把还没取到的同时间戳条目永久跳过；同时间戳再按 id 字典序切一刀
                where.append(" AND (published_at < ? OR (published_at = ? AND id < ?))")
                args.add(before.toString())
                args.add(before.toString())
                args.add(beforeId)
            } else {
                where.append(" AND published_at < ?")
                args.add(before.toString())
            }
        }
        val sym = symbol?.trim()?.uppercase().orEmpty()
        if (sym.isNotEmpty()) {
            where.append(" AND (','||symbols||',') LIKE ? ESCAPE '\\'")
            args.add(EventArchiveCore.symbolPattern(sym))
        }
        val kw = q?.trim().orEmpty()
        if (kw.isNotEmpty()) {
            where.append(" AND (title LIKE ? ESCAPE '\\' OR summary LIKE ? ESCAPE '\\')")
            val pat = EventArchiveCore.qPattern(kw)
            args.add(pat)
            args.add(pat)
        }
        args.add(cap.toString())
        // 排序与复合游标同序（published_at DESC, id DESC）：走 idx_arch_pub_id，
        // 不会退化成全表排序（旧注释里「不加 id」的顾虑由复合索引解决）
        return d.rawQuery(
            "SELECT ${EventArchiveCore.SELECT_COLS} FROM event_archive WHERE 1=1$where " +
                "ORDER BY published_at DESC, id DESC LIMIT ?",
            args.toTypedArray()
        ).use { c ->
            val out = ArrayList<EventApi.Event>(minOf(cap, 64))
            while (c.moveToNext()) out.add(row(c))
            out
        }
    }

    /** 归档统计（条数 / 最早 / 最新 / 占用）。异步，回调在 EventStore 线程 */
    fun archiveStats(cb: (ArchiveStats) -> Unit) {
        val e = exec
        if (e == null) {
            cb(ArchiveStats(0, 0L, 0L, 0L))
            return
        }
        try {
            e.execute {
                val st = try {
                    archiveStatsSync()
                } catch (ex: Exception) {
                    Log.w(TAG, "archiveStats failed", ex)
                    ArchiveStats(0, 0L, 0L, 0L)
                }
                cb(st)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue archiveStats failed", ex)
            cb(ArchiveStats(0, 0L, 0L, 0L))
        }
    }

    private fun archiveStatsSync(): ArchiveStats {
        val d = db ?: return ArchiveStats(0, 0L, 0L, 0L)
        val agg = d.rawQuery(
            "SELECT COUNT(*), MIN(published_at), MAX(published_at) FROM event_archive",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                Triple(
                    c.getInt(0),
                    if (c.isNull(1)) 0L else c.getLong(1),
                    if (c.isNull(2)) 0L else c.getLong(2)
                )
            } else {
                Triple(0, 0L, 0L)
            }
        }
        // PRAGMA page_count * page_size = 整个 events.db 的页占用（含 event 表与索引）。
        // 归档独占的精确值 SQLite 不直接提供（dbstat 需编译期开关），
        // 所以按整库上报，UI 口径写「本地存档占用」而不是「归档表占用」。
        val pages = d.rawQuery("PRAGMA page_count", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val pageSize = d.rawQuery("PRAGMA page_size", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val bytes = pages * pageSize
        return ArchiveStats(
            count = agg.first,
            oldest = agg.second,
            newest = agg.third,
            bytes = bytes,
            warn = bytes >= ARCHIVE_WARN_BYTES
        )
    }

    /**
     * 用主表最早一条的 `published_at` 作 `before` 游标，逐页向更早处回填历史。
     *
     * 服务端 `/events` 只给最近 100 条，冷装用户看不到更早的数据；这个入口把
     * 「服务端还能查到的历史」拉回本地（先进主表 `event`，再由 trim 搬进归档）。
     *
     * @param maxPages 最多拉几页（每页 100 条），默认 20 页 = 2000 条；上限 200 页
     * @param cb `(累计新增, 是否已到尽头)`。网络失败时 `done=false`，可稍后重试；
     *           空页 / 无下一页游标 / 游标没有前移都视为「已经到最早一条」
     *
     * 线程：每页 HTTP 在 OkHttp 线程、落库在 EventStore 单线程；下一页由 upsert
     * 回调（EventStore 线程）里再入队 HTTP，**不阻塞、不自锁**。
     */
    fun backfillBefore(maxPages: Int = 20, cb: ((Int, Boolean) -> Unit)? = null) {
        val pages = maxPages.coerceIn(1, BACKFILL_MAX_PAGES)
        val e = exec
        if (e == null) {
            cb?.invoke(0, true)
            return
        }
        try {
            e.execute {
                // 主表为空时没有游标可锚定：用 before=null 拉最新一页，
                // 再以返回结果里最早一条的 published_at 继续往前（而不是直接放弃回填）
                val start = earliestPublishedAtSync().takeIf { it > 0L }
                backfillPage(start, pages, 0, cb)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue backfill failed", ex)
            cb?.invoke(0, false)
        }
    }

    /**
     * 回填一页。
     *
     * 与旧实现的区别：**不再 upsert 主表**，而是直接写 `event_archive` ——
     * 回填的历史通常早于 30 天，写主表既污染事件页「最近」口径，又会被 trim 再搬一次；
     * 主表为空时还会把「本地最早」游标瞬间改到很旧。直接写归档后 `queryArchive` 立即可见。
     */
    private fun backfillPage(before: Long?, left: Int, added: Int, cb: ((Int, Boolean) -> Unit)?) {
        if (left <= 0) {
            cb?.invoke(added, false)
            return
        }
        EventApi.fetch(since = null, before = before, limit = BACKFILL_PAGE) { page, _ ->
            if (page == null) {
                // 网络/服务端失败：保留已入库的部分，标记未到尽头，由调用方决定是否重试
                cb?.invoke(added, false)
                return@fetch
            }
            if (page.items.isEmpty()) {
                cb?.invoke(added, true)
                return@fetch
            }
            val earliest = page.items.minOfOrNull { it.publishedAt } ?: 0L
            val cursor = EventArchiveCore.backfillCursor(page.nextBefore, earliest)
            val done = EventArchiveCore.backfillDone(
                before, page.items.size, page.nextBefore, BACKFILL_PAGE, cursor
            )
            // 直接落归档；回调在 EventStore 单线程上，继续下一页只是再入队一次 HTTP
            archivePage(page.items) { written ->
                val total = added + written
                if (done) cb?.invoke(total, true) else backfillPage(cursor, left - 1, total, cb)
            }
        }
    }

    /** 把一页回填数据写进归档并做容量检查（异步，回调在 EventStore 线程） */
    private fun archivePage(items: List<EventApi.Event>, cb: (Int) -> Unit) {
        val e = exec
        if (e == null) {
            cb(0)
            return
        }
        try {
            e.execute {
                var written = 0
                try {
                    written = insertArchiveBatch(items)
                    // 回填同样受 [ARCHIVE_CAP] 约束，但当页写入的 id 受保护：
                    // 否则 CAP 满时刚回填的更旧条目立刻被 prune 删掉，回填等于白干
                    db?.let { pruneArchive(it, items.mapNotNull { ev -> ev.id.ifBlank { null } }.toSet()) }
                } catch (ex: Exception) {
                    Log.w(TAG, "backfill archive failed", ex)
                }
                cb(written)
            }
        } catch (ex: Exception) {
            Log.w(TAG, "queue backfill archive failed", ex)
            cb(0)
        }
    }

    /**
     * 批量写入归档表（同步，只在 EventStore 线程上调用），返回**写入归档的条数**。
     *
     * `INSERT OR REPLACE`：同一 id 再回填一次用服务端最新内容覆盖（幂等）。
     * 计数用每条执行后的 `SELECT changes()` 累加 —— SQLite 的 `changes()` 只反映
     * **最近一条**语句，事务结束再读就只剩最后一行的 1。单批最多 100 条，
     * 在内存里读 changes() 的开销远小于一次磁盘 IO。
     */
    private fun insertArchiveBatch(items: List<EventApi.Event>): Int {
        val d = db ?: return 0
        val uniq = LinkedHashMap<String, EventApi.Event>()
        for (it in items) {
            if (it.id.isNotBlank()) uniq[it.id] = it
        }
        if (uniq.isEmpty()) return 0
        val now = System.currentTimeMillis()
        // 「回填 N 条」按**新增**计：INSERT OR REPLACE 的 changes() 把覆盖更新也算 1，
        // 重复回填同一区间会虚报。先查已有 id，返回值为真正的新增条数
        val existing = HashSet<String>()
        for (chunk in EventArchiveCore.chunkIds(uniq.keys.toList(), SQL_CHUNK)) {
            val marks = chunk.joinToString(",") { "?" }
            d.rawQuery(
                "SELECT id FROM event_archive WHERE id IN ($marks)",
                chunk.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) existing.add(c.getString(0))
            }
        }
        d.beginTransaction()
        try {
            val st = d.compileStatement(EventArchiveCore.insertArchiveSql())
            for ((id, ev) in uniq) {
                st.clearBindings()
                val args = EventArchiveCore.insertArchiveArgs(
                    id = id,
                    source = ev.source,
                    channel = ev.channel,
                    title = ev.title,
                    summary = ev.summary,
                    url = ev.url,
                    publishedAt = ev.publishedAt,
                    // Event 模型没有抓取时刻（服务端 items[] 不下发），用本机写入时刻
                    fetchedAt = now,
                    symbolsCsv = symbolsCsv(ev.symbols),
                    importance = ev.importance,
                    // 情感四列：回填的历史同样带服务端判定，归档页才能显示标签
                    sentiment = sentimentOf(ev),
                    sentimentScore = ev.sentimentScore,
                    sentimentTargetsCsv = targetsCsv(ev.sentimentTargets),
                    sentimentHitsCsv = hitsCsv(ev.sentimentHits),
                    archivedAt = now
                )
                for (i in args.indices) {
                    when (val v = args[i]) {
                        is String -> st.bindString(i + 1, v)
                        is Long -> st.bindLong(i + 1, v)
                        is Int -> st.bindLong(i + 1, v.toLong())
                        null -> st.bindNull(i + 1)
                        else -> st.bindString(i + 1, v.toString())
                    }
                }
                st.executeInsert()
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        return uniq.size - existing.size
    }

    private fun earliestPublishedAtSync(): Long {
        val d = db ?: return 0L
        return d.rawQuery("SELECT MIN(published_at) FROM event", null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }

    /** 设置页展示用的一行摘要（事件条数 / 最新时间 / 占用空间） */
    fun stats(): String {
        val d = db ?: return if (failed) "初始化失败" else "初始化中…"
        return try {
            val pair = d.rawQuery("SELECT COUNT(*), MAX(published_at) FROM event", null).use { c ->
                if (c.moveToFirst()) {
                    c.getLong(0) to (if (c.isNull(1)) 0L else c.getLong(1))
                } else {
                    0L to 0L
                }
            }
            val p = appCtx?.getDatabasePath(DB)
            // WAL 模式下 -wal 可能有几百 KB，只算主文件会严重低估占用
            val bytes = if (p == null) {
                0L
            } else {
                p.length() + File(p.path + "-wal").length() + File(p.path + "-shm").length()
            }
            val size = if (bytes < 1024) {
                "$bytes B"
            } else {
                String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            }
            val latest = if (pair.second <= 0L) {
                "无"
            } else {
                java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(java.util.Date(pair.second))
            }
            "事件 ${pair.first} 条 · 最新 $latest · $size"
        } catch (e: Exception) {
            "读取失败：${e.message}"
        }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB, null, VER) {

        override fun onConfigure(db: SQLiteDatabase) {
            // WAL：读（事件页）与写（增量同步）互不阻塞
            db.enableWriteAheadLogging()
            // 老库也补复合游标索引（onCreate/onUpgrade 不会为重开的老库再跑 DDL）；
            // IF NOT EXISTS 幂等，每次打开只查一次 sqlite_master，开销可忽略
            db.execSQL(EventArchiveCore.DDL_IDX_PUB_ID)
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS event(" +
                    "id TEXT PRIMARY KEY," +
                    "source TEXT NOT NULL," +
                    "channel TEXT NOT NULL," +
                    "title TEXT NOT NULL," +
                    "summary TEXT NOT NULL DEFAULT ''," +
                    "url TEXT NOT NULL," +
                    "published_at INTEGER NOT NULL," +
                    "symbols TEXT NOT NULL DEFAULT ''," +
                    "importance INTEGER NOT NULL DEFAULT 0" +
                    // 新装直接带情感四列（与升级路径共用 EventSentimentCore 的定义）
                    EventSentimentCore.DDL_COLUMNS +
                    ",seen_at INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_pub ON event(published_at DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_event_ch ON event(channel, published_at DESC)")
            // 新装用户直接带归档区：DDL 全部 IF NOT EXISTS，与升级路径共用同一份定义
            createArchive(db)
            // 新库里列已经建好，这里走一次 PRAGMA 检查只是为了让「建表」与「升级」
            // 共用同一条幂等路径（DDL 与 ALTER 两处定义一旦漂移，检查会立刻补上）
            ensureSentimentColumns(db, EventSentimentCore.TABLE_EVENT)
            ensureSentimentColumns(db, EventSentimentCore.TABLE_ARCHIVE)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // v1 → v2：新增本地事件归档区。
                // 用 IF NOT EXISTS 而不是「先查 sqlite_master」：升级事务失败会重试，
                // 重试时表已经建好，只有幂等 DDL 才不会第二次就崩在「table already exists」。
                // 不 DROP + CREATE：缓存数据在断网时是唯一可看的内容。
                createArchive(db)
            }
            if (oldVersion < 3) {
                // v2 → v3：两张表各补 4 个情感列。
                // 只 ALTER 追加、不重建：缓存数据必须原地保留（断网时是唯一可看的内容）。
                // ensure 内部先读 PRAGMA table_info，已存在的列不会再 ALTER ——
                // 升级事务失败重试时不会撞 `duplicate column name`。
                ensureSentimentColumns(db, EventSentimentCore.TABLE_EVENT)
                ensureSentimentColumns(db, EventSentimentCore.TABLE_ARCHIVE)
            }
        }

        /** 建归档表与索引（幂等，`onCreate` 与 `onUpgrade` 共用） */
        private fun createArchive(db: SQLiteDatabase) {
            for (sql in EventArchiveCore.DDL) db.execSQL(sql)
        }

        /**
         * 幂等补齐情感四列（`onCreate` 与 `onUpgrade` 共用）。
         *
         * 表不存在时什么都不做：`PRAGMA table_info` 对不存在的表返回空结果集，
         * 若直接 ALTER 会抛 `no such table` 把整个升级打回失败。
         *
         * 单条 ALTER 失败只记日志不中断：一条列加失败不应让另外三条也放弃，
         * 读取侧 [row] 对缺列已有「按中性降级」的兜底。
         */
        private fun ensureSentimentColumns(db: SQLiteDatabase, table: String) {
            val existing = ArrayList<String>(8)
            try {
                db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) {
                        while (c.moveToNext()) {
                            val v = c.getString(nameIdx)
                            if (!v.isNullOrBlank()) existing.add(v)
                        }
                    }
                }
            } catch (ex: Exception) {
                Log.w(TAG, "read table_info failed: $table", ex)
                return
            }
            if (existing.isEmpty()) return
            for (sql in EventSentimentCore.pendingAlter(table, existing)) {
                try {
                    db.execSQL(sql)
                } catch (ex: Exception) {
                    Log.w(TAG, "alter failed: $sql", ex)
                }
            }
        }
    }
}