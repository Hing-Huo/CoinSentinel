package com.coinsentinel.oss.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import com.coinsentinel.oss.R

/**
 * 票券式卡片容器：圆角矩形 + 左右中段半圆凹口 + 细描边。
 *
 * 凹口用 EvenOdd 填充实现：圆与矩形重叠的那一半被挖空，
 * 圆形落在卡片外的另一半不参与绘制；描边时先 clipRect 到卡片范围，
 * 凹口边缘的描边只会画在卡片内，不会多出半圈弧线。
 *
 * 颜色可运行时切换（焦点卡换描边/底色），不需要换 drawable。
 */
class TicketCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val rect = RectF()

    var cardColor: Int = ContextCompat.getColor(context, R.color.fusion_card)
        set(v) {
            field = v
            fill.color = v
            invalidate()
        }

    var strokeColor: Int = ContextCompat.getColor(context, R.color.fusion_line)
        set(v) {
            field = v
            stroke.color = v
            invalidate()
        }

    var strokeWidthPx: Float = resources.displayMetrics.density
        set(v) {
            field = v
            stroke.strokeWidth = v
            invalidate()
        }

    var cornerRadiusPx: Float = resources.displayMetrics.density * 6f
        set(v) {
            field = v
            invalidate()
        }

    var notchRadiusPx: Float = resources.displayMetrics.density * 5f
        set(v) {
            field = v
            invalidate()
        }

    /** 凹口中心在卡片高度中的相对位置（0..1） */
    var notchRatio: Float = 0.56f
        set(v) {
            field = v
            invalidate()
        }

    init {
        setWillNotDraw(false)
        fill.color = cardColor
        stroke.color = strokeColor
        stroke.strokeWidth = strokeWidthPx
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        path.reset()
        rect.set(0f, 0f, w, h)
        path.addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        val cy = h * notchRatio
        path.addCircle(0f, cy, notchRadiusPx, Path.Direction.CW)
        path.addCircle(w, cy, notchRadiusPx, Path.Direction.CW)
        path.fillType = Path.FillType.EVEN_ODD
        canvas.drawPath(path, fill)
        canvas.save()
        canvas.clipRect(0f, 0f, w, h)
        canvas.drawPath(path, stroke)
        canvas.restore()
    }
}
