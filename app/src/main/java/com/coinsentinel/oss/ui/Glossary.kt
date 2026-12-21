package com.coinsentinel.oss.ui

import com.coinsentinel.oss.core.Palette
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coinsentinel.oss.R

/**
 * 名词解释弹窗（事件 / 情绪 / 历史基准三个页面共用）。
 *
 * 为什么做成独立组件而不是每个页面各写一段 AlertDialog：
 * 三处的「术语金色加粗 + 解释灰字 + 可滚动」版式完全一致，
 * 各写一份只会像频道映射那样慢慢漂移。
 *
 * 文案由各页面自备——解释必须贴着页面上的实际口径写（例如 P10 的解释
 * 依赖「4 年归档」这个前提），集中到一处反而说不清。
 */
object Glossary {

    private val C_GOLD = Palette.ACCENT
    private val C_DIM = Palette.INK2
    private val C_TEXT = Palette.INK

    /**
     * @param entries 「术语 → 解释」对；按传入顺序展示
     * @param footer 可选的底部补充说明（小字灰），不需要传 null
     */
    fun show(ctx: Context, title: String, entries: List<Pair<String, String>>, footer: String? = null) {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (d * v).toInt()

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        col.addView(TextView(ctx).apply {
            text = title
            setTextColor(C_GOLD)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        for ((term, desc) in entries) {
            col.addView(TextView(ctx).apply {
                text = term
                setTextColor(C_TEXT)
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(7), 0, dp(1))
            })
            col.addView(TextView(ctx).apply {
                text = desc
                setTextColor(C_DIM)
                textSize = 11.5f
                setLineSpacing(dp(2).toFloat(), 1f)
            })
        }
        if (!footer.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = footer
                setTextColor(C_DIM)
                textSize = 10f
                setPadding(0, dp(10), 0, 0)
            })
        }

        val sv = ScrollView(ctx).apply { addView(col) }
        val h = (ctx.resources.displayMetrics.heightPixels * 0.72).toInt()
        val holder = android.widget.FrameLayout(ctx)
        holder.addView(sv, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, h
        ))
        AlertDialog.Builder(ctx, R.style.DialogTheme)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .show()
    }
}