package com.coinsentinel.oss.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * 迷你走势线：把**固定槽位**的价格序列画成一条细折线。
 *
 * 横轴是槽位（每个槽 = 一个采样周期），不是「第几个点」：
 * 调用方按时间桶把价格放进对应槽位，没有数据的槽填 [Float.NaN]。
 * 这样冷启动只有 2 个桶时，线只出现在最右侧两格，而不是把 2 个点拉伸到
 * 整张卡片宽度——后者会把「3 秒的波动」画成「48 分钟的趋势」，属于假图。
 *
 * 断点语义：NaN 表示该槽没有采样（App 未运行 / 该币长时间无成交），
 * 路径在这里断开，不做跨断点的直线连接。
 *
 * 布局语义（v2.12.2）：本视图作为**卡片背景**铺满整张卡（match_parent × match_parent），
 * 纵向幅度 = 卡片高度而不是原来 18dp 的窄条，走势形状一眼可见；
 * 绘制区域按 View 的 padding 内缩（避开卡片圆角与左右半圆凹口）。
 *
 * 少于 2 个有效点时不画（一个点没有趋势可言）。
 */
class SparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 末点半径：直径 2dp，给「当前值」一个锚点 */
    private val dotRadius = 1f * density

    /** 上下左右留白，避免线宽与末点被 View 边界裁掉 */
    private val pad = 2f * density

    private val path = Path()
    private var values: FloatArray = EMPTY

    fun setValues(v: FloatArray, color: Int) {
        values = v
        paint.color = color
        dotPaint.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val v = values
        // 尊重 View padding：背景层要避开卡片圆角与左右凹口
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val w = (width - paddingRight).toFloat() - left
        val h = (height - paddingBottom).toFloat() - top
        if (v.size < 2 || w <= 0f || h <= 0f) return

        // 只统计有值的槽：NaN 参与 min/max 会让整条线错位
        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        var valid = 0
        var onlyIdx = -1
        for (i in v.indices) {
            val x = v[i]
            if (x.isNaN()) continue
            if (x < min) min = x
            if (x > max) max = x
            valid++
            onlyIdx = i
        }
        if (valid == 0) return

        // 横纵都留白：末点圆点半径 1dp，贴着左右边界会被 View 裁掉一半
        val inner = (h - 2f * pad).coerceAtLeast(1f)
        val step = (w - 2f * pad).coerceAtLeast(1f) / (v.size - 1)
        // 全部同价（横盘）：画在垂直居中，而不是贴着底边——贴底看起来像"跌到最低"
        val flat = max - min <= 1e-9f
        val span = if (flat) 1f else (max - min)

        fun xAt(i: Int): Float = left + pad + i * step
        fun yAt(value: Float): Float =
            if (flat) top + h / 2f else top + h - pad - ((value - min) / span) * inner

        // 只有一个有效槽（刚启动/刚切周期）：画一个点标出当前位置，
        // 比整张空白强，也不会像旧实现那样把 1 个点画成一条不存在的趋势
        if (valid == 1) {
            canvas.drawCircle(xAt(onlyIdx), yAt(v[onlyIdx]), dotRadius, dotPaint)
            return
        }

        path.reset()
        var started = false
        var lastX = 0f
        var lastY = 0f
        for (i in v.indices) {
            val value = v[i]
            if (value.isNaN()) {
                // 断点：结束当前段，下一个有效点重新 moveTo
                started = false
                continue
            }
            val x = xAt(i)
            val y = yAt(value)
            if (started) path.lineTo(x, y) else {
                path.moveTo(x, y)
                started = true
            }
            lastX = x
            lastY = y
        }
        canvas.drawPath(path, paint)
        canvas.drawCircle(lastX, lastY, dotRadius, dotPaint)
    }

    private companion object {
        val EMPTY = FloatArray(0)
    }
}
