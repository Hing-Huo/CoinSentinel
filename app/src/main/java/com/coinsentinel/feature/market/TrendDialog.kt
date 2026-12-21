package com.coinsentinel.feature.market

import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.data.Fmt
import com.coinsentinel.data.Store
import com.coinsentinel.engine.Backtest
import com.coinsentinel.net.KlineApi
import com.coinsentinel.ui.CandleView

/**
 * 走势弹窗（仅 K 线）。
 *
 * 2026-12-16 精简：原「分时 / K 线」两页签，删除分时图、只保留 K 线。
 * 打开即直接拉 K 线并启动 3 秒尾部刷新，不再需要切页签。
 * 原分时视图附带的 1h/4h/24h 涨跌、区间、资金费率行随分时一并移除。
 */
class TrendDialog(private val act: MainActivity) {

    fun show(symbol: String) = with(act) {
        val p = px(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, px(8), p, px(4))
            minimumHeight = px(360)
        }

        val candleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(candleBox, LinearLayout.LayoutParams(-1, -2))

        // ---------------- K 线 ----------------
        val candleView = CandleView(this)
        candleBox.addView(candleView, LinearLayout.LayoutParams(-1, px(250)))
        val periodRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(6), 0, 0)
        }
        candleBox.addView(periodRow, LinearLayout.LayoutParams(-1, px(32)))
        val channelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(4), 0, 0)
        }
        candleBox.addView(channelRow, LinearLayout.LayoutParams(-1, px(32)))

        val tvLegend = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(C_DIM)
            setPadding(px(2), px(6), 0, 0)
        }
        candleBox.addView(tvLegend)

        var interval = "5m"
        var chBars = 20
        val candleCache = HashMap<String, List<Backtest.Candle>>()

        fun chip(text: String, on: Boolean): TextView = TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(if (on) C_GOLD else C_DIM)
            background = ContextCompat.getDrawable(
                this@with,
                if (on) R.drawable.bg_chip else R.drawable.bg_input
            )
        }

        fun addChip(row: LinearLayout, text: String, on: Boolean, onClick: () -> Unit) {
            val c = chip(text, on)
            c.setOnClickListener { onClick() }
            row.addView(
                c,
                LinearLayout.LayoutParams(0, -1, 1f).apply {
                    marginStart = px(2)
                    marginEnd = px(2)
                }
            )
        }

        // 图表当前持有的数据（已收盘柱 + 正在走的那根）
        var chartData: List<Backtest.Candle> = emptyList()

        fun applyKline(list: List<Backtest.Candle>, reset: Boolean = true) {
            chartData = list
            val redUp = Store.config.redUp
            if (reset) {
                candleView.setData(
                    list,
                    KlineApi.intervalSec(interval),
                    chBars,
                    if (redUp) C_UP else C_DOWN,
                    if (redUp) C_DOWN else C_UP
                )
            } else {
                // 尾部刷新：不重置视窗，否则用户拖动看历史时会被每 3 秒拽回最新
                candleView.updateTail(list, chBars)
            }
            val ch = candleView.lastChannel()
            tvLegend.text = when {
                chBars <= 0 -> "唐奇安通道已关闭\n点按看单根 · 双指缩放 · 拖动看历史"
                // 最后一根没有通道值 = 样本不足，说清需要多少根，别只写「无」
                ch == null -> "唐奇安 $chBars 根：样本不足（至少 ${chBars + 1} 根）"
                else -> "唐奇安 $chBars 根 · 上轨 ${Fmt.priceSmart(ch.first)} · 下轨 ${Fmt.priceSmart(ch.second)}\n点按看单根 · 双指缩放 · 拖动看历史"
            }
        }

        /**
         * 把实时拉到的尾部并进当前数据。
         *
         * 服务端返回的最后一根是**未收盘**的，它的 close/high/low 每秒都在变。
         * 只替换 t 相同的最后一根，或者跨周期时追加一根，不整表重建——
         * 整表重建会让 setData 重置视窗。
         */
        fun applyTail(tail: List<Backtest.Candle>) {
            if (tail.isEmpty()) return
            val cur = chartData
            if (cur.isEmpty()) {
                applyKline(tail)
                return
            }
            val out = cur.toMutableList()
            for (t in tail) {
                if (out.isNotEmpty() && out.last().t == t.t) {
                    out[out.size - 1] = t
                } else if (t.t > out.last().t) {
                    out.add(t)
                }
            }
            applyKline(out, reset = false)
        }

        // 该币在币安的市场：美股代币（SNDKUSDT 等）只在合约上市，
        // 现货 K 线接口会返回 -1121；KlineApi 会按这里给的首选市场自动回退另一侧。
        val preferFutures = Store.isFutures(symbol)

        // 每 3 秒只拉最近 2 根（几百字节），让「正在走的那根」跟着现价动。
        val tailTick = object : Runnable {
            override fun run() {
                KlineApi.fetchTail(symbol, interval, 2, preferFutures) { applyTail(it) }
                ui.postDelayed(this, 3000)
            }
        }

        fun loadKline() {
            val req = interval
            candleCache[req]?.let {
                applyKline(it)
                // 缓存里同样没有「正在走的那根」，切回已看过的周期也要补
                KlineApi.fetchTail(symbol, req, 2, preferFutures) { tail -> applyTail(tail) }
                return
            }
            // 新周期还没数据时先清空，不能把上一个周期的蜡烛留在屏幕上
            candleView.clear()
            tvLegend.text = "正在拉取 $req K 线…"
            KlineApi.fetchChartCandles(symbol, 1000, req, preferFutures) { list ->
                // 用户可能已经切了周期，晚到的响应不能覆盖当前视图
                if (interval != req) return@fetchChartCandles
                if (list.isEmpty()) {
                    tvLegend.text = "取不到 K 线（现货/合约均无该交易对，或网络异常）"
                    return@fetchChartCandles
                }
                candleCache[req] = list
                applyKline(list)
                // 立刻补上「正在走的那根」：fetchChartCandles 走缓存，会剔除未收盘柱
                KlineApi.fetchTail(symbol, req, 2, preferFutures) { applyTail(it) }
            }
        }

        val periodSpecs = listOf("5m" to "5 分", "15m" to "15 分", "1h" to "1 时", "4h" to "4 时")
        fun renderPeriods() {
            periodRow.removeAllViews()
            for ((iv, label) in periodSpecs) {
                addChip(periodRow, label, interval == iv) {
                    // 点已经选中的周期 = 重试。断网恢复后，这是用户唯一能
                    // 重新触发拉取的动作；直接 return 会让人以为「网络好了也没用」
                    if (interval != iv) {
                        interval = iv
                        renderPeriods()
                    }
                    loadKline()
                }
            }
        }

        fun renderChannels() {
            channelRow.removeAllViews()
            addChip(channelRow, "通道 20", chBars == 20) {
                if (chBars == 20) return@addChip
                chBars = 20
                renderChannels()
                candleCache[interval]?.let { applyKline(it) } ?: loadKline()
            }
            addChip(channelRow, "通道 55", chBars == 55) {
                if (chBars == 55) return@addChip
                chBars = 55
                renderChannels()
                candleCache[interval]?.let { applyKline(it) } ?: loadKline()
            }
            addChip(channelRow, "无通道", chBars == 0) {
                if (chBars == 0) return@addChip
                chBars = 0
                renderChannels()
                candleCache[interval]?.let { applyKline(it) } ?: loadKline()
            }
        }

        renderPeriods()
        renderChannels()

        val scroll = ScrollView(this).apply { addView(root) }
        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("$symbol · K 线")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .show()
        trackDialog(dialog)

        // 弹窗关掉必须停掉尾部刷新，否则 Handler 会一直跑（持有 Activity 的引用）
        dialog.setOnDismissListener { ui.removeCallbacks(tailTick) }

        // 打开即加载 K 线并启动尾部刷新（原分时页签已删除）
        loadKline()
        ui.removeCallbacks(tailTick)
        ui.postDelayed(tailTick, 3000)
    }
}
