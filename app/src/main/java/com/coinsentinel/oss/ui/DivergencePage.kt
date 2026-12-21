package com.coinsentinel.oss.ui

import com.coinsentinel.oss.core.Palette
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.net.DivergenceApi
import kotlin.math.abs

/**
 * 背离雷达：币安持仓 × 价格背离榜。
 *
 * 注意口径：历史 OI 序列目前只有币安提供，所以这里的 `oi` 是**币安单所**，
 * 与行情页的八家聚合持仓量不可比（量级差一个数量级）。
 *
 * 和命令行版 tools/divergence_scan.py 同一套分类口径，只是把计算挪到了服务端：
 * 手机上开一次就拿整张榜（响应约 2KB、命中缓存 0.5 秒），不用等一分半。
 *
 * 界面取舍：
 *  - 用分组列表而不是六个弹窗。用户关心的是「哪一类里有我持仓的币」，
 *    一屏能扫完六类比来回切换强。
 *  - 只显示每类前 8 条。全量在服务端，真要深挖应该调阈值，而不是无限往下翻。
 *  - 颜色按 A 股习惯：涨红跌绿。持仓/价格各自按符号上色，背离另算。
 *
 * 周期：仅保留 2 小时。页面开着时每 2 分钟自刷一次。
 * 分组图标为全新设计的六类矢量图标，标题使用雷达徽标，不再使用 emoji。
 */
class DivergencePage(private val act: MainActivity) {

    private val C_UP = Color.parseColor("#F6465D")
    private val C_DOWN = Color.parseColor("#2EBD85")
    private val C_DIM = Palette.INK2
    private val C_FAINT = Palette.INK3
    private val C_TEXT = Palette.INK
    private val C_GOLD = Palette.ACCENT

    private lateinit var status: TextView
    private lateinit var list: RecyclerView
    private val adapter = Adapter()

    private val d by lazy { act.resources.displayMetrics.density }

    private val ui = Handler(Looper.getMainLooper())
    private var loading = false
    private var alive = true
    /** 请求序号：切周期时旧请求可能还在飞，回来的结果必须能识别并丢弃 */
    private var seq = 0

    /** 自动刷新：页面开着才跑，关掉就摘掉回调，不留后台任务 */
    private val tick = object : Runnable {
        override fun run() {
            if (!alive) return
            if (!loading) load(silent = true)
            ui.postDelayed(this, AUTO_MS)
        }
    }

    fun show() {
        // 每次打开都是新实例；显式复位是为了以后改成复用实例时不踩 alive=false 的坑
        alive = true
        ui.removeCallbacksAndMessages(null)
        // 高度分配：原来列表写死「屏高 × 0.55」，顶部标题+说明+状态+阈值又占了 8 行，
        // 结果列表区只够看 8 条，后面的分组直接被对话框裁掉（截图里「回调压力」只剩 1 条）。
        // 现在整个内容区给固定高度，列表用 weight 吃掉剩余空间，顶部说明压成一行。
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((d * 16).toInt(), (d * 14).toInt(), (d * 16).toInt(), (d * 6).toInt())
        }

        val titleRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_radar_emblem)
            contentDescription = null
            layoutParams = LinearLayout.LayoutParams((d * 22).toInt(), (d * 22).toInt())
        })
        titleRow.addView(TextView(act).apply {
            text = "币安持仓 × 价格 背离雷达"
            setTextColor(C_GOLD)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding((d * 8).toInt(), 0, 0, 0)
        })
        col.addView(titleRow)

        status = TextView(act).apply {
            setTextColor(C_DIM)
            textSize = 10.5f
            setPadding(0, (d * 7).toInt(), 0, 0)
            text = "加载中…"
            setOnClickListener { if (!loading) load(silent = false) }
        }
        col.addView(status)

        list = RecyclerView(act).apply {
            layoutManager = LinearLayoutManager(act)
            adapter = this@DivergencePage.adapter
            // weight = 1：剩余空间全给列表，顶部固定内容多高都不影响它
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = (d * 4).toInt() }
            clipToPadding = false
            setPadding(0, 0, 0, (d * 8).toInt())
        }
        col.addView(list)

        // 内容区占屏高 76%：留出对话框标题和底部按钮
        val h = (act.resources.displayMetrics.heightPixels * 0.76).toInt()
        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
            .apply {
                setOnDismissListener {
                    alive = false
                    ui.removeCallbacksAndMessages(null)
                }
            }
            .show()

        load(silent = false)
        ui.postDelayed(tick, AUTO_MS)
    }

    private fun load(silent: Boolean) {
        // 自动刷新遇到上一轮还没回来就跳过（避免叠请求）；
        // 但用户手动切周期不能跳过 —— 否则点了 chip 毫无反应，
        // 界面停在「加载中」直到上一轮自己回来
        if (loading && silent) return
        loading = true
        val my = ++seq
        if (!silent) status.text = "加载中…"
        DivergenceApi.fetch { r, err ->
            if (my != seq) return@fetch
            loading = false
            if (!alive) return@fetch
            if (r == null) {
                status.text = (if (silent) "自动刷新失败：" else "失败：") + err
                if (!silent) adapter.submit(emptyList())
                return@fetch
            }
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(r.ts))
            // 缓存命中时 r.ms 是上一次构建的耗时，不能当本次延迟展示，否则
            // 「连了 0.5 秒却显示服务端 2664ms」会让人以为接口慢了
            val cost = if (r.cache == "HIT") "缓存" else "服务端 ${r.ms}ms"
            status.text = "2 小时 · ${r.valid}/${r.sample} · $t · $cost"

            val items = ArrayList<Any>()
            for ((k, title) in DivergenceApi.GROUPS) {
                val sigs = r.groups[k] ?: emptyList()
                if (sigs.isEmpty()) continue
                items.add(Header(title, sigs.size, minOf(sigs.size, MAX_PER_GROUP), groupIcon(k)))
                items.addAll(sigs.take(MAX_PER_GROUP))
            }
            if (items.isEmpty()) {
                status.text = status.text.toString() + "\n本时段没有达到阈值的合约"
            }
            adapter.submit(items)
        }
    }

    private data class Header(
        val title: String,
        val total: Int,
        val shown: Int,
        val iconRes: Int
    )

    private fun groupIcon(key: String): Int = when (key) {
        "planter" -> R.drawable.ic_radar_planter
        "pullback" -> R.drawable.ic_radar_pullback
        "resonance" -> R.drawable.ic_radar_resonance
        "breakout" -> R.drawable.ic_radar_breakout
        "panic" -> R.drawable.ic_radar_panic
        "extreme" -> R.drawable.ic_radar_extreme
        else -> R.drawable.ic_radar_emblem
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<Any> = emptyList()

        fun submit(v: List<Any>) {
            items = v
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size
        override fun getItemViewType(position: Int) = if (items[position] is Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((d * 4).toInt(), (d * 9).toInt(), 0, (d * 3).toInt())
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val icon = ImageView(parent.context).apply {
                    contentDescription = null
                    layoutParams = LinearLayout.LayoutParams((d * 17).toInt(), (d * 17).toInt())
                }
                val tv = TextView(parent.context).apply {
                    setTextColor(C_TEXT)
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding((d * 7).toInt(), 0, 0, 0)
                }
                row.addView(icon)
                row.addView(tv)
                return HeadVH(row, icon, tv)
            }
            // 一行四列塞不下：屏幕上「持+3.00%」需要 60dp，四列分下来每列只剩 55dp，
            // 结果全被省略号吃掉（截图里 `持+3.0...价-0.6...背+3...`）。
            // 改成两行式：上面「币名 + 背离」，下面「持仓 / 价格」。
            // 背离度本来就是这一列的重点，给它大字号靠右；持仓和价格是依据，缩小放第二行。
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((d * 6).toInt(), (d * 7).toInt(), (d * 6).toInt(), (d * 7).toInt())
                setBackgroundResource(R.drawable.bg_radar_row)
                // 必须给 itemView 显式 MATCH_PARENT。
                // RecyclerView 对没有 LayoutParams 的 itemView 用 generateDefaultLayoutParams()，
                // 那是 WRAP_CONTENT —— 整行只有内容那么宽，右边一大片空白，
                // 里面 sym 的 weight=1 也没有剩余空间可分配。
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val top = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val sym = TextView(parent.context).apply {
                setTextColor(C_TEXT)
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val divTv = TextView(parent.context).apply {
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                // 固定最小宽度：数值长短不一时右边缘不会左右跳
                minWidth = (d * 64).toInt()
                gravity = Gravity.END
            }
            top.addView(sym)
            top.addView(divTv)

            val detail = TextView(parent.context).apply {
                textSize = 10.5f
                setPadding(0, (d * 2).toInt(), 0, 0)
                maxLines = 1
            }
            // 必须显式给 MATCH_PARENT：addView 不带 params 时默认 WRAP_CONTENT，
            // 父容器宽度只等于内容宽度，sym 的 weight=1 就没有「剩余空间」可分，
            // 结果币名和背离值挤在左边，右半屏全空。
            card.addView(top, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            card.addView(detail, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            return RowVH(card, sym, divTv, detail)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val it = items[position]
            if (it is Header) {
                // 标题原本写全量条数，列表却只渲染前 8 条，数字和可见行数对不上。
                // 超过上限时写明「显示 N / 共 M」，用户才知道剩下的在原榜单里。
                val head = holder as HeadVH
                head.icon.setImageResource(it.iconRes)
                head.tv.text = if (it.total > it.shown) {
                    "${it.title}（显示 ${it.shown} / 共 ${it.total}）"
                } else {
                    "${it.title}（${it.total}）"
                }
                return
            }
            val sig = it as DivergenceApi.Sig
            val h = holder as RowVH
            h.sym.text = sig.sym
            h.div.text = fmtDiv(sig.div)
            h.div.setTextColor(if (sig.div >= 0) C_UP else C_DOWN)
            h.detail.text = detailText(sig)
        }
    }

    /** 第二行：持仓与价格各自按符号上色 */
    private fun detailText(sig: DivergenceApi.Sig): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        fun add(label: String, v: Double) {
            val st = sb.length
            sb.append("$label ${String.format(java.util.Locale.US, "%+.2f%%", v)}")
            sb.setSpan(
                android.text.style.ForegroundColorSpan(if (v >= 0) C_UP else C_DOWN),
                st, sb.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        add("持仓", sig.oi)
        sb.append("　　")
        add("价格", sig.px)
        return sb
    }

    private class HeadVH(
        view: LinearLayout,
        val icon: ImageView,
        val tv: TextView
    ) : RecyclerView.ViewHolder(view)

    private class RowVH(
        view: LinearLayout,
        val sym: TextView,
        val div: TextView,
        val detail: TextView
    ) : RecyclerView.ViewHolder(view)

    private companion object {
        const val AUTO_MS = 120_000L
        const val MAX_PER_GROUP = 8
    }

    /** 阈值展示用：去掉多余的 0，0.10 → 0.1 */
    private fun fmt2a(v: Double) = if (v == v.toInt().toDouble())
        v.toInt().toString() else String.format(java.util.Locale.US, "%.2f", v)

    /** 短周期背离常小于 1，用两位；大到两位数时一位就够，省宽度 */
    private fun fmtDiv(v: Double) = String.format(
        java.util.Locale.US, if (abs(v) < 10) "%+.2f" else "%+.1f", v
    )
}
