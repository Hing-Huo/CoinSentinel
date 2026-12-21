package com.coinsentinel.oss.feature.market

import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.net.Insight
import com.coinsentinel.oss.net.InsightApi
import com.coinsentinel.oss.service.TickerBus

/**
 * 市场洞察（精简版）：只保留价格（现价 + 24h 涨跌幅）、币安持仓量、资金费率（含年化）。
 * 盘口、多空、主动买卖、短期风险、持仓量变化均不在此页面。
 */
class InsightDialog(private val act: MainActivity) {

    private val ui = Handler(Looper.getMainLooper())

    fun show(symbol: String) = with(act) {
        fun cardRoot(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(px(13), px(12), px(13), px(12))
        }

        fun metricCard(title: String): Triple<LinearLayout, TextView, TextView> {
            val root = cardRoot()
            val t = TextView(this).apply {
                text = title
                textSize = 10.5f
                setTextColor(C_FAINT)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val v = TextView(this).apply {
                textSize = 17f
                setTextColor(C_TEXT)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, px(3), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val sub = TextView(this).apply {
                textSize = 10.5f
                setTextColor(C_DIM)
                setPadding(0, px(2), 0, 0)
                maxLines = 2
            }
            root.addView(t)
            root.addView(v)
            root.addView(sub)
            return Triple(root, v, sub)
        }

        // 价格卡
        val priceText = TextView(this).apply {
            textSize = 23f
            setTextColor(C_TEXT)
            setTypeface(typeface, Typeface.BOLD)
            text = "--"
        }
        val changeText = TextView(this).apply {
            textSize = 15f
            setTextColor(C_DIM)
            setTypeface(typeface, Typeface.BOLD)
            text = ""
        }
        val priceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(priceText, LinearLayout.LayoutParams(-2, -2))
            addView(changeText, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(10) })
        }
        val priceCard = cardRoot().apply {
            addView(priceRow, LinearLayout.LayoutParams(-1, -2))
        }

        // 持仓量 / 资金费率
        val (oiRoot, oiValue, oiSub) = metricCard("持仓量 · 币安")
        val (fundRoot, fundValue, fundSub) = metricCard("资金费率")
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(oiRoot, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
            addView(fundRoot, LinearLayout.LayoutParams(0, -2, 1f))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(14))
            addView(priceCard, LinearLayout.LayoutParams(-1, -2))
            addView(row2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
        }

        val sv = ScrollView(this).apply {
            addView(col, ViewGroup.LayoutParams(-1, -2))
            isVerticalScrollBarEnabled = false
        }
        val holder = FrameLayout(this)
        val screenH = resources.displayMetrics.heightPixels
        holder.addView(
            sv,
            FrameLayout.LayoutParams(-1, (screenH * 0.55f).toInt().coerceIn(px(260), px(480)))
        )

        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("${pairText(symbol)} · 市场洞察")
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
        trackDialog(dialog)
        dialog.show()

        fun render(ins: Insight) {
            val tick = TickerBus.prices[symbol]
            val price = tick?.price ?: 0.0
            if (price > 0) {
                priceText.text = fmtNum(price)
                if (tick != null && tick.changePercent != 0.0) {
                    changeText.text = Fmt.f("%+.2f%%", tick.changePercent)
                    changeText.setTextColor(colorOfChange(tick.changePercent, Store.config.redUp))
                } else {
                    changeText.text = ""
                }
            } else {
                priceText.text = "--"
                changeText.text = ""
            }

            val oiUsd = ins.openInterestUsd
            oiValue.text = if (oiUsd > 0) fmtUsd(oiUsd) else "--"
            oiSub.text = if (ins.openInterest > 0) {
                "${fmtQty(ins.openInterest)} ${Fmt.base(symbol)}"
            } else {
                if (price > 0) "暂无持仓量数据" else "暂无行情"
            }

            if (ins.hasFunding) {
                fundValue.text = Fmt.f("%+.4f%%", ins.fundingRate)
                fundValue.setTextColor(
                    if (ins.fundingRate > 0.03 || ins.fundingRate < -0.03) C_GOLD else C_TEXT
                )
                fundSub.text = Fmt.f("年化 %+.1f%%", ins.fundingRate * 3 * 365)
            } else {
                fundValue.text = "--"
                fundValue.setTextColor(C_TEXT)
                fundSub.text = "暂无资金费率"
            }
        }

        var alive = true
        var task: Runnable? = null
        fun refresh() {
            if (!alive) return
            task?.let {
                ui.removeCallbacks(it)
                ui.postDelayed(it, 5000L)
            }
            InsightApi.fetch(symbol) { ins ->
                ui.post {
                    if (alive && dialog.isShowing) {
                        try { render(ins) } catch (e: Exception) {
                            android.util.Log.w("Insight", "render failed", e)
                        }
                    }
                }
            }
        }
        task = Runnable { refresh() }
        refresh()

        dialog.setOnDismissListener {
            alive = false
            task?.let { ui.removeCallbacks(it) }
            task = null
        }
    }
}
