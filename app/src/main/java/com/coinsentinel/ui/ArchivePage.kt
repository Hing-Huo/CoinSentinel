package com.coinsentinel.ui

import com.coinsentinel.core.Palette
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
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
import android.widget.LinearLayout
import android.widget.TextView

import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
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
 * 本地存档：事件页「超出保留期」的部分在本机的独立区域（`event_archive` 表）。
 *
 * 用户诉求是「超出的事件全部保留在本地、手机本地，有一个单独储存的区域」：
 *  - 主表 `event` 只留最近 30 天（事件页的取数窗口）；
 *  - 过期行由 [EventStore.archiveNow] **先搬后删**进入归档表，上限 [EventStore.ARCHIVE_CAP]
 *    条，超出后按时间从旧到新滚动淘汰（容量策略由 data 层决定，本页只展示）；
 *  - 归档只在本机，服务端查不到，也不参与任何网络请求（区别于事件页）。
 *
 * 页面只读 + 两个本地动作：
 *  - 「归档现在」：立即执行一次「先搬后删」，把过期事件搬进存档；
 *  - 「回填历史」：用服务端 `before` 游标把更早的历史**直接写进归档表**（不经过主表），
 *    回填结果在归档页立即可见，同一时间只允许一个回填在跑。
 *
 * 线程口径沿用 EventStore：所有回调在它自己的单线程上，UI 侧一律 `ui.post`。
 */
class ArchivePage(private val act: MainActivity) {

    private val C_GOLD = Palette.ACCENT

    private val C_DIM = Palette.INK2
    private val C_FAINT = Palette.INK3
    private val C_TEXT = Palette.INK

    private val d by lazy { act.resources.displayMetrics.density }
    private fun dp(v: Int) = (d * v).toInt()

    private val ui = Handler(Looper.getMainLooper())

    /** 当前弹窗：供 [dismiss] 兜底（Activity 直接销毁时不走 OnDismissListener） */
    private var dialog: AlertDialog? = null

    /** Activity 销毁兜底：由 [EventsPage.dismiss] 级联调用；清理逻辑幂等 */
    fun dismiss() {
        alive = false
        ui.removeCallbacksAndMessages(null)
        dialog?.dismiss()
    }

    private lateinit var status: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var btnArchive: TextView
    private lateinit var btnBackfill: TextView
    private val adapter = Adapter()

    private var alive = true

    /** 是否有「加载下一页」在途（防止滚动抖动重复请求） */
    private var loadingMore = false

    /** 「归档现在」在途 */
    private var archiving = false

    /** 「回填历史」在途；同一时间只允许一个 */
    private var backfilling = false

    /** 已翻到最早一条：滚动不再请求，状态行给明确提示 */
    private var atEnd = false

    /** 当前已渲染的条目（翻页游标取最后一条的 publishedAt） */
    private var items: List<EventApi.Event> = emptyList()

    /** 统计文案（第一行） */
    private var base = ""

    /** 操作提示（第二行：已归档 N 条 / 正在回填… / 回填结果） */
    private var hint = ""

    fun show() {
        alive = true
        loadingMore = false
        archiving = false
        backfilling = false
        atEnd = false
        items = emptyList()
        base = ""
        hint = ""
        ui.removeCallbacksAndMessages(null)

        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(4))
        }

        col.addView(TextView(act).apply {
            text = "📦 本地存档"
            setTextColor(C_GOLD)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })

        col.addView(TextView(act).apply {
            text = "仅存于本机 · 服务端已查不到 · 上限 10 万条"
            setTextColor(C_FAINT)
            textSize = 10f
            setPadding(0, dp(3), 0, 0)
        })

        val btnRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(9), 0, 0)
        }
        btnArchive = actionButton("归档现在") { doArchive() }
        btnBackfill = actionButton("回填历史") { doBackfill() }
        btnRow.addView(btnArchive, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply {
            marginStart = dp(2)
            marginEnd = dp(4)
        })
        btnRow.addView(btnBackfill, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply {
            marginStart = dp(4)
            marginEnd = dp(2)
        })
        col.addView(btnRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        status = TextView(act).apply {
            setTextColor(C_DIM)
            textSize = 10.5f
            maxLines = 4
            setPadding(0, dp(8), 0, dp(3))
            text = "读取本地存档…"
        }
        col.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val listWrap = FrameLayout(act)
        empty = TextView(act).apply {
            text = "还没有可显示的存档"
            setTextColor(C_FAINT)
            textSize = 11.5f
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
        }
        list = RecyclerView(act).apply {
            layoutManager = LinearLayoutManager(act)
            adapter = this@ArchivePage.adapter
            itemAnimator = null
            setHasFixedSize(true)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(8))
addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                        if (dy <= 0 || loadingMore || atEnd) return
                        val lm = rv.layoutManager as? LinearLayoutManager ?: return
                        // 距底部 3 行时预取，滚动到底不会出现一次空白等待。
                        // 必须写 this@ArchivePage.adapter：apply 里的 `adapter` 是
                        // RecyclerView 自己的可空属性，编译器无法 smart cast
                        val total = this@ArchivePage.adapter.itemCount
                        if (lm.findLastVisibleItemPosition() >= total - 3) loadMore()
                    }
                })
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

        refreshButtons()

        val h = (act.resources.displayMetrics.heightPixels * 0.78).toInt()
        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        val dlg = AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
            .apply {
                setOnDismissListener {
                    // 关闭后不再往视图里写：回调可能在 Store 线程上晚到
                    alive = false
                    ui.removeCallbacksAndMessages(null)
                }
            }
        dialog = dlg
        dlg.show()

        // 打开时只读：统计 + 首页。**不自动回填**（一次回填最多 20 页 HTTP，不能悄悄跑）
        reloadAll()
    }

    // ---------------- 数据 ----------------

    /** 统计 + 列表首页一起刷新（归档/回填后也走这里） */
    private fun reloadAll() {
        EventStore.archiveStats { st ->
            ui.post {
                if (!alive) return@post
                base = statusText(st.count, st.oldest, st.bytes, st.warn)
                paintStatus()
            }
        }
        EventStore.queryArchive(null, PAGE, null, null) { first ->
            ui.post {
                if (!alive) return@post
                items = first
                adapter.submit(first)
                // 不足一页说明已经到头，不必再等用户滚到底才发请求
                atEnd = first.size < PAGE
                updateEmpty()
                if (::list.isInitialized) list.scrollToPosition(0)
                paintStatus()
            }
        }
    }

    /** 翻页：复合游标（publishedAt, id）——同一毫秒批量入库的事件跨页时不会再被跳过 */
    private fun loadMore() {
        if (!alive || loadingMore || atEnd || items.isEmpty()) return
        loadingMore = true
        val before = items.last().publishedAt
        if (before <= 0L) {
            // 没有有效时间游标时再翻会拿到同一页（published_at < 0 恒不成立 → 空页）
            loadingMore = false
            atEnd = true
            paintStatus()
            return
        }
        EventStore.queryArchive(before, PAGE, null, null, beforeId = items.last().id) { more ->
            ui.post {
                if (!alive) return@post
                loadingMore = false
                if (more.isEmpty() || more.size < PAGE) atEnd = true
                if (more.isNotEmpty()) {
                    val seen = HashSet<String>(items.size + more.size)
                    for (e in items) if (e.id.isNotEmpty()) seen.add(e.id)
                    // 同一秒可能有多条（服务端按 published_at 排序），按 id 去重防重复行
                    val added = ArrayList<EventApi.Event>(more.size)
                    for (e in more) {
                        if (e.id.isNotEmpty() && !seen.add(e.id)) continue
                        added.add(e)
                    }
                    if (added.isNotEmpty()) {
                        // 只插入新增区间，已渲染的行一律不重绑。
                        // 游标仍取 items 的最后一条：items 与 Adapter.rows 顺序完全一致，
                        // 追加不改变「已渲染集合」的语义（见 queryArchive 的 published_at < before）。
                        adapter.appendMore(added)
                        items = items + added
                    }
                }
                updateEmpty()
                paintStatus()
            }
        }
    }

    /** 「归档现在」：把超过 30 天的过期行先搬进归档表 */
    private fun doArchive() {
        if (archiving || backfilling) return
        archiving = true
        refreshButtons()
        hint = "正在归档…"
        paintStatus()
        EventStore.archiveNow(KEEP_DAYS) { moved ->
            ui.post {
                if (!alive) return@post
                archiving = false
                refreshButtons()
                hint = if (moved > 0) {
                    "已归档 ${fmtCount(moved)} 条"
                } else {
                    "没有超过 ${KEEP_DAYS} 天的过期事件（归档区已在容量上限内）"
                }
                paintStatus()
                reloadAll()
            }
        }
    }

    /**
     * 「回填历史」：以主表最早一条（主表为空则从最新一页）为游标，把服务端还能查到的
     * 更早历史**直接写入归档表**。
     *
     * 修复过的断裂：旧实现只写主表、再靠 `archiveNow` 搬进归档，而回填到的数据都在
     * 30 天内 → 没有可搬的行 → 归档页永远「还没有存档」，用户点回填等于白点。
     * 现在 `backfillBefore` 的 `added` 就是**写入归档的条数**，完成后只需刷新本页。
     */
    private fun doBackfill() {
        if (backfilling || archiving) return
        backfilling = true
        refreshButtons()
        hint = "正在回填…"
        paintStatus()
        EventStore.backfillBefore(BACKFILL_PAGES) { added, done ->
            ui.post {
                if (!alive) return@post
                backfilling = false
                refreshButtons()
                hint = "回填 ${fmtCount(added)} 条（${if (done) "已到最早" else "可继续"}）"
                paintStatus()
                // 回填已直接落归档：重新拉统计 + 首页，列表立刻能看到刚补的历史
                reloadAll()
            }
        }
    }

    // ---------------- 视图状态 ----------------

    private fun paintStatus() {
        if (!::status.isInitialized) return
        val parts = ArrayList<String>(3)
        if (base.isNotEmpty()) parts.add(base)
        if (atEnd && items.isNotEmpty()) parts.add("— 已到最早 —")
        if (hint.isNotEmpty()) parts.add(hint)
        status.text = if (parts.isEmpty()) "读取本地存档…" else parts.joinToString("\n")
    }

    private fun updateEmpty() {
        if (!::empty.isInitialized) return
        if (items.isEmpty()) {
            empty.visibility = View.VISIBLE
            empty.text = "还没有可显示的存档\n点「归档现在」把过期事件搬进来，或「回填历史」从服务端补更早的数据"
            list.visibility = View.GONE
        } else {
            empty.visibility = View.GONE
            list.visibility = View.VISIBLE
        }
    }

    private fun refreshButtons() {
        val busy = archiving || backfilling
        if (::btnArchive.isInitialized) {
            btnArchive.text = if (archiving) "归档中…" else "归档现在"
            btnArchive.isEnabled = !busy
            btnArchive.setTextColor(if (busy) C_DIM else C_GOLD)
            btnArchive.background = ContextCompat.getDrawable(
                act, if (busy) R.drawable.bg_input else R.drawable.bg_chip
            )
        }
        if (::btnBackfill.isInitialized) {
            btnBackfill.text = if (backfilling) "回填中…" else "回填历史"
            btnBackfill.isEnabled = !busy
            btnBackfill.setTextColor(if (busy) C_DIM else C_GOLD)
            btnBackfill.background = ContextCompat.getDrawable(
                act, if (busy) R.drawable.bg_input else R.drawable.bg_chip
            )
        }
    }

    private fun actionButton(text: String, onClick: () -> Unit): TextView = TextView(act).apply {
        this.text = text
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(C_GOLD)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(6), dp(7), dp(6), dp(7))
        background = ContextCompat.getDrawable(act, R.drawable.bg_chip)
        setOnClickListener { onClick() }
    }


    // ---------------- 列表 ----------------

    private inner class Adapter : RecyclerView.Adapter<RowVH>() {
        private val rows = ArrayList<EventApi.Event>()

        /**
         * 首屏 / 刷新（打开页面、归档、回填后）：整表提交，但走 [DiffUtil] 只重绑变化的行。
         *
         * 为什么不再 `notifyDataSetChanged()`：归档/回填后绝大多数行还是同一批数据，
         * 整表重建会把每一行重新格式化（`metaLine` 里有 Spannable + 数量不定的标签），
         * 上千行时就是一次可见的卡顿。
         */
        fun submit(v: List<EventApi.Event>) {
            val old = ArrayList(rows)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size

                override fun getNewListSize(): Int = v.size

                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                    sameItem(old[oldPos], v[newPos])

                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                    old[oldPos] == v[newPos]
            })
            rows.clear()
            rows.addAll(v)
            diff.dispatchUpdatesTo(this)
        }

        /**
         * 追加一页（翻页加载）：只插入新增区间，已渲染的行一律不重绑。
         *
         * 旧实现是每页都把整表 `submit(merged)`：加载到第 5 页时等于把 1000 行全部重绑，
         * 而且是在滚动到底时触发，最容易被用户看到卡顿。
         */
        fun appendMore(more: List<EventApi.Event>) {
            if (more.isEmpty()) return
            val oldSize = rows.size
            rows.addAll(more)
            notifyItemRangeInserted(oldSize, more.size)
        }

        /**
         * 同一条事件的判定：优先用服务端 id。
         *
         * id 为空的行（极少）退化成「标题 + 发布时间」—— 直接比较空字符串会让
         * DiffUtil 把一堆不同事件当成同一行来回移动，反而错位。
         */
        private fun sameItem(a: EventApi.Event, b: EventApi.Event): Boolean =
            if (a.id.isNotEmpty() || b.id.isNotEmpty()) {
                a.id == b.id
            } else {
                a.publishedAt == b.publishedAt && a.title == b.title
            }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setBackgroundResource(R.drawable.bg_card)
                // 与事件页一致：itemView 必须显式 MATCH_PARENT，否则卡片只有内容宽
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val top = TextView(parent.context).apply {
                setTextColor(C_TEXT)
                textSize = 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            // 与事件页同一版式：英文标题的机翻译文行（缓存命中才显示）
            val trans = TextView(parent.context).apply {
                setTextColor(C_FAINT)
                textSize = 11f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
                visibility = View.GONE
            }
            val meta = TextView(parent.context).apply {
                setTextColor(C_DIM)
                textSize = 10.5f
                maxLines = 3
                setPadding(0, dp(3), 0, 0)
                // 「原文 ›」是 ClickableSpan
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
            val e = rows[position]
            holder.top.text = "${timeText(e.publishedAt)} · " +
                e.title.trim().ifEmpty { "（无标题）" }
            bindTranslation(holder, e)
            holder.meta.text = metaLine(e)
        }

        /** 英文标题译文行（与事件页同一逻辑：命中即显示，未命中触发翻译后按 id 找回位置） */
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
                val pos = rows.indexOfFirst { it.id == e.id && it.id.isNotEmpty() }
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
     * 第二行：`来源名 · 频道中文名 · 币种`（末尾 `原文 ›`）。
     *
     * 来源与频道名**复用事件页的同一套映射**（[EventsPage.sourceName] /
     * [EventsPage.channelLabel]）：归档页与事件页是同一批数据，两处各写一份
     * 一定会漂移（例如一处把 `binance` 叫「币安公告」、另一处叫「快讯」）。
     */
    private fun metaLine(e: EventApi.Event): CharSequence {
        val sb = SpannableStringBuilder()
        val s0 = sb.length
        sb.append(EventsPage.sourceName(e.source))
        sb.setSpan(
            ForegroundColorSpan(if (e.source.equals("binance", true)) C_GOLD else C_DIM),
            s0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(" · ").append(EventsPage.channelLabel(e.channel))
        for (s in e.symbols.take(MAX_TAGS)) {
            sb.append(" · ")
            val st = sb.length
            sb.append(s)
            if (EventsPage.isPrimaryTarget(s, e.sentimentTargets)) {
                // 与事件页同一口径：判定标的金色加粗（@color/gold）
                sb.setSpan(
                    ForegroundColorSpan(C_GOLD), st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    StyleSpan(Typeface.BOLD), st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        if (e.symbols.size > MAX_TAGS) sb.append("…")
        // 情感标签：纯函数与颜色都复用事件页，两处各写一份必然漂移
        sb.append("   ")
        val stSent = sb.length
        sb.append(EventsPage.sentimentLabel(e.sentiment, e.sentimentScore, e.sentimentTargets))
        sb.setSpan(
            ForegroundColorSpan(EventsPage.sentimentColor(e.sentiment)),
            stSent, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        if (e.url.isNotBlank()) {
            sb.append("   ")
            val st = sb.length
            sb.append("原文 ›")
            // 应用内阅读器：白名单域名在 WebView 里看，其它域名由阅读器转交浏览器
            sb.setSpan(
                linkSpan(C_GOLD) {
                    // 与事件页同一口径：传 eventId，阅读器优先取服务端正文
                    ArticleViewerPage.open(
                        act, e.url, e.title, EventsPage.sourceName(e.source), e.summary, e.id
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
                ds.isUnderlineText = false
            }
        }

    /** 今天的只写 HH:mm，跨天的补 MM-dd（存档里绝大多数是跨天数据） */
    private fun timeText(at: Long): String {
        if (at <= 0L) return "--:--"
        val t = Date(at)
        return if (fmtDay.format(t) == fmtDay.format(Date())) {
            fmtHm.format(t)
        } else {
            fmtMdHm.format(t)
        }
    }

    companion object {

        private const val TAG = "ArchivePage"

        /** 每页 100 条：EventStore.queryArchive 的上限（EventArchiveCore.MAX_LIMIT） */
        const val PAGE = 100

        /** 归档保留期：与事件页 trim 同一口径（30 天） */
        const val KEEP_DAYS = 30

        /** 回填最多拉 20 页 = 2000 条（EventStore 内部还有 200 页硬上限） */
        const val BACKFILL_PAGES = 20

        private const val MAX_TAGS = 3

        private val fmtHm = SimpleDateFormat("HH:mm", Locale.US)
        private val fmtMdHm = SimpleDateFormat("MM-dd HH:mm", Locale.US)
        private val fmtDay = SimpleDateFormat("yyyyMMdd", Locale.US)
        private val fmtMd = SimpleDateFormat("MM-dd", Locale.US)

        /** 1234 → `1,234`（条数、KB 数都用同一口径） */
        fun fmtCount(n: Int): String = String.format(Locale.US, "%,d", n)

        /**
         * 占用字节 → 人类可读。
         *
         * - `<1 KB` 四舍五入到整数 KB（1023 B → `1 KB`，不显示 `0.9 KB`）；
         * - `>=1 MB` 保留一位小数（1048576 B → `1.0 MB`）。
         */
        fun fmtKb(bytes: Long): String {
            if (bytes <= 0L) return "0 KB"
            val kb = Math.round(bytes / 1024.0)
            return if (kb < 1024L) {
                "${fmtCount(kb.toInt())} KB"
            } else {
                String.format(Locale.US, "%.1f MB", kb / 1024.0)
            }
        }

        /** 时间戳 → `MM-dd`；0（无数据）→ `--` */
        fun fmtMd(at: Long): String = if (at <= 0L) "--" else fmtMd.format(Date(at))

        /**
         * 状态行第一行（纯函数，便于单测）。
         *
         * `bytes` 是**整库**口径（SQLite 不直接提供归档表独占页数），所以文案写
         * 「占用」而不是「归档表占用」；`warn` 只追加提示，不代表会自动删除数据。
         */
        fun statusText(count: Int, oldest: Long, bytes: Long, warn: Boolean): String {
            if (count <= 0) return "还没有存档 · 点「归档现在」把过期事件搬进来"
            val sb = StringBuilder()
            sb.append("本地存档 ").append(fmtCount(count)).append(" 条")
            sb.append(" · 最早 ").append(fmtMd(oldest))
            sb.append(" · 占用 ").append(fmtKb(bytes))
            if (warn) sb.append("（占用偏大）")
            return sb.toString()
        }
    }
}