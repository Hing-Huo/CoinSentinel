package com.coinsentinel.oss.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.coinsentinel.oss.R

/**
 * 极简分时走势图。
 *
 * 用 Canvas 直接画折线 + 底部半透明填充，不引任何图表库——
 * 本机网络访问不到 Google Maven，第三方图表库要么拉不下来、要么体积过大。
 *
 * 视觉规范（docs/ui-design-spec.md §五）：
 *  - 线宽 1.5dp（24dp 行内高度下 2dp 过粗，会压住走势细节）；
 *  - **行内模式不填充**；详情页可用 [setFilled] 打开 12% alpha 填充；
 *  - 末点只画一个 2dp 圆点，给"当前值"一个锚点；
 *  - 无坐标轴、无网格。
 */
class SparkView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private var values: DoubleArray? = null
    private var lineColor: Int = context.getColor(R.color.up)

    /** 是否画底部填充。行内（列表卡片）保持 false，详情页可 true。 */
    private var filled = false

    /**
     * 行内 sparkline 的建议高度（px），对应令牌 `@dimen/spark_h` = 24dp。
     *
     * 行内图是「词」不是「图」：24dp 才不挤压卡片的两行文字。调用方直接用它做
     * LayoutParams.height 即可，不要在布局里另写数值。
     */
    val inlineHeightPx: Int = resources.getDimensionPixelSize(R.dimen.spark_h)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = LINE_WIDTH_DP * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.up)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.up)
    }

    /** 末点半径：直径 2dp */
    private val dotRadius = DOT_DIAMETER_DP / 2f * density

    /** 留白，避免线宽与末点被 View 边界裁掉 */
    private val pad = PAD_DP * density

    private val linePath = Path()
    private val fillPath = Path()

    fun setData(v: DoubleArray, color: Int) {
        values = v
        lineColor = color
        linePaint.color = color
        // 同色 12% 不透明度做填充（仅 setFilled(true) 时绘制）
        fillPaint.color = (color and 0x00FFFFFF) or (FILL_ALPHA shl 24)
        dotPaint.color = color
        invalidate()
    }

    /**
     * 开关底部填充。
     *
     * 列表行内的 sparkline 不填充：填充会把整张卡片染成一块色，干扰数字阅读；
     * 详情页空间大，可用 12% alpha 的填充强调走势区间。
     */
    fun setFilled(on: Boolean) {
        if (filled == on) return
        filled = on
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val v = values
        val w = width.toFloat() - 2f * pad
        val h = height.toFloat() - 2f * pad
        if (v == null || v.size < 2 || w <= 0f || h <= 0f) return

        var min = v[0]
        var max = v[0]
        for (x in v) {
            if (x < min) min = x
            if (x > max) max = x
        }
        val span = (max - min).let { if (it <= 0.0) 1.0 else it }

        fun px(i: Int): Float = pad + w * (i.toFloat() / (v.size - 1))
        fun py(value: Double): Float = pad + h * (1.0 - ((value - min) / span)).toFloat()

        linePath.reset()
        linePath.moveTo(px(0), py(v[0]))
        for (i in 1 until v.size) linePath.lineTo(px(i), py(v[i]))

        if (filled) {
            fillPath.reset()
            fillPath.moveTo(px(0), py(v[0]))
            for (i in 1 until v.size) fillPath.lineTo(px(i), py(v[i]))
            fillPath.lineTo(px(v.size - 1), height - pad)
            fillPath.lineTo(px(0), height - pad)
            fillPath.close()
            canvas.drawPath(fillPath, fillPaint)
        }

        canvas.drawPath(linePath, linePaint)
        canvas.drawCircle(px(v.size - 1), py(v[v.size - 1]), dotRadius, dotPaint)
    }

    private companion object {
        /** 线宽（dp）：24dp 高的小图用 2dp 会糊成一团 */
        const val LINE_WIDTH_DP = 1.5f

        /** 末点直径（dp） */
        const val DOT_DIAMETER_DP = 2f

        /** 上下左右留白（dp） */
        const val PAD_DP = 2f

        /** 填充不透明度：0x1F ≈ 12% */
        const val FILL_ALPHA = 0x1F
    }
}