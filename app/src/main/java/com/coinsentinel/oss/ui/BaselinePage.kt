package com.coinsentinel.oss.ui

import com.coinsentinel.oss.core.Palette
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.net.BaselineApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 历史基准：把服务器刚上传的 4 年归档数据变成 App 里能看见的判断。
 *
 * 和情绪面板一样做成覆盖层：这是低频、看一眼就走的基准信息，不占常驻 tab。
 * 展示原则沿用雷达：**没有数据就写「—」**，不把 null 渲染成 0，
 * 也不把「归档覆盖期」当成「数据更新到今天」——两者之间本来就有断档。
 */
class BaselinePage(act: MainActivity) : com.coinsentinel.oss.core.PageController(act) {

    private val cCard = Palette.CARD

    private val coins = listOf("BTC", "ETH", "BNB", "SOL", "XRP", "DOGE", "ADA", "LINK")
    private var symbol = "BTCUSDT"
    private var loading = false

    /** 请求序号：切换币种时作废旧请求，晚到的响应直接丢弃（高亮与数据必须一致） */
    private var loadSeq = 0

    private lateinit var status: TextView
    private lateinit var body: LinearLayout

    override fun show() {
        alive = true
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
        }
        col.addView(TextView(act).apply {
            text = "📊 历史基准 · 归档数据"
            setTextColor(cGold)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })
        // 副标题行：左侧说明文字，右侧「ⓘ 说明」「⟳ 刷新」显式入口
        val subRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        subRow.addView(TextView(act).apply {
            text = "当前 5m 变化 vs 2017–2026 历史分布（点击币种切换）"
            setTextColor(cFaint)
            textSize = 10f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        subRow.addView(actionLink("ⓘ 说明") { showHelp() })
        subRow.addView(actionLink("⟳ 刷新") { if (!loading) load() })
        col.addView(subRow)

        val chips = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val sc = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        // 8 个币一行放不下，用横向滚动而不是换行占掉两行高度
        for (c in coins) {
            val tv = TextView(act).apply {
                text = c
                textSize = 11f
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = act.getDrawable(R.drawable.bg_chip)
                setOnClickListener {
                    // 重复点同一个币不该再发一轮请求（数据没变，只是浪费了加载态）
                    if (symbol == c + "USDT") return@setOnClickListener
                    symbol = c + "USDT"
                    highlightChip(chips, c)
                    // 加载中也允许切换：否则「高亮 SOL 却显示 ETH」，且再点 SOL 被同币拦截
                    // 永远加载不到。loading 复位放行新请求，旧响应由 loadSeq 序号丢弃
                    loading = false
                    load()
                }
            }
            chips.addView(tv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
        // 初始态：BTC 是当前选中项，进入页面就要能看出在看谁
        highlightChip(chips, "BTC")
        col.addView(sc, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        status = TextView(act).apply {
            setTextColor(cDim)
            textSize = 10.5f
            setPadding(0, dp(8), 0, dp(4))
            text = "加载中…"
            setOnClickListener { if (!loading) load() }
        }
        col.addView(status)

        body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val sv = ScrollView(act).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        col.addView(sv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (act.resources.displayMetrics.heightPixels * 0.78).toInt()))

        val dlg = AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
        dialog = dlg
        // 先挂监听再 show：一旦关闭就置 alive=false，之后晚到的 BaselineApi 回调不再写视图
        dlg.setOnDismissListener {
            alive = false
            if (dialog === dlg) dialog = null
        }
        dlg.show()

        load()
    }


    private fun load() {
        if (loading) return
        loading = true
        val seq = ++loadSeq
        status.text = "$symbol 加载中…"
        BaselineApi.fetch(symbol, "all") { b, err ->
            act.runOnUiThread {
                // 页面已关闭：回调闭包还持有 Activity，任何写视图都可能碰到已 detach 的树
                if (!alive) return@runOnUiThread
                // 切币后晚到的旧响应：丢弃——否则高亮 SOL 却渲染 ETH，且再点 SOL 被同币拦截
                if (seq != loadSeq) return@runOnUiThread
                loading = false
                if (b == null) {
                    // 失败不清空：上一次的结果比空白有用，只要标明是旧的
                    status.text = "刷新失败：${err ?: "未知错误"}" +
                        if (body.childCount > 0) "（下面是上一次的结果）" else ""
                    return@runOnUiThread
                }
                render(b)
            }
        }
    }

    /** 币种 chip 高亮：选中金色加粗，未选回蓝色——之前点击没有视觉反馈，不知道当前在看哪个币 */
    private fun highlightChip(chips: LinearLayout, current: String) {
        for (i in 0 until chips.childCount) {
            val tv = chips.getChildAt(i) as? TextView ?: continue
            val on = tv.text.toString() == current
            tv.setTextColor(if (on) cGold else cBlue)
            tv.setTypeface(tv.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }


    /** 名词解释：P10/P50/P90、历史分位与各项指标到底意味着什么 */
    private fun showHelp() {
        Glossary.show(act, "📊 历史基准说明", listOf(
            "P10 / P50 / P90（分位数）" to "把归档库里的历史数据从小到大排队：P50 是排在正中间的值（中位数，一半样本比它小）；P10 是排在 10% 位置的值（90% 的样本比它大，代表「极端平静」一侧）；P90 是排在 90% 位置的值（只有 10% 的样本比它大，代表「极端剧烈」一侧）。比最大/最小值稳健，不会被个别极端行情带偏。",
            "历史分位（当前判断卡）" to "当前 5 分钟持仓变化在同口径历史数据里排百分之几。例如 95 表示历史上只有 5% 的时点比现在更剧烈——越接近 100 越剧烈，越接近 0 越平静。它是排名位置，不是涨跌幅，所以显示成「88.7 / 100」而不是「+88.7%」。",
            "1h 收益分布" to "每小时 K 线涨跌幅的分布。用来回答「一小时波动多少算正常」：落在 P10–P90 之间是常态，超出 P90 属于历史级别的剧烈小时。",
            "1h 振幅分布" to "每小时（最高−最低）/最低的分布，衡量小时内上下扫动的幅度，对插针行情比收益率更敏感。",
            "5m 持仓变化分布" to "每 5 分钟合约持仓量变化率的分布。持仓快速增加往往伴随趋势行情启动，快速减少是平仓/去杠杆。",
            "资金费率分布" to "永续合约资金费率的分布。费率是多空双方定期结算的费用：持续为正说明多头付费（多头拥挤），持续为负说明空头付费；极端费率常出现在单边行情尾声。",
            "样本数（n）" to "参与统计的数据点个数。样本太少（几十个点）的分布参考意义有限；本页数据来自服务器归档库：K 线自 2017 年起，持仓与资金费率约 4 年。",
            "归档库与实时库断档" to "历史数据来自服务器归档库，与实时行情库时间不完全连续，因此页面只做「当前值 vs 历史分布」的同口径横向比对，不把两边拼成连续曲线。"
        ), footer = "「—」表示该项没有数据（未采集或样本不足），不是数值为 0。")
    }

    private fun render(b: BaselineApi.Baseline) {
        body.removeAllViews()
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        status.text = "${b.symbol} · 更新于 $t · 历史窗口 ${windowLabel(b.window)}"

        val cur = b.current
        body.addView(card("当前判断（服务端同口径比对）") { box ->
            if (cur == null || !cur.ok) {
                box.addView(line(cur?.reason ?: "服务端未返回实时判断", cDim, 12f))
            } else {
                val j = cur.judgement ?: "—"
                val extreme = j.contains("极端")
                box.addView(line(j, if (extreme) cGold else cText, 14f, true))
                box.addView(line("持仓 5m 变化  ${pct(cur.oiChg5mPct)}", cText))
                // 分位数是排名，不是涨跌幅：不能带正号、不能加 %，否则会和上一行
                // 「持仓 5m 变化」混成同一个量纲（用户看到的「+88.7%」像涨幅）
                box.addView(line("历史分位  ${percentile(cur.oiPercentile)}（0=最平静，100=最剧烈）", cBlue, 11f))
                box.addView(line("价格 5m 变化  ${pct(cur.pxChg5mPct)}（仅展示，不参与分位）", cDim, 10.5f))
                // 判断取样时间：分位是「此刻 vs 历史」，不标明时刻会误读成随历史窗口更新
                if (cur.ts > 0L) {
                    box.addView(line(
                        "判断时间 " + SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(cur.ts)),
                        cFaint, 10f
                    ))
                }
            }
        })

        body.addView(card("1h 收益分布 · ${b.klineBars} 根") { box ->
            box.addView(dist(b.ret))
            box.addView(rangeLine(b.ret))
            box.addView(line("覆盖 ${span(b.klineFrom, b.klineTo)}", cFaint, 10f))
        })

        body.addView(card("1h 振幅分布（高−低）/低") { box ->
            box.addView(dist(b.range))
            box.addView(rangeLine(b.range))
            box.addView(line("覆盖 ${span(b.klineFrom, b.klineTo)}", cFaint, 10f))
        })

        body.addView(card("5m 持仓变化分布 · ${b.oiPoints} 点") { box ->
            box.addView(dist(b.oiChg))
            box.addView(rangeLine(b.oiChg))
            box.addView(line("覆盖 ${span(b.oiFrom, b.oiTo)}", cFaint, 10f))
        })

        body.addView(card("资金费率分布 · ${b.fundingPoints} 点") { box ->
            box.addView(line(
                "p10 ${rate(b.fundingRate.p10)}   p50 ${rate(b.fundingRate.p50)}   p90 ${rate(b.fundingRate.p90)}" +
                    if (b.fundingRate.n > 0) "   · ${b.fundingRate.n} 样本" else "",
                cText
            ))
            // 费率用 4 位小数的专用格式，min/max 也要补上（之前解析了但没展示）
            box.addView(line(
                "最小 ${rate(b.fundingRate.min)}   最大 ${rate(b.fundingRate.max)}",
                cFaint, 10f
            ))
        })

        body.addView(TextView(act).apply {
            text = b.note + "\n归档库与实时库时间不连续，判断只做同口径横向比对，不拼接变化率。"
            setTextColor(cFaint)
            textSize = 10f
            setPadding(dp(2), dp(10), dp(2), dp(8))
        })
    }

    private fun dist(q: BaselineApi.Q): TextView = line(
        "p10 ${pct(q.p10)}    p50 ${pct(q.p50)}    p90 ${pct(q.p90)}" +
            if (q.n > 0) "   · ${q.n} 样本" else "",
        cText
    )

    /** 分布的最小/最大值行：服务端早已下发 min/max，之前没有展示 */
    private fun rangeLine(q: BaselineApi.Q): TextView = line(
        "最小 ${pct(q.min)}    最大 ${pct(q.max)}",
        cFaint, 10f
    )

    private fun pct(v: Double?, digits: Int = 3): String = if (v == null) "—" else
        java.lang.String.format(Locale.US, "%+." + digits + "f%%", v)

    /** 分位数（0–100）：表示排名位置，不是涨跌幅，所以不带正号也不带 % */
    private fun percentile(v: Double?): String = if (v == null) "—" else
        java.lang.String.format(Locale.US, "%.1f / 100", v)

    /** 接口的窗口代号转成人话（all/1y/90d…） */
    private fun windowLabel(w: String): String = when (w) {
        "7d" -> "近 7 天"
        "30d" -> "近 30 天"
        "90d" -> "近 90 天"
        "1y" -> "近 1 年"
        "all" -> "全部历史"
        else -> w
    }

    private fun rate(v: Double?): String = if (v == null) "—" else
        java.lang.String.format(Locale.US, "%+.4f%%", v * 100.0)

    private fun span(from: Long?, to: Long?): String {
        if (from == null || to == null) return "—"
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return f.format(Date(from)) + " ~ " + f.format(Date(to))
    }

    private fun line(text: String, color: Int, size: Float = 11.5f, bold: Boolean = false): TextView =
        TextView(act).apply {
            this.text = text
            setTextColor(color)
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(3))
        }

    private fun card(title: String, build: (LinearLayout) -> Unit): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(cCard)
                setStroke(1, Palette.CARD_STROKE)
            }
        }
        val wrap = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        wrap.addView(TextView(act).apply {
            text = title
            setTextColor(cDim)
            textSize = 10.5f
            setPadding(dp(2), 0, 0, dp(4))
        })
        build(box)
        wrap.addView(box)
        return wrap
    }
}
