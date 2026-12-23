package com.coinsentinel.oss.core

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R

/**
 * UI 组件库（重构 P2 公共层）：卡片、两列行、详情弹窗。
 *
 * 为什么收编：加密货币「市场洞察」曾各写一套卡片（bg_card、17f 粗值、
 * 10.5f 副文、70% 屏高），样式漂移后才被要求「同款 UI」。统一由 UiKit 出件，
 * 页面只填数据，不再各自拼卡片——这是详情页一致性的结构保证。
 */
object UiKit {

    /** 一张指标卡（标题 + 主值 + 副文），与市场洞察同款版式 */
    data class MetricCard(val root: LinearLayout, val value: TextView, val sub: TextView)

    fun cardRoot(act: MainActivity, dp: (Int) -> Int): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_card)
        setPadding(dp(13), dp(12), dp(13), dp(12))
    }

    fun metricCard(
        act: MainActivity,
        dp: (Int) -> Int,
        title: String,
        titleColor: Int = Palette.INK3,
        valueColor: Int = Palette.INK,
        subColor: Int = Palette.INK2
    ): MetricCard {
        val root = cardRoot(act, dp)
        val t = TextView(act).apply {
            text = title
            textSize = 10.5f
            setTextColor(titleColor)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val v = TextView(act).apply {
            textSize = 17f
            setTextColor(valueColor)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val s = TextView(act).apply {
            textSize = 10.5f
            setTextColor(subColor)
            setPadding(0, dp(2), 0, 0)
        }
        root.addView(t)
        root.addView(v)
        root.addView(s)
        return MetricCard(root, v, s)
    }

    /** 两张卡等宽并排（市场洞察的 row2 同款） */
    fun row2(act: MainActivity, dp: (Int) -> Int, a: LinearLayout, b: LinearLayout): LinearLayout =
        LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(a, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(8) })
            addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

    /**
     * 详情弹窗：与「市场洞察」同一套外框（DialogTheme + ScrollView + 70% 屏高）。
     *
     * @param build 在内容列里填卡片（价格卡 / row2(指标卡) 等），由调用方决定内容
     */
    fun detailDialog(
        act: MainActivity,
        title: String,
        build: (LinearLayout) -> Unit
    ): AlertDialog {
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            val d = act.resources.displayMetrics.density
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
        }
        build(col)
        val sv = ScrollView(act).apply {
            addView(col, ViewGroup.LayoutParams(-1, -2))
            isVerticalScrollBarEnabled = false
        }
        val holder = FrameLayout(act)
        val d = act.resources.displayMetrics.density
        val h = (act.resources.displayMetrics.heightPixels * 0.70f).toInt()
            .coerceIn((300 * d).toInt(), (560 * d).toInt())
        holder.addView(sv, FrameLayout.LayoutParams(-1, h))
        return AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle(title)
            .setView(holder)
            .setNegativeButton("关闭", null)
            .create()
    }

    /** 状态行（更新于/刷新失败共用）：失败时变红，避免旧数据被误读成已更新 */
    fun statusText(act: MainActivity, text: String, failed: Boolean): TextView = TextView(act).apply {
        this.text = text
        textSize = 11f
        setTextColor(if (failed) Palette.DOWN else Palette.INK2)
        gravity = Gravity.CENTER_VERTICAL
    }

    // ── 代码构建页面的基础件 ───────────────────────────────────────────
    //
    // 审计前各覆盖层页面
    // 各自实现了 card / kv / metric / row / weight，多个版本在圆角、
    // 内边距、字号上互不相同（kv 有 10.5f / 11f 两版，metric 标签有 10f / 10.5f 两版）。
    // 新增页面时「抄哪一份」没有答案，视觉必然继续漂移。
    // 这里补齐成唯一实现：页面只填数据，不再各自拼。

    /**
     * 分区卡片：圆角底 + 描边 + 顶部标题。
     *
     * @param build 在卡片内容列里填行；省略则返回一个空卡片，由调用方自己 addView
     */
    fun card(
        act: MainActivity,
        dp: (Int) -> Int,
        title: String,
        titleColor: Int = Palette.ACCENT,
        build: (LinearLayout) -> Unit = {}
    ): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(11).toFloat()
            setColor(Palette.CARD)
            setStroke(dp(1), Palette.CARD_STROKE)
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(TextView(act).apply {
            text = title
            textSize = 12f
            setTextColor(titleColor)
            setTypeface(typeface, Typeface.BOLD)
        })
        build(this)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    /** 横向行（两列并排的容器） */
    fun row(act: MainActivity, dp: (Int) -> Int): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, 0)
    }

    /** 等分权重布局参数（配合 [row] 使用） */
    fun weight(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    /** 指标块：上小标签 + 下大数值 */
    fun metric(
        act: MainActivity,
        label: String,
        value: String,
        color: Int = Palette.INK
    ): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(act).apply {
            text = label
            textSize = 11f
            setTextColor(Palette.INK3)
        })
        addView(TextView(act).apply {
            text = value
            textSize = 14f
            setTextColor(color)
            setTypeface(typeface, Typeface.BOLD)
        })
    }

    /** 键值行：「键：值」单行文本 */
    fun kv(act: MainActivity, dp: (Int) -> Int, k: String, v: String, color: Int = Palette.INK2): TextView =
        TextView(act).apply {
            text = "$k：$v"
            textSize = 11f
            setTextColor(color)
            setPadding(0, dp(3), 0, 0)
        }
}