package com.coinsentinel.ui

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface

import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.data.EventStore
import com.coinsentinel.net.EventApi
import com.coinsentinel.net.TranslateApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 事件页：交易所公告 / 上新下架 / 快讯的只读覆盖层（R3.1–R3.8）。
 *
 * 为什么是覆盖层而不是新 tab：事件是「按需看」的信息（判断一条告警是不是公告驱动），
 * 不是每秒都要扫的行情。常驻 tab 会挤掉行情与告警这两个高频入口，
 * 所以照 `DivergencePage` 的范式做成屏高 78% 的对话框。
 *
 * 数据两条腿：
 *  - 先渲染 [EventStore] 的本地缓存（冷启动无网也能看到上次内容，R3.7）；
 *  - 再按 `since = EventStore.lastSync()` 拉增量，写回缓存后**重新查询全量**再渲染。
 *    增量接口只返回新条目，如果直接渲染 `page.items`，列表会从"全部"变成"只有本次新增"，
 *    用户一刷新就丢历史 —— 这就是必须二次查询的原因。
 *
 * 刷新节奏（R3.4/R3.5）：
 *  - 页面开着且亮屏时才请求，每 60 秒一轮；熄屏时**不发请求**（不是发了再丢弃）。
 *  - 亮屏广播到达时立即补一次增量（验收示例要求「亮屏后立即补一次」），
 *    比等下一个 60 秒 tick 更符合用户预期。
 *  - 关闭对话框必须摘掉回调与广播接收器，否则页面关了还在后台打接口。
 *
 * 文案口径：
 *  - 来源名是合规要求，必须显示（binance→币安、eqn→方程式、cointelegraph→Cointelegraph）；
 *    未知来源原样显示，不能因为没映射就隐藏。
 *  - `stats` 失败时写「来源状态未知」而不是显示 0：0 会被读成"该源没事件"，
 *    与实际"没拿到统计"是两件事。
 */
class EventsPage(act: MainActivity) : com.coinsentinel.core.PageController(act) {

    /**
     * 情感判定标的（BTC / BNB）的金色。
     *
     * 取 `@color/gold`（#F0B90B）而不是再写一个色值：界面里「金色」只有一个来源，
     * 换主题时不会出现标题金色、主标的另一色的情况。
     */
    private val C_TARGET by lazy {
        ContextCompat.getColor(act, R.color.gold)
    }

    /** 叠在事件页之上的存档页：销毁时由 [dismiss] 级联关闭 */
    private var archivePage: ArchivePage? = null

    /**
     * Activity 销毁兜底：先摘广播与存档页，再走基类统一清理（alive/消息/弹窗）。
     */
    override fun dismiss() {
        unregisterScreenReceiver()
        archivePage?.dismiss()
        super.dismiss()
    }

    private lateinit var chipRow: LinearLayout
    private lateinit var status: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private val adapter = Adapter()


    private var loading = false

    /**
     * 本次打开是否还需要一次「全量首屏同步」。
     *
     * 服务端的情感判定是后加的：增量同步（since=lastSync）只返回**新事件**，
     * 迁移前已入库的旧行永远停留在默认「中性」。所以每次打开事件页先不带 since
     * 拉最近一批，用服务端权威值覆盖本地判定，之后再走增量。
     */
    private var fullSyncPending = true

    /** 请求序号：手动刷新可能插到自动刷新前面，回来的旧结果必须丢弃 */
    private var seq = 0

    /** 当前频道桶（`all` 或 [bucketOf] 的六个值之一） */
    private var filter = FILTER_ALL

    /** 点击币种 tag 后的精确筛选；null 表示不筛 */
    private var symbol: String? = null

    /**
     * 情感筛选（`bullish` / `bearish` / null）。
     *
     * 与 [filter]（频道桶）是**两个独立维度**，在 [visible] 里叠加：
     * 选「下架」+「利空」看到的是下架里的利空。情感筛选只在内存里做，
     * 不发任何网络请求。
     */
    private var sentFilter: String? = null

    /** 本地缓存全量（最多 [LIMIT] 条），筛选在内存里做，不再打库 */
    private var all: List<EventApi.Event> = emptyList()

    /** 刷新状态（更新于… / 刷新失败…），与 [tail] 分开维护：stats 可能比列表先回来 */
    private var head = HEAD_LOADING

    /** 来源健康度（币安 N / 方程式 M 或 来源状态未知） */
private var tail = ""

    /**
     * 本页面已按频道补拉过的桶。
     *
     * 防止来回切 chip 每次都打一轮服务端（用户点两下就 4 个请求）；
     * 失败后点状态行会重新尝试（`tried.remove`）。
     */
    private val tried = HashSet<String>()

    /** 按频道补拉是否在途。在途时 60 秒 tick 跳过本轮，避免请求叠加 */
    private var channelLoading = false

    /** 补拉序号：切 chip 时自增，旧请求回来后直接丢弃 */
    private var loadSeq = 0

    /** 补拉开始前的状态行文案，取消或结束后据此恢复 */
    private var preLoadHead = HEAD_LOADING

    private var receiver: BroadcastReceiver? = null

    /** 自动刷新：页面开着才跑，关掉就摘掉回调，不留后台任务 */
    private val tick = object : Runnable {
        override fun run() {
            if (!alive) return
            // R3.5：熄屏不发请求。判断放在发请求之前，而不是先发再丢弃
            // 按频道补拉在途时也跳过：两轮请求叠加没有意义，还会把状态行文案打架
            if (isInteractive() && !loading && !channelLoading) refresh()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    /** 亮屏立即补一次增量，满足「熄屏 5 分钟再亮屏，亮屏后立即补一次」 */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || intent.action != Intent.ACTION_SCREEN_ON) return
            if (!alive) return
            if (!loading) refresh()
            // 重排 tick 起点：刚刷过，没必要 1 秒后又来一轮
            ui.removeCallbacks(tick)
            ui.postDelayed(tick, REFRESH_MS)
        }
    }

    override fun show() {
        // 每次打开都是新实例；显式复位是为了以后改成复用实例时不踩 alive=false 的坑
        alive = true
        loading = false
        seq = 0
        filter = FILTER_ALL
        symbol = null
        sentFilter = null
        all = emptyList()
        head = HEAD_LOADING
        tail = ""
        tried.clear()
        channelLoading = false
        loadSeq = 0
        fullSyncPending = true
        preLoadHead = HEAD_LOADING
        ui.removeCallbacksAndMessages(null)

        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(4))
        }

        col.addView(TextView(act).apply {
            text = "📰 事件"
            setTextColor(cGold)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })

        // 副标题行：左侧说明文字，右侧「ⓘ 说明」「⟳ 刷新」两个显式入口
        //（状态行点击刷新保留，但一行灰色小字很难被发现是按钮）
        val subRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        subRow.addView(TextView(act).apply {
            text = "币安公告 · 方程式新闻 · Cointelegraph｜亮屏每 60 秒增量刷新"
            setTextColor(cFaint)
            textSize = 10f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(actionLink("ⓘ 说明") { showHelp() })
        subRow.addView(actionLink("⟳ 刷新") {
            if (loading || channelLoading) return@actionLink
            head = "刷新中…"
            paintStatus()
            refresh()
        })
        col.addView(subRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        chipRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(9), 0, 0)
        }
        // 8 个 chip（6 个频道桶 + 利好/利空）在窄屏上等分会挤到换行，
        // 改成横向滚动：每个 chip 按内容宽度，右侧放不下的滑出来即可。
        val chipScroll = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipRow, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        col.addView(chipScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        status = TextView(act).apply {
            setTextColor(cDim)
            textSize = 10.5f
            maxLines = 3
            setPadding(0, dp(7), 0, dp(3))
            text = head
            // 与情绪页一致：点状态行手动刷新一次；
            // 若当前桶本地为空且有频道映射，则改为重试补拉（加载失败后的恢复入口）
            setOnClickListener {
                if (loading || channelLoading) return@setOnClickListener
                // 情感筛选造成的「空」不该触发按频道补拉：那不是本地窗口缺频道，
                // 而是这批频道里没有对应情感的条目；补拉也改变不了结果
                if (sentFilter == null && visible().isEmpty() && channelsFor(filter) != null) {
                    tried.remove(filter)
                    maybeFetchChannels(filter)
                } else {
                    refresh()
                }
            }
        }
        col.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val listWrap = FrameLayout(act)
        empty = TextView(act).apply {
            text = ""
            setTextColor(cFaint)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
        }
        list = RecyclerView(act).apply {
            layoutManager = LinearLayoutManager(act)
            adapter = this@EventsPage.adapter
            // 关掉列表项动画：每 60 秒整表刷新一次，默认动画会让列表闪一下
            itemAnimator = null
            setHasFixedSize(true)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(8))
        }
        listWrap.addView(list, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        listWrap.addView(empty, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        col.addView(listWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        buildChips()

        // 内容区占屏高 78%：留出对话框按钮，与情绪页同一口径
        val h = (act.resources.displayMetrics.heightPixels * 0.78).toInt()
        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        val dlg = AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            // 底部左侧入口：存档页叠在事件页之上，关掉存档页还回到这里
            .setNeutralButton(ARCHIVE_BTN, null)
            .create()
            .apply {
                setOnDismissListener {
                    // 顺序有讲究：先置 alive=false，再清消息，最后摘广播
                    alive = false
                    ui.removeCallbacksAndMessages(null)
                    unregisterScreenReceiver()
                }
            }
        dialog = dlg
        // AlertDialog 的按钮点击默认会 dismiss 当前对话框；在 show 之后重绑点击，
        // 让入口只打开存档页（否则点完事件页就关了，关掉存档页直接落回行情页）
        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                try {
                    archivePage = ArchivePage(act).apply { show() }
                } catch (e: Exception) {
                    Log.w(TAG, "open archive failed", e)
                }
            }
        }
        dlg.show()
        // 入口文案带条数（取不到就保持「📦 本地存档」）：只读一次，不参与 60s 轮询
        EventStore.archiveStats { st ->
            ui.post {
                if (!alive || st.count <= 0) return@post
                try {
                    dlg.getButton(DialogInterface.BUTTON_NEUTRAL)?.text =
                        "$ARCHIVE_BTN ${ArchivePage.fmtCount(st.count)}"
                } catch (e: Exception) {
                    Log.w(TAG, "update archive button failed", e)
                }
            }
        }

        registerScreenReceiver()
        loadCache()
        refresh()
        ui.postDelayed(tick, REFRESH_MS)
    }

    // ---------------- 数据 ----------------

    /** 先把本地缓存画出来，冷启动无网时这是唯一可看的内容（R3.7） */
    private fun loadCache() {
        EventStore.query(null, null, LIMIT) { cached ->
            ui.post {
                if (!alive) return@post
                all = cached
                // 只有首轮状态才改成「本地缓存…」；网络已经回来时不能把「更新于」盖掉
                if (head == HEAD_LOADING && cached.isNotEmpty()) {
                    head = "本地缓存 ${cached.size} 条 · 正在同步…"
                }
                paintStatus()
                render()
            }
        }
    }

    /**
     * 拉一次增量并写回缓存。
     *
     * 失败时**不**清空列表：上一次的结果比空白有用（R3.6），状态行标明是旧数据即可。
     */
    private fun refresh() {
        if (!alive || loading) return
        loading = true
        val my = ++seq
        val since = if (fullSyncPending) null else EventStore.lastSync().takeIf { it > 0L }

        // before 在 T4 的实现里没有默认值（`fetch(since, before, limit, …)`），
        // 增量刷新只给 since，翻页游标显式传 null
        EventApi.fetch(since = since, before = null, limit = FETCH_LIMIT) { page, err ->
            if (my != seq) return@fetch
            if (page == null) {
                ui.post {
                    if (!alive || my != seq) return@post
                    loading = false
                    fail(err ?: "未知错误")
                }
                return@fetch
            }
            // upsert 回调在 EventStore 的单线程上；紧随其后的 query 在同一队列里 FIFO 执行，
            // 拿到的就是写入之后的全量结果。这里不能直接渲染 page.items（增量只有新条目）
            EventStore.upsert(page.items) { _ ->
                // 游标在写库之后才推进：磁盘写失败时 lastSync 不动，下一轮增量会重拉这批，
                // 否则「已推进但没写上」会让这批事件永远缺在本地
                val at = System.currentTimeMillis()
                EventStore.setLastSync(at)
                fullSyncPending = false
                EventStore.query(null, null, LIMIT) { fresh ->
                    ui.post {
                        if (!alive || my != seq) return@post
                        loading = false
                        // 三重兜底，避免「刷新反而把列表清空」：
                        //  1) 库查询有结果 → 与内存里补拉过的条目合并（查询窗口可能漏掉更早的 listing）；
                        //  2) 库不可用/写入失败但服务端这页有数据 → 直接渲染这一页；
                        //  3) 两边都空但内存里还有旧列表 → 保留旧列表（R3.6：旧数据比空白有用）
                        val shown = when {
                            fresh.isNotEmpty() -> mergeForDisplay(fresh)
                            page.items.isNotEmpty() -> mergeLocal(page.items)
                            all.isNotEmpty() -> all
                            else -> fresh
                        }
                        all = shown
                        head = "更新于 ${fmtClock(at)} · ${shown.size} 条"
                        paintStatus()
                        render()
                    }
                }
            }
        }

        // 来源健康度只用于状态行。失败时写「来源状态未知」，不显示 0（0 会被读成"该源没事件"）
        EventApi.stats { st, _ ->
            ui.post {
                if (!alive) return@post
                tail = if (st == null) SOURCE_UNKNOWN else healthText(st)
                paintStatus()
            }
        }
    }

    private fun fail(err: String) {
        head = "刷新失败：$err（下面是上一次的结果）"
        val last = EventStore.lastSync()
        // 文案用 HH:mm（不带秒）：这里回答的是「数据有多旧」，精确到秒反而更难读
        if (last > 0L) head += " · 缓存于 ${fmtHm.format(Date(last))}"
        paintStatus()
        render()
    }

    /** stats 里的来源计数：按已知源逐个列出，缺哪项就不写哪项 */
    private fun healthText(st: EventApi.Stats): String {
        fun find(name: String) = st.sources.firstOrNull { it.source.equals(name, true) }
        val parts = ArrayList<String>(3)
        find("binance")?.let { parts.add("币安 ${it.count}") }
        find("eqn")?.let { parts.add("方程式 ${it.count}") }
        find("cointelegraph")?.let { parts.add("CT ${it.count}") }
        // 一个源都没上报 → 等同于拿不到统计，不能显示 0
        return if (parts.isEmpty()) SOURCE_UNKNOWN else parts.joinToString(" / ")
    }

    private fun paintStatus() {
        if (!::status.isInitialized) return
        val sb = StringBuilder(head)
        if (tail.isNotEmpty()) sb.append(" · ").append(tail)
        sentFilter?.let { sb.append(" · 筛").append(sentimentBucketLabel(it)) }
        symbol?.let { sb.append(" · 筛选 ").append(it) }
        status.text = sb.toString()
        // 失败状态用红色：状态行同时承载「更新于」与「刷新失败」两种语义，
        // 只靠文字区别在扫读时容易漏掉（旧数据仍显示，用户会以为已经更新过）
        status.setTextColor(if (head.startsWith("刷新失败")) cRed else cDim)
    }


    /** 名词解释：频道、情感评分、「原文 ›」与「译」分别是什么 */
    private fun showHelp() {
        Glossary.show(act, "📰 事件页说明", listOf(
            "上新 / 下架" to "交易所公告里的币种上线与下架。币安公告是最权威的一手来源；方程式（eqn）是第三方快讯聚合，上新消息也会进这个桶。",
            "新闻 / 快讯 / 韩国" to "新闻：公告类（维护、API、活动、空投等）；快讯：行情异动与第三方快讯（价格异动、持仓异动等高频条目）；韩国：韩国交易所相关动态。",
            "利好 / 利空（+N / −N）" to "服务端词典对标题的自动情绪判定，范围 −3 到 +3，绝对值越大语气越强。前缀 BTC· / BNB· 表示判定落在哪个主流币上。这是机器粗判，只用于快速扫读，不构成投资建议。",
            "原文 ›" to "点开应用内阅读器。正文由中继服务器抓取清洗后下发（手机直连币安/CT 不通），默认显示英文原文，点右上角「译」可切换中英对照。",
            "译（标题下方灰字）" to "英文标题的机器翻译，自动加载，仅供快速理解；正式信息以英文原文为准。",
            "本地存档" to "过期事件会自动搬进本地存档（底部左侧入口），事件页只保留最近约 30 天。"
        ), footer = "刷新机制：页面开着且亮屏时每 60 秒自动增量刷新；点「⟳ 刷新」或状态行可立即手动刷新。")
    }

    // ---------------- 渲染 ----------------

    private fun visible(): List<EventApi.Event> {
        val b = filter
        val s = symbol
        val sent = sentFilter
        if (b == FILTER_ALL && s == null && sent == null) return all
        val out = ArrayList<EventApi.Event>(all.size)
        for (e in all) {
            if (b != FILTER_ALL && bucketOf(e.channel, e.importance) != b) continue
            // 情感维度与频道桶叠加：两个条件同时成立才留下（不会互相覆盖）
            if (sent != null && EventApi.normalizeSentiment(e.sentiment) != sent) continue
            if (s != null && e.symbols.none { it.equals(s, ignoreCase = true) }) continue
            out.add(e)
        }
        return out
    }

    private fun render() {
        val vis = visible()
        adapter.submit(vis)
        if (vis.isEmpty()) {
            empty.visibility = View.VISIBLE
            list.visibility = View.GONE
            empty.text = when {
                all.isEmpty() && !EventStore.ready() ->
                    "本地缓存不可用：暂无事件（网络恢复后会自动同步）"
                all.isEmpty() ->
                    "暂无事件\n首次同步完成后才有内容；也可点状态行立即刷新"
                else ->
                    "当前筛选下没有事件\n点「全部」或再点一次币种标签可清除"
            }
        } else {
            empty.visibility = View.GONE
            list.visibility = View.VISIBLE
        }
    }

    private fun buildChips() {
        chipRow.removeAllViews()
        val sentKey = sentimentKey(sentFilter)
        for ((key, label) in CHIPS) {
            // 两个维度各自高亮：频道桶看 [filter]，情感看 [sentFilter]
            val on = if (isSentimentKey(key)) key == sentKey else key == filter
            val tv = TextView(act).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(if (on) cGold else cDim)
                setTypeface(typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(8), dp(5), dp(8), dp(5))
                // 与行情页 addChip 同一套资源：选中 bg_chip、未选 bg_input
                background = ContextCompat.getDrawable(
                    act, if (on) R.drawable.bg_chip else R.drawable.bg_input
                )
                setOnClickListener {
                    if (!isSentimentKey(key) && filter == key) return@setOnClickListener
                    onChip(key)
                }
            }
            // 横向滚动里按内容宽度排：8 个 chip 等分会把「📈 利好」挤成两行
            chipRow.addView(tv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
    }

    /** 切换频道桶或情感筛选：先渲染本地结果，频道桶在本地为空时再向服务端补拉 */
    private fun onChip(key: String) {
        if (isSentimentKey(key)) {
            // 情感筛选只动内存：不切频道、不补拉、不动 refresh 节流
            val target = sentimentOfKey(key) ?: return
            sentFilter = if (sentFilter == target) null else target
            buildChips()
            if (::list.isInitialized) list.scrollToPosition(0)
            render()
            paintStatus()
            return
        }
        // 上一次补拉还没回来就切走了：作废序号并复位在途标记，
        // 否则 tick 会一直跳过刷新（channelLoading 卡住）
        cancelChannelLoad()
        filter = key
        buildChips()
        if (::list.isInitialized) list.scrollToPosition(0)
        render()
        paintStatus()
        maybeFetchChannels(key)
    }

    /**
     * 事件页只缓存最近 [LIMIT] 条，而 `pricechange` 这类高频频道（约 46 条/天）
     * 会把更早的 `listing` 挤出本地窗口 —— 切到「上新」就会是空的。
     * 补救办法：本地为空且该桶有明确频道映射时，按频道向服务端取一次。
     *
     * 不并发：两个频道串行拉（先 listing，仍为空再 binance），失败即停并保留本地结果。
     */
    private fun maybeFetchChannels(key: String) {
        if (key != filter) return
        val channels = channelsFor(key) ?: return
        if (visible().isNotEmpty()) return
        // 本页面已经为这个桶拉过：来回切 chip 不应反复打服务端
        if (tried.contains(key)) return
        tried.add(key)
        startChannelLoad(key, channels)
    }

    /**
     * 频道桶 → 需要补拉的服务端频道（null 表示本地已有、不必拉）。
     *
     * `listing` 要两个频道：币安公告的 `channel=listing` 是上新主源，
     * 而方程式把上新也写在 `binance` 频道里（靠 `importance>=1` 区分），
     * 所以第一个请求为空时补第二个。
     */
    private fun channelsFor(bucket: String): List<String>? = when (bucket) {
        "listing" -> listOf("listing", "binance")
        "delisting" -> listOf("delisting")
        "korea" -> listOf("korea")
        "news" -> listOf("news")
        // 「快讯」与「全部」不额外拉：flash 由 pricechange/main/tier* 等高频频道构成，
        // 本地 2000 条窗口里一定已经有
        else -> null
    }

    private fun startChannelLoad(key: String, channels: List<String>) {
        val my = ++loadSeq
        channelLoading = true
        preLoadHead = if (head.startsWith(LOADING_PREFIX)) HEAD_LOADING else head
        head = "$LOADING_PREFIX『${bucketLabel(key)}』…"
        paintStatus()
        requestChannels(my, key, channels, 0)
    }

    /** 切 chip 时作废旧补拉：序号自增让回调丢弃，并复位在途标记与状态行 */
    private fun cancelChannelLoad() {
        if (!channelLoading) return
        loadSeq++
        channelLoading = false
        if (head.startsWith(LOADING_PREFIX)) head = preLoadHead
        paintStatus()
    }

    /**
     * 串行按频道补拉第 [index] 个频道。
     *
     * 参数固定 `since = null`：这里是「按频道补齐本地窗口」，不是增量同步。
     * 若带上 lastSync，服务端只会返回最近更新过的条目，较旧的 listing 依然拿不到。
     */
    private fun requestChannels(my: Int, key: String, channels: List<String>, index: Int) {
        if (index >= channels.size) {
            finishChannelLoad(my, key, null)
            return
        }
        val ch = channels[index]
        EventApi.fetch(
            since = null,
            before = null,
            limit = CHANNEL_FETCH_LIMIT,
            channel = ch
        ) { page, err ->
            if (page == null) {
                ui.post {
                    if (!alive || my != loadSeq) return@post
                    // 失败就停：本地结果照常显示，不再打第二个频道（同源故障大概率连坐）
                    finishChannelLoad(my, key, err ?: "未知错误")
                }
                return@fetch
            }
            // 写库是为了冷启动后不再为空（R3.7）；内存也合并一份，避免受 200 条窗口限制
            EventStore.upsert(page.items) { _ ->
                ui.post {
                    if (!alive || my != loadSeq) return@post
                    mergeLocal(page.items)
                    render()
                    val hit = if (filter == key) visible().size else 0
                    if (hit > 0 || index == channels.size - 1) {
                        finishChannelLoad(my, key, null)
                    } else {
                        requestChannels(my, key, channels, index + 1)
                    }
                }
            }
        }
    }

    private fun finishChannelLoad(my: Int, key: String, err: String?) {
        if (my != loadSeq) return
        channelLoading = false
        val hit = if (filter == key) visible().size else 0
        head = when {
            err != null -> "加载失败：$err（下面是本地结果）"
            hit > 0 -> "『${bucketLabel(key)}』已从服务端补全 · $hit 条"
            else -> "『${bucketLabel(key)}』服务端暂无事件"
        }
        paintStatus()
    }

    /** 把服务端条目并进内存列表（按 id 去重、时间倒序），不受 [LIMIT] 窗口影响 */
    private fun mergeLocal(items: List<EventApi.Event>): List<EventApi.Event> {
        if (items.isEmpty()) return all
        val map = LinkedHashMap<String, EventApi.Event>(all.size + items.size)
        for (e in all) if (e.id.isNotEmpty()) map[e.id] = e
        for (e in items) if (e.id.isNotEmpty()) map[e.id] = e
        all = map.values.sortedByDescending { it.publishedAt }.take(MEMORY_LIMIT)
        return all
    }

    /**
     * 常规刷新用：以库查询结果为准（服务端是权威，同 id 用新版本），
     * 但保留内存里那些「这次查询窗口没覆盖到」的条目 —— 否则 60 秒后
     * 按频道补拉来的 listing 会被 [LIMIT] 窗口挤出、筛选又变空。
     */
    private fun mergeForDisplay(fresh: List<EventApi.Event>): List<EventApi.Event> {
        if (all.isEmpty()) return fresh
        val map = LinkedHashMap<String, EventApi.Event>(fresh.size + all.size)
        for (e in fresh) if (e.id.isNotEmpty()) map[e.id] = e
        for (e in all) if (e.id.isNotEmpty() && !map.containsKey(e.id)) map[e.id] = e
        return map.values.sortedByDescending { it.publishedAt }.take(MEMORY_LIMIT)
    }

    /** 点币种 tag：切成只筛该币种；再点一次同一 tag 取消筛选 */
    private fun toggleSymbol(raw: String) {
        val v = raw.trim().uppercase(Locale.US)
        if (v.isEmpty()) return
        symbol = if (symbol == v) null else v
        if (::list.isInitialized) list.scrollToPosition(0)
        render()
        paintStatus()
    }


    // ---------------- 列表 ----------------

    private inner class Adapter : RecyclerView.Adapter<RowVH>() {
        private var items: List<EventApi.Event> = emptyList()

        fun submit(v: List<EventApi.Event>) {
            items = v
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setBackgroundResource(R.drawable.bg_card)
                // RecyclerView 对没有 LayoutParams 的 itemView 用 WRAP_CONTENT，
                // 整行只有内容那么宽，背景卡片会缩成一条。必须显式 MATCH_PARENT。
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val top = TextView(parent.context).apply {
                setTextColor(cText)
                textSize = 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            // 英文标题的机翻译文：只比标题小半号、颜色压暗，扫读时能瞟到但不抢标题
            val trans = TextView(parent.context).apply {
                setTextColor(cFaint)
                textSize = 11f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
                visibility = View.GONE
            }
            val meta = TextView(parent.context).apply {
                setTextColor(cDim)
                textSize = 10.5f
                maxLines = 3
                setPadding(0, dp(3), 0, 0)
                // 币种与「原文 ›」都是 ClickableSpan 链接
                movementMethod = LinkMovementMethod.getInstance()
                highlightColor = Color.TRANSPARENT
            }
            card.addView(top, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            card.addView(trans, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            card.addView(meta, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            return RowVH(card, top, trans, meta)
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val e = items[position]
            holder.top.text = "${timeText(e.publishedAt)} · " +
                e.title.trim().ifEmpty { "（无标题）" }
            bindTranslation(holder, e)
            holder.meta.text = metaLine(e)
        }

        /**
         * 英文标题的译文行：缓存命中直接显示；未命中触发翻译，
         * 完成后按事件 id 找回当前位置局部刷新（滚动后位置可能已变，
         * 不能闭包捕获 bind 时的 position）。
         */
        private fun bindTranslation(holder: RowVH, e: EventApi.Event) {
            if (!TranslateApi.isLikelyEnglish(e.title)) {
                holder.trans.visibility = View.GONE
                return
            }
            val hit = TranslateApi.cached(e.title)
            if (hit != null) {
                holder.trans.text = hit
                holder.trans.visibility = View.VISIBLE
                return
            }
            holder.trans.visibility = View.GONE
            TranslateApi.translate(e.title) { t ->
                if (!alive || t.isNullOrEmpty()) return@translate
                val pos = items.indexOfFirst { it.id == e.id && it.id.isNotEmpty() }
                if (pos >= 0) notifyItemChanged(pos)
            }
        }
    }

    private class RowVH(
        view: View,
        val top: TextView,
        val trans: TextView,
        val meta: TextView
    ) : RecyclerView.ViewHolder(view)

    /**
     * 第二行：`来源名 · 频道中文名 · 币种   利好 +2`（末尾 `原文 ›`）。
     *
     * 用 SpannableStringBuilder 而不是拼字符串再 setOnClickListener：
     * 一行里既有币种筛选又有原文跳转，两个点击目标必须各自独立。
     *
     * 情感标签追加在币种之后：
     *  - 绿色 `利好 +2` / 红色 `利空 -3` / 灰色 `中性`；
     *  - `sentiment_targets` 含 BTC / BNB 时，前缀加 `BTC·` / `BNB·`（两者都有则
     *    `BTC·BNB·`），同时把该币种 tag 本身改成金色加粗 —— 用户一眼能看出
     *    服务端把这条事件归到了哪个主流币，而不用去读摘要。
     */
    private fun metaLine(e: EventApi.Event): CharSequence {
        val sb = SpannableStringBuilder()
        val src = sourceName(e.source)
        val s0 = sb.length
        sb.append(src)
        // 币安公告是最权威的来源，给金色；其它来源保持灰色，避免整行都"高亮"
        sb.setSpan(
            ForegroundColorSpan(if (e.source.equals("binance", true)) cGold else cDim),
            s0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(" · ").append(channelLabel(e.channel, e.title))
        for (s in e.symbols.take(MAX_TAGS)) {
            sb.append(" · ")
            val st = sb.length
            sb.append(s)
            val primary = isPrimaryTarget(s, e.sentimentTargets)
            sb.setSpan(
                linkSpan(if (primary) C_TARGET else cBlue) { toggleSymbol(s) },
                st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (primary) {
                // 判定标的加粗：只靠颜色在暗色主题里的区分度不够
                sb.setSpan(
                    StyleSpan(Typeface.BOLD), st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        if (e.symbols.size > MAX_TAGS) sb.append("…")
        // 情感标签：与币种之间空 3 个空格，避免和「· BTC」连成一片
        sb.append("   ")
        val stSent = sb.length
        sb.append(sentimentLabel(e.sentiment, e.sentimentScore, e.sentimentTargets))
        sb.setSpan(
            ForegroundColorSpan(sentimentColor(e.sentiment)),
            stSent, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        // url 为空的行不展示「原文」：显示了却点不开，比没有更糟（R3 行为规定 6）
        if (e.url.isNotBlank()) {
            sb.append("   ")
            val st = sb.length
            sb.append("原文 ›")
            // 应用内阅读器：白名单域名在 WebView 里看，其它域名由阅读器转交浏览器
            sb.setSpan(
                linkSpan(cGold) {
                    // 传 eventId：阅读器优先取服务端清洗后的正文（手机直连币安不通）
                    ArticleViewerPage.open(
                        act, e.url, e.title, sourceName(e.source), e.summary, e.id
                    )
                },
                st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return sb
    }

    private fun linkSpan(color: Int, onClick: () -> Unit): ClickableSpan =
        object : ClickableSpan() {
            override fun onClick(widget: View) {
                onClick()
            }

            override fun updateDrawState(ds: TextPaint) {
                ds.color = color
                // 下划线会让本来就密的元信息行更乱
                ds.isUnderlineText = false
            }
        }

    // ---------------- 电源 / 生命周期 ----------------

    private fun isInteractive(): Boolean = try {
        (act.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    } catch (e: Exception) {
        // 拿不到电源状态时按亮屏处理：宁可多刷一次，也不要页面永远停在旧数据
        true
    }

    private fun registerScreenReceiver() {
        try {
            act.registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
            receiver = screenOn
        } catch (e: Exception) {
            // 注册失败只损失"亮屏立即补刷"，60 秒 tick 仍在，不影响主功能
            Log.w(TAG, "register screen-on failed", e)
        }
    }

    private fun unregisterScreenReceiver() {
        val r = receiver ?: return
        receiver = null
        try {
            act.unregisterReceiver(r)
        } catch (e: Exception) {
            Log.w(TAG, "unregister screen-on failed", e)
        }
    }

    // ---------------- 格式化 ----------------

    /** 今天的只写 HH:mm（列表里出现日期会挤占标题宽度），跨天的补 MM-dd */
    private fun timeText(at: Long): String {
        if (at <= 0L) return "--:--"
        val t = Date(at)
        return if (fmtDay.format(t) == fmtDay.format(Date())) {
            fmtHm.format(t)
        } else {
            fmtMdHm.format(t)
        }
    }

    private fun fmtClock(at: Long): String = fmtHms.format(Date(at))

    companion object {

        private const val TAG = "EventsPage"

        /** 页面开着且亮屏时的刷新间隔（R3.4） */
        const val REFRESH_MS = 60_000L

        /**
         * 本地取数上限 = EventStore 保留期内的行数上限（trim 上限 2000）。
         *
         * 为什么不是 200：`pricechange` 每天约 46 条，200 条只覆盖 4 天左右，
         * 而 `listing` 条目可能更早 —— 窗口太小会让「上新」在本地直接查不到。
         * 只读 2000 行 SQLite 是毫秒级，RecyclerView 也只绑定可见行。
         */
        const val LIMIT = 2000

        /**
         * 内存列表上限（库里 [LIMIT] + 按频道补拉的条目）。
         *
         * 只用于防止长时间开着页面时无限增长；4000 是保留期行数的两倍，
         * 正常使用时（30 天 × 每天几百条）够用。
         */
        const val MEMORY_LIMIT = 4000

        /** 增量拉取条数 */
        const val FETCH_LIMIT = 50

        /**
         * 按频道补拉的条数：用服务端上限 100。
         *
         * 只取 50 会把窗口更短的频道（如 `listing` 11 条、`delisting` 5 条）漏掉后半段；
         * 100 是 C-EVENT-API@1 列表接口的上限，再大服务端也会 400。
         */
        const val CHANNEL_FETCH_LIMIT = 100

        const val FILTER_ALL = "all"

        /**
         * 情感筛选 chip 的键。
         *
         * 与频道桶的键放在同一组 chip 里，但它们是**两个维度**：
         * 频道桶改 [filter]，情感改 `sentFilter`，在内存过滤时叠加。
         * 「中性」不单独给 chip：中性的信息价值最低，用「全部」看即可。
         */
        const val FILTER_SENT_BULL = "sent_bullish"
        const val FILTER_SENT_BEAR = "sent_bearish"

        /** 一条事件最多展示 3 个币种 tag，再多就挤爆一行 */
        private const val MAX_TAGS = 3

        private const val HEAD_LOADING = "加载中…"

        /** 按频道补拉期间的状态行前缀（取消/结束时据此判断能否恢复旧文案） */
        private const val LOADING_PREFIX = "正在加载"

        private const val SOURCE_UNKNOWN = "来源状态未知"

        /** 底部左侧入口文案；条数取到后追加为「📦 本地存档 12,345」 */
        private const val ARCHIVE_BTN = "📦 本地存档"

        /** chip 键与文案：前 6 个是 [bucketOf] 的频道桶，后 2 个是情感维度 */
        private val CHIPS = listOf(
            FILTER_ALL to "全部",
            "listing" to "上新",
            "delisting" to "下架",
            "news" to "新闻",
            "flash" to "快讯",
            "korea" to "韩国",
            FILTER_SENT_BULL to "📈 利好",
            FILTER_SENT_BEAR to "📉 利空"
        )

        private val fmtHm = SimpleDateFormat("HH:mm", Locale.US)
        private val fmtHms = SimpleDateFormat("HH:mm:ss", Locale.US)
        private val fmtMdHm = SimpleDateFormat("MM-dd HH:mm", Locale.US)
        private val fmtDay = SimpleDateFormat("yyyyMMdd", Locale.US)

        /** 合规要求：来源必须署名（未知来源原样显示，不能隐藏） */
        fun sourceName(source: String): String {
            val s = source.trim()
            return when (s.lowercase(Locale.US)) {
                "binance" -> "币安"
                "eqn" -> "方程式"
                "cointelegraph" -> "Cointelegraph"
                else -> s.ifEmpty { "未知来源" }
            }
        }

        /**
         * 服务端频道 → 列表第二行展示用的中文名。
         *
         * 按**原始 channel** 映射，不再先落桶：桶会把 `tier2` / `pricechange` / `main`
         * 统一压成「快讯」，只能描述筛选口径，不能说明条目本身是什么。
         * 实测里方程式条目几乎全显示「快讯」，用户分不清是上新还是异动。
         *
         * 兜底「快讯」而不是「其它」：第三方 RSS 的主频道（`main`）就是快讯类，
         * 未知频道按它处理比「其它」更接近事实。
         */
        fun channelLabel(channel: String, title: String = ""): String =
            when (channel.trim().lowercase(Locale.US)) {
                "listing" -> "上新"
                "delisting" -> "下架"
                "news" -> "新闻"
                "maintenance" -> "维护"
                "api" -> "API"
                "activity" -> "活动"
                "airdrop" -> "空投"
                "binance" -> "币安公告"
                "korea" -> "韩所"
                // 方程式这几个频道同时承载上新与下架，不能一律写「上新」：
                // 实测「下架 CADUSDT 永续合约」曾被标成「上新」。
                "tier2", "tier3", "alpha" -> when {
                    Regex("下架|退市|停止交易|delist", RegexOption.IGNORE_CASE)
                        .containsMatchIn(title) -> "下架"
                    Regex("上线|上架|新增|listing|launch|will\\s+list", RegexOption.IGNORE_CASE)
                        .containsMatchIn(title) -> "上新"
                    else -> "公告"
                }
                "pricechange", "oi", "major" -> "异动"
                "main" -> "快讯"
                else -> "快讯"
            }

        /** 频道桶的中文名（chip 与状态行用，与 [CHIPS] 文案一致） */
        fun bucketLabel(bucket: String): String = when (bucket) {
            FILTER_ALL -> "全部"
            "listing" -> "上新"
            "delisting" -> "下架"
            "news" -> "新闻"
            "flash" -> "快讯"
            "korea" -> "韩国"
            else -> "其它"
        }

        // ---------------- 情感展示（纯函数，EventsPage / ArchivePage 共用） ----------------

        /** 利好绿 #34C759 */
        private val C_BULLISH = 0xFF34C759.toInt()

        /** 利空红 #FF3B30 */
        private val C_BEARISH = 0xFFFF3B30.toInt()

        /** 中性灰 #8E8E93 */
        private val C_NEUTRAL = 0xFF8E8E93.toInt()

        /**
         * 情感 → 标签颜色。
         *
         * 返回**纯 Int 常量**而不是 `Color.parseColor(...)`：JVM 单测里 android.jar
         * 是桩实现（`returnDefaultValues=true` 返回 0），用 Color 解析会让所有颜色
         * 断言都变成 0 而失去意义。
         */
        fun sentimentColor(sentiment: String): Int =
            when (EventApi.normalizeSentiment(sentiment)) {
                EventApi.SENTIMENT_BULLISH -> C_BULLISH
                EventApi.SENTIMENT_BEARISH -> C_BEARISH
                else -> C_NEUTRAL
            }

        /**
         * 情感标签文案（纯函数）。
         *
         * 格式与验收口径一致：
         *  - `利好 +2` / `利空 -3`（分数取绝对值再拼符号，服务端给 bullish 配负分
         *    这种脏数据也不会出现「利好 -2」）；
         *  - `中性` 不带分数（0 分没有信息量，写出来只会加宽第二行）；
         *  - `sentiment_targets` 含 BTC / BNB 时前缀 `BTC·` / `BNB·` / `BTC·BNB·`。
         */
        fun sentimentLabel(sentiment: String, score: Int, targets: List<String>): String {
            val s = EventApi.normalizeSentiment(sentiment)
            val prefix = sentimentTargetPrefix(targets)
            val n = score.coerceIn(EventApi.SCORE_MIN, EventApi.SCORE_MAX)
            return when (s) {
                EventApi.SENTIMENT_BULLISH -> prefix + "利好" + scoreSuffix(n, bullish = true)
                EventApi.SENTIMENT_BEARISH -> prefix + "利空" + scoreSuffix(n, bullish = false)
                else -> prefix + "中性"
            }
        }

        /** `score=0` 不显示分数；符号由情感决定，绝对值由评分决定 */
        private fun scoreSuffix(score: Int, bullish: Boolean): String {
            if (score == 0) return ""
            val abs = kotlin.math.abs(score)
            return if (bullish) " +$abs" else " -$abs"
        }

        /**
         * 判定标的的展示前缀：只有 BTC / BNB 参与（服务端约定这两个优先）。
         *
         * 两者都有时固定 `BTC·BNB·` 顺序，与 targets 的原始顺序无关：同一条事件
         * 在不同轮采集里 targets 顺序可能变，前缀跟着抖动会让人以为判定变了。
         */
        fun sentimentTargetPrefix(targets: List<String>): String {
            if (targets.isEmpty()) return ""
            var btc = false
            var bnb = false
            for (t in targets) {
                val v = t.trim()
                if (v.equals("BTC", ignoreCase = true)) btc = true
                if (v.equals("BNB", ignoreCase = true)) bnb = true
            }
            return when {
                btc && bnb -> "BTC·BNB·"
                btc -> "BTC·"
                bnb -> "BNB·"
                else -> ""
            }
        }

        /**
         * 币种 tag 是否该用金色加粗（纯函数）。
         *
         * 只对 BTC / BNB 生效：山寨币几乎每条新闻都会被提及，全部加粗等于没有重点。
         */
        fun isPrimaryTarget(symbol: String, targets: List<String>): Boolean {
            val s = symbol.trim().uppercase(Locale.US)
            if (s != "BTC" && s != "BNB") return false
            return targets.any { it.trim().equals(s, ignoreCase = true) }
        }

        /** chip 键是否属于情感维度（频道桶键与情感键共用一行 chip） */
        fun isSentimentKey(key: String): Boolean =
            key == FILTER_SENT_BULL || key == FILTER_SENT_BEAR

        /** chip 键 → 情感取值；非情感键返回 null */
        fun sentimentOfKey(key: String): String? = when (key) {
            FILTER_SENT_BULL -> EventApi.SENTIMENT_BULLISH
            FILTER_SENT_BEAR -> EventApi.SENTIMENT_BEARISH
            else -> null
        }

        /** 情感取值 → chip 键；null / 中性返回空串（不点亮任何情感 chip） */
        fun sentimentKey(sentiment: String?): String =
            when (EventApi.normalizeSentiment(sentiment)) {
                EventApi.SENTIMENT_BULLISH -> FILTER_SENT_BULL
                EventApi.SENTIMENT_BEARISH -> FILTER_SENT_BEAR
                else -> ""
            }

        /** 状态行展示用的情感中文名 */
        fun sentimentBucketLabel(sentiment: String): String =
            when (EventApi.normalizeSentiment(sentiment)) {
                EventApi.SENTIMENT_BULLISH -> "利好"
                EventApi.SENTIMENT_BEARISH -> "利空"
                else -> "中性"
            }

        /**
         * 服务端频道 → UI 频道桶（plan 3.1 T5 行为规定 8 的**唯一口径**）。
         *
         * 事件页只做一次 `query(null, null, LIMIT)`，然后用这张表在内存里过滤，
         * 不依赖 EventStore 的频道映射分支（两处各写一套必然会漂移）。
         * 本地窗口里没有目标频道时，按 [channelsFor] 补拉一次再过滤。
         *
         * 返回值只有 `listing/delisting/news/flash/korea/other` 六种；
         * `all` 是 chip 的「全部」，不对应任何 bucket。
         *
         * 为什么 `binance` 要按 [importance] 拆分：方程式的普通快讯也走 `binance` 频道，
         * 不加重要度就会把快讯混进「上新」，用户看到一堆标题里没有上新。
         */
        fun bucketOf(channel: String, importance: Int): String =
            when (channel.trim().lowercase(Locale.US)) {
                "listing" -> "listing"
                "delisting" -> "delisting"
                "binance" -> if (importance >= 1) "listing" else "flash"
                "korea" -> "korea"
                "tier2", "tier3", "alpha", "pricechange", "main" -> "flash"
                "news", "maintenance", "api", "activity", "airdrop" -> "news"
                else -> "other"
            }
    }
}