package com.coinsentinel.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.core.PageController
import com.coinsentinel.net.EventApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 新闻页：AI 重要度模型（/news/push、/news/search）的只读覆盖层。
 *
 * 与事件页（EventsPage）的关系：
 *  - 事件页偏「交易所公告 / 原始快讯」，数据走 /events + 本地缓存；
 *  - 新闻页偏「模型筛过的值得看的新闻」，数据走 /news/push（推送候选）
 *    和 /news/search（历史反向查询，默认包含被规则过滤的新闻）。
 *
 * 页面不落本地缓存：新闻数据实时性要求高，且 /news/search 本身就是历史库，
 * 断网时显示「加载失败」即可，不做离线副本（避免和事件页的缓存语义混淆）。
 */
class NewsPage(act: MainActivity) : PageController(act) {

    private companion object {
        const val MODE_PUSH = "push"
        const val MODE_ALL = "all"
        const val MODE_HIGH = "high"
        const val MODE_MEDIUM = "medium"
        const val MODE_LOW = "low"
    }

    private lateinit var status: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var search: EditText
    private lateinit var chipRow: LinearLayout
    private val adapter = Adapter()

    /** push / all / high / medium / low */
    private var mode = MODE_PUSH
    private var keyword = ""
    private var loading = false
    private var seq = 0
    private var items: List<EventApi.NewsItem> = emptyList()

    /** 是否成功加载过数据：刷新失败时用来区分「保留旧列表」与「首次加载失败」 */
    private var hasData = false

    override fun show() {
        alive = true
        loading = false
        seq = 0
        mode = MODE_PUSH
        keyword = ""
        items = emptyList()
        hasData = false

        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(4))
        }

        col.addView(TextView(act).apply {
            text = "📰 重要新闻"
            setTextColor(cGold)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })

        val subRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        subRow.addView(TextView(act).apply {
            text = "AI 重要度 · 推送候选 / 历史查询"
            setTextColor(cFaint)
            textSize = 10f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(actionLink("⟳ 刷新") {
            if (!loading) load()
        })
        col.addView(subRow)

        // 搜索行：关键词 + 搜索/清除
        val searchRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        search = EditText(act).apply {
            hint = "搜索标题/摘要（如：英伟达、关税）"
            setHintTextColor(cFaint)
            setTextColor(cText)
            textSize = 12f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    applySearch()
                    true
                } else false
            }
        }
        searchRow.addView(search, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(actionLink("搜索") { applySearch() })
        searchRow.addView(actionLink("清除") {
            search.setText("")
            if (keyword.isNotEmpty()) {
                keyword = ""
                load()
            }
        })
        col.addView(searchRow)

        chipRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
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
            text = "加载中…"
        }
        col.addView(status)

        val listWrap = FrameLayout(act)
        empty = TextView(act).apply {
            text = "暂无新闻"
            setTextColor(cFaint)
            textSize = 11.5f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        list = RecyclerView(act).apply {
            layoutManager = LinearLayoutManager(act)
            adapter = this@NewsPage.adapter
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

        val h = (act.resources.displayMetrics.heightPixels * 0.78).toInt()
        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        dialog = android.app.AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
            .apply {
                setOnDismissListener { alive = false }
            }
        dialog?.show()

        load()
    }

    private fun buildChips() {
        chipRow.removeAllViews()
        val chips = listOf(
            MODE_PUSH to "推送候选",
            MODE_ALL to "全部新闻",
            MODE_HIGH to "高",
            MODE_MEDIUM to "中",
            MODE_LOW to "低"
        )
        for ((key, label) in chips) {
            chipRow.addView(chip(label, key == mode) {
                if (mode == key) return@chip
                mode = key
                buildChips()
                load()
            })
        }
    }

    private fun chip(text: String, active: Boolean, onClick: () -> Unit): TextView =
        TextView(act).apply {
            this.text = text
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setTextColor(if (active) Color.parseColor("#111111") else cDim)
            setBackgroundColor(if (active) cGold else Color.TRANSPARENT)
            setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
            setOnClickListener { onClick() }
        }

    private fun applySearch() {
        keyword = search.text?.toString()?.trim().orEmpty()
        mode = if (keyword.isEmpty()) MODE_PUSH else MODE_ALL
        buildChips()
        load()
    }

    private fun load() {
        // 不能因为上一次请求还在途就吞掉新请求：用户快速切换 chip 时，
        // 旧请求的响应可能对应旧筛选条件，会把「中」的结果显示在「高」下面。
        // 统一用 seq 让旧响应失效，新请求照常发出。
        loading = true
        val my = ++seq
        status.text = "加载中…"
        val cb: (List<EventApi.NewsItem>?, String?) -> Unit = { data, err ->
            ui.post {
                if (!alive || my != seq) return@post
                loading = false
                if (data == null) {
                    val reason = err ?: "未知错误"
                    status.setTextColor(cRed)
                    if (hasData) {
                        // 刷新失败保留上次成功的列表：不能因为一次网络抖动把整页清空
                        status.text = "刷新失败：$reason（显示上次内容）"
                    } else {
                        status.text = "加载失败：$reason"
                        empty.text = "加载失败：$reason\n点「⟳ 刷新」重试"
                        render(emptyList())
                    }
                } else {
                    items = data
                    hasData = true
                    empty.text = "暂无新闻"
                    status.setTextColor(cDim)
                    status.text = "共 ${data.size} 条 · " +
                        SimpleDateFormat("HH:mm", Locale.CHINA).format(Date()) + " 更新"
                    render(data)
                }
            }
        }
        when (mode) {
            MODE_PUSH -> EventApi.fetchPush(50, cb)
            MODE_ALL -> EventApi.fetchNews(q = keyword, includeFiltered = true, limit = 50, cb = cb)
            else -> EventApi.fetchNews(q = keyword, importance = mode,
                includeFiltered = false, limit = 50, cb = cb)
        }
    }

    private fun render(data: List<EventApi.NewsItem>) {
        adapter.submit(data)
        empty.visibility = if (data.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (data.isEmpty()) View.GONE else View.VISIBLE
    }

    private inner class Adapter : RecyclerView.Adapter<RowVH>() {
        private var data: List<EventApi.NewsItem> = emptyList()

        fun submit(v: List<EventApi.NewsItem>) {
            data = v
            notifyDataSetChanged()
        }

        override fun getItemCount() = data.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setBackgroundResource(R.drawable.bg_card)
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
            val meta = TextView(parent.context).apply {
                setTextColor(cDim)
                textSize = 10.5f
                maxLines = 2
                setPadding(0, dp(3), 0, 0)
            }
            val summary = TextView(parent.context).apply {
                setTextColor(cFaint)
                textSize = 10.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }
            card.addView(top)
            card.addView(meta)
            card.addView(summary)
            return RowVH(card, top, meta, summary)
        }

        override fun onBindViewHolder(holder: RowVH, position: Int) {
            val e = data[position]
            holder.top.text = "${timeText(e.publishedAt)} · " + e.title.trim().ifEmpty { "（无标题）" }
            holder.meta.text = metaLine(e)
            holder.summary.text = e.summary.trim()
            holder.summary.visibility = if (e.summary.isBlank()) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener {
                if (e.url.isNotBlank()) {
                    ArticleViewerPage.open(act, e.url, e.title, sourceName(e.source), e.summary, e.id)
                }
            }
        }
    }

    private class RowVH(
        view: View,
        val top: TextView,
        val meta: TextView,
        val summary: TextView
    ) : RecyclerView.ViewHolder(view)

    /** `来源 · 频道 · 重要度 · 情绪 · [被过滤]` */
    private fun metaLine(e: EventApi.NewsItem): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(sourceName(e.source))
        sb.append(" · ").append(channelLabel(e.channel))
        sb.append("   ")
        val stImp = sb.length
        sb.append(importanceLabel(e.importanceLabel))
        sb.setSpan(
            ForegroundColorSpan(importanceColor(e.importanceLabel)),
            stImp, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append("   ")
        val stSent = sb.length
        sb.append(sentimentLabel(e.sentiment))
        sb.setSpan(
            ForegroundColorSpan(sentimentColor(e.sentiment)),
            stSent, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        if (e.filterReason.isNotBlank()) {
            sb.append("   ")
            val st = sb.length
            sb.append("已过滤:").append(filterLabel(e.filterReason))
            sb.setSpan(
                ForegroundColorSpan(cFaint),
                st, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (e.modelVersion.isNotBlank()) {
            sb.append("   ").append(e.modelVersion)
        }
        return sb
    }

    private fun importanceLabel(v: String): String = when (v) {
        "high" -> "重要·高"
        "medium" -> "重要·中"
        else -> "低"
    }

    private fun importanceColor(v: String): Int = when (v) {
        "high" -> cGold
        "medium" -> cBlue
        else -> cFaint
    }

    private fun sentimentLabel(v: String): String = when (v) {
        "bullish" -> "利好"
        "bearish" -> "利空"
        else -> "中性"
    }

    private fun sentimentColor(v: String): Int = when (v) {
        "bullish" -> cGreen
        "bearish" -> cRed
        else -> cDim
    }

    private fun filterLabel(v: String): String = when (v) {
        "exchange_listing" -> "交易所公告"
        "social_noise" -> "社交"
        "market_data" -> "行情"
        "not_top10" -> "小币"
        else -> v
    }

    private fun channelLabel(v: String): String = when (v) {
        "main" -> "主站"
        "tradfi" -> "传统金融"
        "binance" -> "币安"
        "korea" -> "韩国"
        "tier2" -> "二线"
        "tier3" -> "三线"
        "major" -> "大盘"
        "pricechange" -> "价格异动"
        "oi" -> "持仓量"
        "earn" -> "理财"
        "alpha" -> "Alpha"
        "cz", "elon" -> "社交"
        "" -> "未知"
        else -> v
    }

    private fun sourceName(v: String): String = when (v.lowercase(Locale.US)) {
        "binance" -> "币安"
        "eqn" -> "方程式"
        "cointelegraph" -> "Cointelegraph"
        else -> v.ifBlank { "未知来源" }
    }

    private fun timeText(ts: Long): String =
        if (ts <= 0L) "--" else SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ts))
}
