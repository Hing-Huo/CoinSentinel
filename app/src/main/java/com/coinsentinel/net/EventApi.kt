package com.coinsentinel.net

import com.coinsentinel.data.RelayUrl
import com.coinsentinel.data.Store
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 事件层（交易所公告 / 上新下架 / 快讯）的取数层。
 *
 * 服务端在 `/events`、`/events/search`、`/events/stats` 三个路由上提供只读数据
 * （契约见 plan 2.2 的 C-EVENT-API@1）。客户端只依赖这里暴露的模型：
 * 事件页（T5）与告警归因（T6）都不再各自解析 JSON。
 *
 * 三条不能破的约定：
 *  1. 地址只能来自用户配置的中继地址 [Store.config.futuresApi]（归一化交给 [RelayUrl]），
 *     没配才回落内置常量 [RelayRouter.DEFAULT_BASE]；本文件不得出现新的 http(s) 字面量（R6.1）。
 *  2. 查询参数一律走 [HttpUrl.Builder]：`q` 里可能是中文和空格，手拼字符串会得到
 *     一个 OkHttp 能发、服务端读不懂的 URL（空格截断、中文变成乱码）。
 *  3. 回调式（[Callback]），不引入协程 —— 与 [EmotionApi]/[DivergenceApi] 保持一致。
 */
object EventApi {

    /** 一条事件。字段与 C-EVENT-API@1 的 `items[]` 一一对应，其余 JSON 键一律忽略 */
    data class Event(
        val id: String,
        val source: String,
        val channel: String,
        val title: String,
        val summary: String,
        val url: String,
        val publishedAt: Long,
        val symbols: List<String>,
        val importance: Int,
        /**
         * 服务端词典判定：[SENTIMENT_BULLISH] / [SENTIMENT_BEARISH] / [SENTIMENT_NEUTRAL]。
         *
         * 解析层已把缺失、空白、未知取值统一归一成 [SENTIMENT_NEUTRAL]：
         * 下游（事件页 / 存档页 / 筛选）不需要再做判空或大小写兼容。
         */
        val sentiment: String = SENTIMENT_NEUTRAL,
        /** 评分，已收敛到 [SCORE_MIN]..[SCORE_MAX]（服务端原本就是 -3..+3） */
        val sentimentScore: Int = 0,
        /** 判定标的（服务端按 BTC / BNB 优先排序），空列表表示没有具体标的 */
        val sentimentTargets: List<String> = emptyList(),
        /** 命中的词典规则（如 `rule:delisting`、`target:primary`），仅用于排查 */
        val sentimentHits: List<String> = emptyList()
    )

    /** 一页结果。[nextBefore] 为 null 表示没有下一页 */
    data class Page(val items: List<Event>, val nextBefore: Long?)

    /** 单个数据源的健康度（来自 `/events/stats` 的 `sources[]`） */
    data class SourceHealth(
        val source: String,
        val count: Int,
        val lastOkAt: Long,
        val lastErr: String?
    )

    /** 库整体统计。`stale=true` 表示数据已经不新鲜（0 条或最新一条早于 30 分钟） */
    data class Stats(
        val total: Int,
        val oldest: Long,
        val latest: Long,
        val stale: Boolean,
        val sources: List<SourceHealth>
    )

    /**
     * 服务端清洗后的原文正文（来自 `/events/article?id=`）。
     *
     * 为什么正文要走服务端：用户网络直连 `www.binance.com` 是 000 超时，
     * 而服务器可达 —— 手机端只拿纯文本段落，不再尝试直连原文站点。
     *
     * @param paragraphs 已清洗的段落（币安公告的 Lexical JSON 在服务端就拆好了）；
     *                   可能为空，表示「抓到了但页面没有正文」
     * @param images 正文配图 URL；当前 UI 不渲染，保留字段供以后扩展
     * @param fallback 服务端的降级标记：`summary` 表示 paragraphs 只是新闻摘要，
     *                 不是原文全文；null 表示是真正的正文
     */
    data class Article(
        val id: String,
        val title: String,
        val source: String,
        val url: String,
        val paragraphs: List<String>,
        val images: List<String>,
        val fallback: String?
    )

    private const val PATH_LIST = "/events"
    private const val PATH_SEARCH = "/events/search"
    private const val PATH_STATS = "/events/stats"
    private const val PATH_ARTICLE = "/events/article"

    /** 统一 UA（版本号由 App 启动时注入，见 Http.USER_AGENT） */
    private val UA: String get() = com.coinsentinel.net.Http.USER_AGENT

    /**
     * 正文抓取专用客户端：读超时放宽到 35 秒。
     *
     * 服务端 `/events/article` 是「实时抓取 + 清洗」接口：首次命中缓存前要去
     * 原文站（币安/CT）拉页面，慢的时候十几秒；全局默认 10s 读超时会在
     * 这种冷抓上稳定断线，阅读器只能一路降级到「原文加载失败」。
     */
    private val articleHttp by lazy {
        Http.derive {
            connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
            writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** 服务端 `limit` 上限（C-EVENT-API@1）：列表 100，搜索 50 */
    private const val MAX_LIST_LIMIT = 100
    private const val MAX_SEARCH_LIMIT = 50

    /** `q` 长度上限，与服务端一致：超了必 400，不如本地直接拦 */
    private const val MAX_Q_LEN = 64

    // ---------------- 情感字段口径 ----------------

    /** 利好 */
    const val SENTIMENT_BULLISH = "bullish"

    /** 利空 */
    const val SENTIMENT_BEARISH = "bearish"

    /** 中性（同时也是所有非法/缺失取值的归一目标） */
    const val SENTIMENT_NEUTRAL = "neutral"

    /** 服务端评分区间 */
    const val SCORE_MIN = -3
    const val SCORE_MAX = 3

    /**
     * 情感取值归一（纯函数）。
     *
     * 只认三个字面量（大小写不敏感、允许首尾空白）；其余一律 [SENTIMENT_NEUTRAL]。
     * 归一放在解析层而不是界面层：筛选、着色、存档回读都以同一份字符串做等值比较，
     * 只要有一处没归一，就会出现「筛选利空筛不到、标签显示红色」这类自相矛盾。
     */
    fun normalizeSentiment(raw: String?): String =
        when (raw?.trim()?.lowercase(Locale.US)) {
            SENTIMENT_BULLISH -> SENTIMENT_BULLISH
            SENTIMENT_BEARISH -> SENTIMENT_BEARISH
            else -> SENTIMENT_NEUTRAL
        }

    /**
     * 解析服务端的「CSV 字符串」列表（`sentiment_targets` / `sentiment_hits`）。
     *
     * 契约给的是 CSV 字符串（如 `BTC,BNB`、`rule:delisting,target:primary`），
     * 空串表示空列表。这里额外兼容 JSON 数组写法：服务端若在后续版本把列改成数组，
     * 客户端不需要跟着发版（`optString` 对数组会返回 `["BTC","BNB"]` 这样的字面量）。
     *
     * 每一段都 trim 且丢弃空段：`"BTC,,BNB "` → `[BTC, BNB]`，不会产生空 tag。
     * 不做大小写归一 —— 币种比对由调用方按忽略大小写处理，命中规则要保持服务端原文。
     */
    fun parseCsvList(raw: String?): List<String> {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return emptyList()
        val parts: List<String> = if (s.startsWith("[")) {
            try {
                val arr = JSONArray(s)
                (0 until arr.length()).map { arr.optString(it, "") }
            } catch (e: Exception) {
                // 单个 `[` 开头的垃圾值：退回 CSV 处理，至少不会整条解析失败
                s.split(',')
            }
        } else {
            s.split(',')
        }
        val out = ArrayList<String>(parts.size)
        for (p in parts) {
            val v = p.trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    /**
     * 解析事件接口根地址（纯函数，便于复用与单测）。
     * 每次调用现读配置；没有中继时返回空串，由调用方给出“未配置中继”的提示。
     */
    fun resolveBase(configured: String): String =
        com.coinsentinel.data.RelayConfig.effectiveBase(configured).trimEnd('/')

    /** 事件接口根地址：`<中继地址>`，不带尾斜杠（路由由各请求自行拼） */
    fun baseUrl(): String = com.coinsentinel.data.RelayConfig.effectiveBase().trimEnd('/')

    /**
     * 拉事件列表（倒序）。
     *
     * @param since 增量起点（毫秒），首次进入页面时为 `EventStore.lastSync()`
     * @param before 翻页游标（上一页的 `nextBefore`）；**与 [since] 互斥**
     * @param source `binance` / `eqn` / `cointelegraph`，多个用逗号分隔
     * @param channel 服务端频道白名单，多个用逗号分隔
     * @param symbol 币种（这里统一大写，服务端按大写匹配）
     *
     * 回调线程：OkHttp 线程，调用方自行 `runOnUiThread`。
     */
    fun fetch(
        since: Long?,
        before: Long?,
        limit: Int = 50,
        source: String? = null,
        channel: String? = null,
        symbol: String? = null,
        cb: (Page?, String?) -> Unit
    ) {
        if (since != null && before != null) {
            // 服务端对「since 与 before 同给」返回 400；本地先拦，省一次往返
            cb(null, "参数互斥")
            return
        }
        val params = ArrayList<Pair<String, String>>(5)
        params.add("limit" to limit.coerceIn(1, MAX_LIST_LIMIT).toString())
        if (since != null && since > 0L) params.add("since" to since.toString())
        if (before != null && before > 0L) params.add("before" to before.toString())
        if (!source.isNullOrBlank()) params.add("source" to source.trim())
        if (!channel.isNullOrBlank()) params.add("channel" to channel.trim())
        if (!symbol.isNullOrBlank()) params.add("symbol" to symbol.trim().uppercase())
        get(PATH_LIST, params) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (page, perr) = parsePageDetailed(body)
                if (page == null) cb(null, perr ?: "返回内容无法解析") else cb(page, null)
            }
        }
    }

    /**
     * 关键词搜索（标题命中优先）。
     *
     * @param q 必填；只有空白会被本地拦下（服务端也会 400）
     * @param from / to 可选时间范围（毫秒），给了就必须 `from <= to`
     *
     * P1 向后兼容补充：在冻结的 `search(q, limit, cb)` 之后追加了 from/to/source/channel，
     * 全部有默认值，既有调用写法不受影响。
     */
    fun search(
        q: String,
        limit: Int = 20,
        from: Long? = null,
        to: Long? = null,
        source: String? = null,
        channel: String? = null,
        cb: (Page?, String?) -> Unit
    ) {
        val kw = q.trim()
        if (kw.isEmpty()) {
            // 服务端对空 q 返回 400；本地拦下能给调用方一个能直接显示的中文原因
            cb(null, "关键词不能为空")
            return
        }
        if (kw.length > MAX_Q_LEN) {
            cb(null, "关键词太长（最多 $MAX_Q_LEN 个字符）")
            return
        }
        if (from != null && to != null && from > to) {
            cb(null, "时间范围不合法")
            return
        }
        val params = ArrayList<Pair<String, String>>(5)
        // q 交给 HttpUrl.Builder 编码：中文/空格/emoji 都能安全落地
        params.add("q" to kw)
        params.add("limit" to limit.coerceIn(1, MAX_SEARCH_LIMIT).toString())
        if (from != null && from > 0L) params.add("from" to from.toString())
        if (to != null && to > 0L) params.add("to" to to.toString())
        if (!source.isNullOrBlank()) params.add("source" to source.trim())
        if (!channel.isNullOrBlank()) params.add("channel" to channel.trim())
        get(PATH_SEARCH, params) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (page, perr) = parsePageDetailed(body)
                if (page == null) cb(null, perr ?: "返回内容无法解析") else cb(page, null)
            }
        }
    }

    /** 拉整体统计（数据源健康度 / 是否 stale）。仅用于状态行，不阻塞列表 */
    fun stats(cb: (Stats?, String?) -> Unit) {
        get(PATH_STATS, emptyList()) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (s, perr) = parseStatsDetailed(body)
                if (s == null) cb(null, perr ?: "返回内容无法解析") else cb(s, null)
            }
        }
    }

    /**
     * 取一条事件的**服务端清洗后正文**（`GET /events/article?id=<eventId>`）。
     *
     * 为什么不直接让 WebView 打开原文：用户网络直连币安是 000 超时，
     * 服务器可达 —— 正文只能由服务端抓完再下发纯文本。
     *
     * 失败语义：
     *  - `id` 为空：本地直接拦（服务端会 400 `bad param: id`）；
     *  - 404 `not found`：事件不存在或已过保留期；
     *  - 400 `host not allowed`：原文域名不在服务端白名单；
     *  - 502：服务端抓取失败（原文站不可达 / 页面结构变化）。
     * 以上都映射成中文原因，调用方据此决定是否降级到 WebView。
     */
    fun article(id: String, cb: (Article?, String?) -> Unit) {
        val eid = id.trim()
        if (eid.isEmpty()) {
            cb(null, "缺少事件 id")
            return
        }
        // 正文抓取用长超时的派生客户端：服务端首次冷抓公告页可能要十几秒
        //（之后才进缓存），默认 10s 读超时会在慢抓时直接断线，用户永远等不到正文
        get(PATH_ARTICLE, listOf("id" to eid), articleHttp) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (a, perr) = parseArticleDetailed(body)
                if (a == null) cb(null, perr ?: "返回内容无法解析") else cb(a, null)
            }
        }
    }

    // ---------------- 解析 ----------------

    /**
     * 解析 `/events`、`/events/search` 的响应。
     *
     * 契约语义（C-EVENT-MODEL@1）：`ok != true` → null；`items` 缺失 → 空表；
     * `next_before` 必须 `isNull` 判断后取值（否则 null 会被 optLong 变成 0）。
     * 纯函数、无 IO，同一 body 反复调用结果相同（T10 的幂等性测试依赖这点）。
     *
     * @VisibleForTesting 生产代码只调 [parsePageDetailed]；这个「只要结果、不要错误原因」
     * 的便捷入口仅被 `EventApiParseTest` / `EventSentimentParseTest` 使用，保留给单测。
     */
    fun parsePage(body: String): Page? = parsePageDetailed(body).first

    /** 同 [parsePage]，但把失败原因一起带出来（调用方要展示「刷新失败：<原因>」） */
    fun parsePageDetailed(body: String): Pair<Page?, String?> = try {
        val o = JSONObject(body)
        if (!o.optBoolean("ok", false)) {
            null to o.optString("error").trim().ifEmpty { "服务端返回失败" }
        } else {
            val arr = o.optJSONArray("items")
            val items = ArrayList<Event>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val syms = ArrayList<String>(2)
                    val sa = e.optJSONArray("symbols")
                    if (sa != null) {
                        for (j in 0 until sa.length()) {
                            // 逐项 optString 后过滤空白：服务端可能给出 "" 或 null 元素
                            val s = sa.optString(j, "").trim()
                            if (s.isNotEmpty()) syms.add(s)
                        }
                    }
                    items.add(
                        Event(
                            id = e.optString("id", ""),
                            source = e.optString("source", ""),
                            channel = e.optString("channel", ""),
                            title = e.optString("title", ""),
                            summary = e.optString("summary", ""),
                            url = e.optString("url", ""),
                            publishedAt = e.optLong("published_at", 0L),
                            symbols = syms,
                            importance = e.optInt("importance", 0),
                            // 情感四列在旧服务端上不存在：缺字段一律落到中性，不能因为
                            // 一次服务端灰度期间少给字段就把整页判成解析失败
                            sentiment = normalizeSentiment(e.optString("sentiment", "")),
                            sentimentScore = e.optInt("sentiment_score", 0)
                                .coerceIn(SCORE_MIN, SCORE_MAX),
                            sentimentTargets = parseCsvList(e.optString("sentiment_targets", "")),
                            sentimentHits = parseCsvList(e.optString("sentiment_hits", ""))
                        )
                    )
                }
            }
            // next_before 可能是 JSON null：optLong 会把它读成 0，必须先用 isNull 区分
            val next = if (o.isNull("next_before")) null else o.optLong("next_before", 0L)
            Page(items, next) to null
        }
    } catch (e: Exception) {
        // 非法 JSON（HTML 错误页、被反代截断的响应）只能返回 null，不能抛到 OkHttp 线程
        null to "返回内容无法解析"
    }

    /**
     * 解析 `/events/stats`。缺 `sources` → 空表；`last_err` 空串归一化为 null
     *
     * @VisibleForTesting 生产代码只调 [parseStatsDetailed]；本入口仅 `EventApiParseTest` 使用。
     */
    fun parseStats(body: String): Stats? = parseStatsDetailed(body).first

    /** 同 [parseStats]，但把失败原因一起带出来 */
    fun parseStatsDetailed(body: String): Pair<Stats?, String?> = try {
        val o = JSONObject(body)
        if (!o.optBoolean("ok", false)) {
            null to o.optString("error").trim().ifEmpty { "服务端返回失败" }
        } else {
            val arr = o.optJSONArray("sources")
            val src = ArrayList<SourceHealth>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    src.add(
                        SourceHealth(
                            source = s.optString("source", ""),
                            count = s.optInt("count", 0),
                            lastOkAt = s.optLong("last_ok_at", 0L),
                            // 服务端成功时写空串（见 C-EVENTS-DB 的 event_meta 约定），
                            // 界面按「有 lastErr」判断异常源，空串必须归一化成 null
                            lastErr = if (s.isNull("last_err")) {
                                null
                            } else {
                                s.optString("last_err", "").trim().ifEmpty { null }
                            }
                        )
                    )
                }
            }
            val total = o.optInt("total", 0)
            Stats(
                total = total,
                oldest = o.optLong("oldest", 0L),
                latest = o.optLong("latest", 0L),
                // stale 缺失时按「0 条即不新鲜」推断，与服务端口径（R2.6）一致
                stale = o.optBoolean("stale", total == 0),
                sources = src
            ) to null
        }
    } catch (e: Exception) {
        null to "返回内容无法解析"
    }

    /**
     * 解析 `/events/article` 的响应。
     *
     * 容错口径（都是实测出现过的形态）：
     *  - `ok != true` → null，错误文案透传（404 `not found` / 400 `bad param: id`）；
     *  - `paragraphs` 缺失或不是数组 → 空列表（调用方据此降级到 WebView）；
     *  - `images` 缺失 → 空列表；字符串写法也兼容（沿用 [parseCsvList]）；
     *  - `fallback` 缺失 / JSON null / 空串 → null（null 才代表「这是真正的全文」；
     *    归一成空串会让「fallback == summary」的判断永远为 false，提示语永远不出现）。
     *
     * 纯函数、无 IO，同一 body 反复解析结果相同。
     *
     * @VisibleForTesting 生产代码只调 [parseArticleDetailed]（阅读器需要失败原因来决定
     * 降级还是重试）；本入口仅 `ArticleTextFormatTest` 使用，保留给单测。
     */
    fun parseArticle(body: String): Article? = parseArticleDetailed(body).first

    /** 同 [parseArticle]，但把失败原因一起带出来（阅读器要决定「降级还是重试」） */
    fun parseArticleDetailed(body: String): Pair<Article?, String?> = try {
        val o = JSONObject(body)
        if (!o.optBoolean("ok", false)) {
            null to o.optString("error").trim().ifEmpty { "服务端返回失败" }
        } else {
            val paragraphs = stringListOf(o, "paragraphs")
            Article(
                id = o.optString("id", ""),
                title = o.optString("title", ""),
                source = o.optString("source", ""),
                url = o.optString("url", ""),
                paragraphs = paragraphs,
                images = stringListOf(o, "images"),
                // JSON null 与空串都归一成 null：只有明确给了 "summary" 才是摘要降级
                fallback = if (o.isNull("fallback")) {
                    null
                } else {
                    o.optString("fallback", "").trim().ifEmpty { null }
                }
            ) to null
        }
    } catch (e: Exception) {
        null to "返回内容无法解析"
    }

    /**
     * JSON 字段 → 字符串列表（`paragraphs` / `images` 共用）。
     *
     * 只接受数组；若服务端某天改成 CSV 字符串，退回 [parseCsvList] 处理。
     * 数组元素逐项 trim 去空 —— 服务端偶尔会给出空白段落，渲染出来就是一整行空白。
     */
    private fun stringListOf(o: JSONObject, key: String): List<String> {
        val arr = o.optJSONArray(key) ?: return parseCsvList(o.optString(key, ""))
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    // ---------------- 新闻分析 API（C-NEWS-API@1） ----------------

    /**
     * 一条新闻（`/news/search`、`/news/push` 的 items[]）。
     *
     * 与 [Event] 的区别：新闻层多了模型判定字段 `importance_label/score` 和
     * `filter_reason/model_version`，`importance` 整数列不再使用（恒为 0）。
     */
    data class NewsItem(
        val id: String,
        val source: String,
        val channel: String,
        val title: String,
        val summary: String,
        val url: String,
        val publishedAt: Long,
        val symbols: List<String>,
        /** high / medium / low；服务端缺失时归一为 low */
        val importanceLabel: String,
        val importanceScore: Double,
        /** bullish / bearish / neutral */
        val sentiment: String,
        /** 非空表示被规则过滤（交易所公告/社交/行情噪音），默认查询仍会返回 */
        val filterReason: String,
        /** roberta-small-v2 / rule-v2 等 */
        val modelVersion: String,
        val publisher: String
    )

    private const val PATH_NEWS_SEARCH = "/news/search"
    private const val PATH_NEWS_PUSH = "/news/push"

    /** 新闻接口 limit 上限（服务端 search 50 / push 100，客户端统一按 100 收敛） */
    private const val MAX_NEWS_LIMIT = 100

    fun normalizeImportance(raw: String?): String =
        when (raw?.trim()?.lowercase(Locale.US)) {
            "high", "medium", "low" -> raw.trim().lowercase(Locale.US)
            else -> "low"
        }

    /**
     * 拉新闻列表（默认包含被规则过滤的新闻）。
     *
     * @param q 关键词；null/空白表示不搜索
     * @param importance `high` / `medium` / `low`，可逗号组合（服务端支持 `high,medium`）
     * @param includeFiltered false 时只看未被规则过滤的新闻
     * @param channel 频道白名单（如 `main,tradfi`）
     * @param before 翻页游标（上一页最后一条 published_at）
     */
    fun fetchNews(
        q: String? = null,
        importance: String? = null,
        includeFiltered: Boolean = true,
        channel: String? = null,
        before: Long? = null,
        limit: Int = 50,
        cb: (List<NewsItem>?, String?) -> Unit
    ) {
        val params = ArrayList<Pair<String, String>>(6)
        params.add("limit" to limit.coerceIn(1, MAX_NEWS_LIMIT).toString())
        if (!q.isNullOrBlank()) {
            val kw = q.trim()
            if (kw.length > MAX_Q_LEN) {
                cb(null, "关键词太长（最多 $MAX_Q_LEN 个字符）")
                return
            }
            params.add("q" to kw)
        }
        if (!importance.isNullOrBlank()) params.add("importance" to importance.trim())
        if (!includeFiltered) params.add("include_filtered" to "0")
        if (!channel.isNullOrBlank()) params.add("channel" to channel.trim())
        if (before != null && before > 0L) params.add("before" to before.toString())
        get(PATH_NEWS_SEARCH, params) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (items, perr) = parseNewsDetailed(body)
                if (items == null) cb(null, perr ?: "返回内容无法解析") else cb(items, null)
            }
        }
    }

    /** 推送候选：服务端等价于 `importance=high,medium&include_filtered=0` */
    fun fetchPush(limit: Int = 50, cb: (List<NewsItem>?, String?) -> Unit) {
        val params = listOf("limit" to limit.coerceIn(1, MAX_NEWS_LIMIT).toString())
        get(PATH_NEWS_PUSH, params) { body, err ->
            if (body == null) {
                cb(null, err ?: "请求失败")
            } else {
                val (items, perr) = parseNewsDetailed(body)
                if (items == null) cb(null, perr ?: "返回内容无法解析") else cb(items, null)
            }
        }
    }

    /** 解析 `/news/search`、`/news/push` 的响应（纯函数，便于单测） */
    fun parseNews(body: String): List<NewsItem>? = parseNewsDetailed(body).first

    fun parseNewsDetailed(body: String): Pair<List<NewsItem>?, String?> = try {
        val o = JSONObject(body)
        if (!o.optBoolean("ok", false)) {
            null to o.optString("error").trim().ifEmpty { "服务端返回失败" }
        } else {
            val arr = o.optJSONArray("items")
            val items = ArrayList<NewsItem>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val syms = ArrayList<String>(2)
                    val sa = e.optJSONArray("symbols")
                    if (sa != null) {
                        for (j in 0 until sa.length()) {
                            val s = sa.optString(j, "").trim()
                            if (s.isNotEmpty()) syms.add(s)
                        }
                    }
                    items.add(
                        NewsItem(
                            id = e.optString("id", ""),
                            source = e.optString("source", ""),
                            channel = e.optString("channel", ""),
                            title = e.optString("title", ""),
                            summary = e.optString("summary", ""),
                            url = e.optString("url", ""),
                            publishedAt = e.optLong("published_at", 0L),
                            symbols = syms,
                            importanceLabel = normalizeImportance(e.optString("importance_label", "")),
                            importanceScore = e.optDouble("importance_score", 0.0),
                            sentiment = normalizeSentiment(e.optString("sentiment", "")),
                            filterReason = e.optString("filter_reason", "").trim(),
                            modelVersion = e.optString("model_version", "").trim(),
                            publisher = e.optString("publisher", "").trim()
                        )
                    )
                }
            }
            items to null
        }
    } catch (e: Exception) {
        null to "返回内容无法解析"
    }

    // ---------------- HTTP ----------------

    /**
     * 发一个 GET 并把 body 或错误文案回调出去（`body != null` 时 [cb] 的第二个参数恒为 null）。
     *
     * 参数用 [HttpUrl.Builder] 拼装，不做任何字符串拼接 —— 这是 `q` 编码正确的唯一保证。
     */
    private fun get(
        path: String,
        params: List<Pair<String, String>>,
        client: okhttp3.OkHttpClient = Http.base,
        cb: (String?, String?) -> Unit
    ) {
        // 传输与错误口径统一走 BaseApi（重构 P2 公共层）；article 仍传长超时 client
        com.coinsentinel.core.BaseApi.get(path, params, client, cb)
    }

    /**
     * HTTP 状态码 → 可读原因。
     *
     * C-EVENT-API@1 的错误映射：400=参数非法、503=事件库缺失、502=查询进程失败。
     * 服务端 body 里已有 `error` 文案（如 `bad param: limit`），拼在中文前缀后面，
     * 既不丢服务端细节，也不用让用户去理解英文错误码。
     */
    private fun httpError(code: Int, body: String): String {
        val detail = try {
            JSONObject(body).optString("error").trim()
        } catch (e: Exception) {
            ""
        }
        return when (code) {
            400 -> if (detail.isEmpty()) "参数错误（400）" else "参数错误：$detail"
            404 -> if (detail.isEmpty()) "原文不存在（404）" else "原文不存在：$detail"
            503 -> if (detail.isEmpty()) "事件库不可用（503）" else "事件库不可用：$detail"
            502 -> if (detail.isEmpty()) "原文抓取失败（502）" else "原文抓取失败：$detail"
            405 -> "接口不支持该请求（405）"
            429 -> "请求过于频繁（429）"
            else -> "HTTP $code"
        }
    }
}