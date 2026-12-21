package com.coinsentinel.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.coinsentinel.R
import com.coinsentinel.data.Fmt
import com.coinsentinel.engine.Backtest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 蜡烛图 + 唐奇安通道，Canvas 自绘，不引图表库。
 *
 * 交互参考了 MPAndroidChart 的做法（不是照抄）：
 *  - 拖拽/缩放**以手势开始时的状态为基准**重算，而不是逐帧累加，避免误差漂移；
 *  - 缩放只看「可见根数」，不引入矩阵和 Y 轴缩放——这里不是看盘终端；
 *  - 捏合有上下限（[MIN_VISIBLE]–[MAX_VISIBLE]），到边界就停；
 *  - 点按选中单根，画十字线与 OHLC 信息，不再额外做长按/双击。
 *
 * 性能上沿用它的一个关键点：**影线批量化**。每根调用一次 drawLine 在 100 根时
 * 只是慢一点，但每帧分配对象会触发 GC，滚动时表现为掉帧；这里用两个复用数组
 * 按涨跌分成两批 `drawLines`。
 */
class CandleView(context: Context) : View(context) {

    /**
     * 一笔成交在图上的标记。time 用成交发生时刻，绘制时落到最近一根 K 线的开盘时间上：
     * 模拟盘成交可能发生在任意秒，而 K 线只有整点，按最近柱对齐比丢弃更符合「看图找交易」。
     */
    data class TradeMark(
        val t: Long,
        val price: Double,
        val side: String,
        val kind: String,
        /** 平仓盈亏，仅 exit 标记使用；用来把盈利/亏损染成绿/红，缺省灰 */
        val pnl: Double? = null
    )

    /** 一笔订单从入场到平仓的 bracket 水平线；endTs=null 表示仍持仓。 */
    data class OrderOverlay(
        val newsId: String,
        val startTs: Long,
        val endTs: Long?,
        val entry: Double,
        val stop: Double,
        val take: Double
    )

    private val density = resources.displayMetrics.density

    /** 品牌金令牌。画布里的金/文字色都从这里派生。 */
    private val accentColor = context.getColor(R.color.accent)

    private var candles: List<Backtest.Candle> = emptyList()
    private var channel: ChartMath.Channel? = null
    private var intervalSec = 300

    /** 标记与订单层独立于 candles 存储，刷新或分页时无需由页面重复关联。 */
    private var tradeMarks: List<TradeMark> = emptyList()
    private var orderOverlays: List<OrderOverlay> = emptyList()

    /** 涨跌色来自令牌（红涨绿跌口径由 design_tokens 的 up/down 决定） */
    private var upColor = context.getColor(R.color.up)
    private var downColor = context.getColor(R.color.down)

    /** 当前可见的第一根下标；拖动时变化 */
    private var start = 0
    private var visible = 50

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var dragging = false
    private var pinching = false
    private var pinchStartDist = 0f
    private var pinchStartVisible = 50
    private var pinchAnchor = 0

    /** 点按选中的下标；-1 表示没有 */
    private var selected = -1

    // 复用缓冲：影线按涨跌分两批画，避免逐根 drawLine 和每帧分配
    private val upWicks = FloatArray(MAX_VISIBLE * 4)
    private val downWicks = FloatArray(MAX_VISIBLE * 4)

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.text_dim)
        textSize = resources.getDimensionPixelSize(R.dimen.font_xs).toFloat()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // #1FFFFFFF ≈ 12% 白：比原 8% 略亮，但仍远低于数据线。
        // 只有横线（价格刻度），不画竖线，避免网底抢过 K 线。
        color = 0x1FFFFFFF
        strokeWidth = 1f
    }
    private val wickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val channelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = withAlpha(accentColor, 0x66)
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(accentColor, 0x12)
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }
    private val tradeEntryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }
    private val tradeExitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.text_dim)
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = withAlpha(accentColor, 0x99)
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }
    private val orderLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
    }
    private val orderLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = resources.getDimensionPixelSize(R.dimen.font_xs).toFloat()
        textAlign = Paint.Align.LEFT
    }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        // 原 0xE61E232A：沿用既有 card_press 底色，只在这里叠加 90% 不透明度
        color = withAlpha(context.getColor(R.color.card_press), 0xE6)
    }
    private val chipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        textSize = resources.getDimensionPixelSize(R.dimen.font_xs).toFloat()
    }

    private val upperPath = Path()
    private val lowerPath = Path()
    private val bandPath = Path()
    private val markPath = Path()
    private val tradeMarkPath = Path()
    private val chipRect = RectF()

    private val timeFmtShort = SimpleDateFormat("HH:mm", Locale.CHINA)
    private val timeFmtDayTime = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
    private val timeFmtDay = SimpleDateFormat("MM-dd", Locale.CHINA)

    init {
        isClickable = true
    }

    /** 给令牌色叠加不透明度（0x00–0xFF），避免在 Paint 里写死 0xAARRGGBB */
    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    /**
     * @param list 按时间升序的 K 线（最后一根可以是未收盘的）
     * @param bars 唐奇安通道根数；0 = 不画
     * @param up 上涨颜色（跟随用户的红涨/绿涨设置）
     * @param down 下跌颜色
     */
    fun setData(
        list: List<Backtest.Candle>,
        intervalSec: Int,
        bars: Int,
        up: Int,
        down: Int
    ) {
        candles = list
        this.intervalSec = intervalSec.coerceAtLeast(60)
        channel = if (bars > 0 && list.size > bars) ChartMath.channel(list, bars) else null
        upColor = up
        downColor = down
        selected = -1
        start = ChartMath.visibleStart(list.size, visible, list.size - visible)
        invalidate()
    }

    /**
     * 只刷新尾部，保留用户的视窗与选中状态。
     *
     * 为什么不能复用 [setData]：它会把 `start` 重置到最新位置。
     * 图表每 3 秒更新一次未收盘柱，用 setData 的话，正在拖动看历史的用户
     * 会被反复拽回最右边——表现就是「图拖不动」。
     *
     * 长度变化时（跨周期多出一根）按差值平移视窗，视觉上不跳动。
     */
    fun updateTail(list: List<Backtest.Candle>, bars: Int) {
        if (list.isEmpty()) return
        val grew = list.size - candles.size
        candles = list
        channel = if (bars > 0 && list.size > bars) ChartMath.channel(list, bars) else null
        if (grew != 0) {
            val maxStart = (list.size - visible).coerceAtLeast(0)
            start = (start + grew).coerceIn(0, maxStart)
        }
        invalidate()
    }

    /**
     * 交易标记由页面在状态刷新后注入；K 线可能后到，所以这里只存不画，等 onDraw 统一渲染。
     * 不放进 setData：同一批标记要跨多次 K 线刷新保留。
     */
    fun setTradeMarks(list: List<TradeMark>) {
        tradeMarks = list
        invalidate()
    }

    fun setOrderOverlays(list: List<OrderOverlay>) {
        orderOverlays = list
        invalidate()
    }

    /** 将距离目标时间最近的 K 线放在视窗中央，并保留当前缩放级别。 */
    fun focusTime(t: Long) {
        val index = nearestCandleIndex(t) ?: return
        start = ChartMath.visibleStart(candles.size, visible, index - visible / 2)
        selected = -1
        invalidate()
    }

    /** 切换周期时清空旧图，避免新周期尚未返回时误读旧蜡烛。 */
    fun clear() {
        candles = emptyList()
        channel = null
        tradeMarks = emptyList()
        orderOverlays = emptyList()
        selected = -1
        start = 0
        invalidate()
    }

    /** 最后一根的通道值，供图例展示；没有通道或数据不足返回 null */
    fun lastChannel(): Pair<Double, Double>? {
        val ch = channel ?: return null
        val i = candles.lastIndex
        if (!ch.valid(i)) return null
        return ch.upper[i] to ch.lower[i]
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 每根目标宽度约 7dp：太窄看不出实体，太宽一屏放不下几根
        val v = (w / (7f * density)).roundToInt().coerceIn(MIN_VISIBLE, MAX_VISIBLE)
        if (v != visible) {
            val atEnd = start + visible >= candles.size
            visible = v
            start = ChartMath.visibleStart(
                candles.size,
                visible,
                if (atEnd) candles.size - visible else start
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (candles.isEmpty()) {
            canvas.drawText("暂无 K 线", width / 2f, height / 2f, textPaint.apply {
                textAlign = Paint.Align.CENTER
            })
            textPaint.textAlign = Paint.Align.LEFT
            return
        }

        val left = 2f * density
        val top = 5f * density
        val right = width - 54f * density
        val bottom = height - 16f * density
        if (right - left < 20f || bottom - top < 20f) return

        val to = (start + visible - 1).coerceAtMost(candles.lastIndex)
        val from = start.coerceAtMost(to)
        val baseRange = ChartMath.priceRange(candles, from, to, channel) ?: return
        var rangeMin = baseRange.min
        var rangeMax = baseRange.max
        // 可见订单的 bracket 也参与价格范围，避免止损线被裁到图外而失去定位意义。
        for (overlay in orderOverlays) {
            if (!overlayInView(overlay, from, to)) continue
            if (validOverlayPrice(overlay.entry)) {
                rangeMin = minOf(rangeMin, overlay.entry)
                rangeMax = maxOf(rangeMax, overlay.entry)
            }
            if (validOverlayPrice(overlay.stop)) {
                rangeMin = minOf(rangeMin, overlay.stop)
                rangeMax = maxOf(rangeMax, overlay.stop)
            }
            if (validOverlayPrice(overlay.take)) {
                rangeMin = minOf(rangeMin, overlay.take)
                rangeMax = maxOf(rangeMax, overlay.take)
            }
        }
        if (rangeMax <= rangeMin) {
            val padding = max(abs(rangeMax) * 0.001, 1.0)
            rangeMin -= padding
            rangeMax += padding
        }
        val rangeSpan = rangeMax - rangeMin
        val plotW = right - left
        val plotH = bottom - top
        val slot = plotW / visible

        fun y(v: Double): Float = top + plotH * (1.0 - ((v - rangeMin) / rangeSpan)).toFloat()
        fun x(i: Int): Float = left + slot * ((i - from) + 0.5f)

        // 价格刻度：1/2/5 × 10^n，不再把区间四等分成 2,429.61 这种数
        for (price in ChartMath.niceTicks(rangeMin, rangeMax, 5)) {
            val py = y(price)
            canvas.drawLine(left, py, right, py, gridPaint)
            canvas.drawText(Fmt.priceSmart(price), right + 4f * density, py + 3.5f * density, textPaint)
        }

        // 时间刻度按可视跨度选格式；1 小时周期 50 根 = 50 小时，只用 HH:mm 会全是同一个钟点
        val spanSec = (to - from + 1).toLong() * intervalSec
        val fmt = when {
            spanSec <= 12L * 3_600 -> timeFmtShort
            spanSec <= 4L * 86_400 -> timeFmtDayTime
            else -> timeFmtDay
        }
        for (k in 0..2) {
            val idx = from + ((to - from) * k / 2f).roundToInt()
            val t = candles.getOrNull(idx)?.t ?: continue
            val tx = if (k == 0) left else if (k == 2) right else (left + right) / 2f
            textPaint.textAlign = when (k) {
                0 -> Paint.Align.LEFT
                2 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText(fmt.format(Date(t)), tx, height - 4f * density, textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT

        drawChannel(canvas, from, to, ::x, ::y)
        drawCandles(canvas, from, to, slot, ::x, ::y)
        drawBreakouts(canvas, from, to, slot, ::x, ::y)
        drawOrderOverlays(canvas, from, to, slot, left, right, ::x, ::y)
        drawTradeMarks(canvas, from, to, slot, ::x, ::y)
        // 十字线最后画：标记不能压住 OHLC 读数与选中柱的定位线
        drawCrosshair(canvas, from, to, left, top, right, bottom, fmt, ::x, ::y)
    }

    private fun drawCandles(
        canvas: Canvas,
        from: Int,
        to: Int,
        slot: Float,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        val bodyW = max(1f, slot * 0.62f)
        var up = 0
        var down = 0
        for (i in from..to) {
            val c = candles.getOrNull(i) ?: continue
            if (c.close <= 0.0) continue
            val open = ChartMath.openAt(candles, i)
            val cx = x(i)
            val top = y(max(open, c.close))
            val bottom = y(minOf(open, c.close))
            val rising = c.close >= open
            wickPaint.color = if (rising) upColor else downColor
            bodyPaint.color = wickPaint.color

            val arr = if (rising) upWicks else downWicks
            val at = if (rising) up else down
            if (at + 4 <= arr.size) {
                arr[at] = cx
                arr[at + 1] = y(c.high)
                arr[at + 2] = cx
                arr[at + 3] = y(c.low)
                if (rising) up += 4 else down += 4
            }

            // 十字星：MPAndroidChart 用一条横线表示，比给 1px 实体更准确
            if (abs(c.close - open) < 1e-12) {
                canvas.drawLine(cx - bodyW / 2f, top, cx + bodyW / 2f, top, bodyPaint)
            } else {
                canvas.drawRect(cx - bodyW / 2f, top, cx + bodyW / 2f, max(bottom, top + 1f), bodyPaint)
            }
        }
        if (up > 0) {
            wickPaint.color = upColor
            canvas.drawLines(upWicks, 0, up, wickPaint)
        }
        if (down > 0) {
            wickPaint.color = downColor
            canvas.drawLines(downWicks, 0, down, wickPaint)
        }
    }

    private fun drawChannel(
        canvas: Canvas,
        from: Int,
        to: Int,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        val ch = channel ?: return
        upperPath.reset()
        lowerPath.reset()
        bandPath.reset()
        var first = -1
        var last = -1
        for (i in from..to) {
            if (!ch.valid(i)) continue
            val px = x(i)
            if (first < 0) {
                first = i
                upperPath.moveTo(px, y(ch.upper[i]))
                lowerPath.moveTo(px, y(ch.lower[i]))
                bandPath.moveTo(px, y(ch.upper[i]))
            } else {
                upperPath.lineTo(px, y(ch.upper[i]))
                lowerPath.lineTo(px, y(ch.lower[i]))
                bandPath.lineTo(px, y(ch.upper[i]))
            }
            last = i
        }
        if (first < 0 || last <= first) return
        bandPath.lineTo(x(last), y(ch.lower[last]))
        for (i in last downTo first) {
            if (ch.valid(i)) bandPath.lineTo(x(i), y(ch.lower[i]))
        }
        bandPath.close()
        canvas.drawPath(bandPath, bandPaint)
        canvas.drawPath(upperPath, channelPaint)
        canvas.drawPath(lowerPath, channelPaint)
    }

    private fun drawBreakouts(
        canvas: Canvas,
        from: Int,
        to: Int,
        slot: Float,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        val ch = channel ?: return
        val r = max(2.2f * density, slot * 0.18f)
        for (i in from..to) {
            val dir = ChartMath.breakout(candles, ch, i)
            if (dir == 0) continue
            val cx = x(i)
            markPath.reset()
            if (dir > 0) {
                val cy = y(candles[i].high) - r * 2.1f
                markPath.moveTo(cx, cy - r)
                markPath.lineTo(cx - r, cy + r)
                markPath.lineTo(cx + r, cy + r)
            } else {
                val cy = y(candles[i].low) + r * 2.1f
                markPath.moveTo(cx, cy + r)
                markPath.lineTo(cx - r, cy - r)
                markPath.lineTo(cx + r, cy - r)
            }
            markPath.close()
            canvas.drawPath(markPath, markPaint)
        }
    }

    private fun validOverlayPrice(price: Double): Boolean = price > 0.0 && price.isFinite()

    private fun overlayInView(overlay: OrderOverlay, from: Int, to: Int): Boolean {
        val first = candles.getOrNull(from)?.t ?: return false
        val last = candles.getOrNull(to)?.t ?: return false
        val end = overlay.endTs ?: candles.last().t
        return overlay.startTs <= last && end >= first
    }

    /** 仅遍历与当前时间窗相交的订单；不在 draw 循环创建临时订单列表。 */
    private fun drawOrderOverlays(
        canvas: Canvas,
        from: Int,
        to: Int,
        slot: Float,
        left: Float,
        right: Float,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        if (orderOverlays.isEmpty()) return
        val firstTs = candles.getOrNull(from)?.t ?: return
        val lastTs = candles.getOrNull(to)?.t ?: return
        for (overlay in orderOverlays) {
            if (!overlayInView(overlay, from, to)) continue
            val firstIndex = nearestCandleIndex(maxOf(overlay.startTs, firstTs))
                ?.coerceIn(from, to) ?: continue
            val lastIndex = if (overlay.endTs == null) {
                to
            } else {
                nearestCandleIndex(minOf(overlay.endTs, lastTs))?.coerceIn(from, to) ?: continue
            }
            val x1 = (x(minOf(firstIndex, lastIndex)) - slot * 0.45f).coerceAtLeast(left)
            val x2 = (x(maxOf(firstIndex, lastIndex)) + slot * 0.45f).coerceAtMost(right)
            drawOrderLine(canvas, "入场", overlay.entry, 0xFFC9A876.toInt(), x1, x2, left, right, y)
            drawOrderLine(canvas, "止盈", overlay.take, 0xFF2E9E5B.toInt(), x1, x2, left, right, y)
            drawOrderLine(canvas, "止损", overlay.stop, 0xFFA84848.toInt(), x1, x2, left, right, y)
        }
    }

    private fun drawOrderLine(
        canvas: Canvas,
        label: String,
        price: Double,
        color: Int,
        x1: Float,
        x2: Float,
        left: Float,
        right: Float,
        y: (Double) -> Float
    ) {
        if (!validOverlayPrice(price) || x2 <= x1) return
        val py = y(price)
        orderLinePaint.color = color
        orderLabelPaint.color = color
        canvas.drawLine(x1, py, x2, py, orderLinePaint)
        val text = "$label ${Fmt.priceSmart(price)}"
        val maxTextX = max(left, right - orderLabelPaint.measureText(text))
        val tx = (x1 + 3f * density).coerceIn(left, maxTextX)
        val ty = if (py < 14f * density) py + 11f * density else py - 3f * density
        canvas.drawText(text, tx, ty, orderLabelPaint)
    }

    /**
     * 交易标记：开仓画成金色三角（多朝上、空朝下），平仓画成小 X（盈利绿、亏损红、未知灰）。
     * 只画当前可见区间，时间按「最近一根 K 线开盘时间」吸附——成交时刻通常不在整点。
     */
    private fun drawTradeMarks(
        canvas: Canvas,
        from: Int,
        to: Int,
        slot: Float,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        if (tradeMarks.isEmpty()) return
        val r = max(2.6f * density, slot * 0.2f)
        for (m in tradeMarks) {
            if (!m.price.isFinite()) continue
            val idx = nearestCandleIndex(m.t) ?: continue
            if (idx < from || idx > to) continue
            val c = candles.getOrNull(idx) ?: continue
            val cx = x(idx)
            if (m.kind == "entry") {
                val short = m.side == "short"
                // 多单标记放在价格/最低价下方，空单放在价格/最高价上方，避免盖住实体
                val base = if (short) {
                    y(maxOf(m.price, c.high)) - r * 1.9f
                } else {
                    y(minOf(m.price, c.low)) + r * 1.9f
                }
                val cy = base.coerceIn(2f * density, height - 18f * density)
                tradeMarkPath.reset()
                if (short) {
                    tradeMarkPath.moveTo(cx, cy + r)
                    tradeMarkPath.lineTo(cx - r, cy - r)
                    tradeMarkPath.lineTo(cx + r, cy - r)
                } else {
                    tradeMarkPath.moveTo(cx, cy - r)
                    tradeMarkPath.lineTo(cx - r, cy + r)
                    tradeMarkPath.lineTo(cx + r, cy + r)
                }
                tradeMarkPath.close()
                canvas.drawPath(tradeMarkPath, tradeEntryPaint)
            } else {
                val py = y(m.price).coerceIn(3f * density, height - 18f * density)
                tradeExitPaint.color = when {
                    m.pnl == null -> context.getColor(R.color.text_dim)
                    m.pnl >= 0 -> context.getColor(R.color.success)
                    else -> context.getColor(R.color.danger)
                }
                val rr = r * 0.9f
                canvas.drawLine(cx - rr, py - rr, cx + rr, py + rr, tradeExitPaint)
                canvas.drawLine(cx - rr, py + rr, cx + rr, py - rr, tradeExitPaint)
            }
        }
    }

    /** 时间最近的 K 线下标；空列表返回 null */
    private fun nearestCandleIndex(t: Long): Int? {
        if (candles.isEmpty()) return null
        var best = 0
        var bestDiff = Long.MAX_VALUE
        for (i in candles.indices) {
            val diff = abs(candles[i].t - t)
            if (diff < bestDiff) {
                bestDiff = diff
                best = i
            }
        }
        return best
    }

    /** 点按后的十字线：竖线定位、横线看收盘、右侧价签、底部时间签、左上角 OHLC */
    private fun drawCrosshair(
        canvas: Canvas,
        from: Int,
        to: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        fmt: SimpleDateFormat,
        x: (Int) -> Float,
        y: (Double) -> Float
    ) {
        val i = selected
        if (i < from || i > to) return
        val c = candles.getOrNull(i) ?: return
        val cx = x(i)
        val cy = y(c.close)
        canvas.drawLine(cx, top, cx, bottom, crossPaint)
        canvas.drawLine(left, cy, right, cy, crossPaint)

        // 右侧价签
        val price = Fmt.priceSmart(c.close)
        val pw = chipTextPaint.measureText(price) + 6f * density
        chipRect.set(right + 1f * density, cy - 8f * density, right + pw + 3f * density, cy + 8f * density)
        canvas.drawRect(chipRect, chipPaint)
        chipTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(price, chipRect.left + 3f * density, cy + 3.5f * density, chipTextPaint)

        // 底部时间签
        val label = fmt.format(Date(c.t))
        val tw = chipTextPaint.measureText(label) + 8f * density
        val tx = (cx - tw / 2f).coerceIn(left, right - tw)
        chipRect.set(tx, bottom - 1f * density, tx + tw, bottom + 15f * density)
        canvas.drawRect(chipRect, chipPaint)
        canvas.drawText(label, tx + 4f * density, bottom + 11f * density, chipTextPaint)

        // 左上角 OHLC。窄屏（360dp）一行放不下时拆成两行：
        // 实测 720px 宽下这段文字会顶到价格轴上，读起来像数字叠在一起
        val o = ChartMath.openAt(candles, i)
        val pct = if (o > 0) (c.close - o) / o * 100.0 else 0.0
        val head = "开 ${Fmt.priceSmart(o)}  高 ${Fmt.priceSmart(c.high)}  低 ${Fmt.priceSmart(c.low)}"
        val tail = "收 ${Fmt.priceSmart(c.close)}  ${Fmt.f("%+.2f", pct)}%"
        chipTextPaint.color = if (c.close >= o) upColor else downColor
        val line = "$head  $tail"
        if (chipTextPaint.measureText(line) <= right - left - 4f * density) {
            canvas.drawText(line, left + 2f * density, top + 8f * density, chipTextPaint)
        } else {
            canvas.drawText(head, left + 2f * density, top + 8f * density, chipTextPaint)
            canvas.drawText(tail, left + 2f * density, top + 21f * density, chipTextPaint)
        }
        chipTextPaint.color = accentColor
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                dragging = false
                pinching = false
                // 一按下就锁住父容器的手势。
                //
                // 之前只在「判定为横向拖动」后才锁，实测出过问题：手指的轻微纵向抖动
                // 会先被外层 ScrollView 当成滚动拦截，图表收到 ACTION_CANCEL，
                // 横向位移丢掉、弹窗反而被滚走 160px。图表区域内横向优先，
                // 纵向滚动请从图例/按钮区域发起。
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    pinching = true
                    dragging = false
                    selected = -1
                    pinchStartDist = spacing(event)
                    pinchStartVisible = visible
                    pinchAnchor = indexAt((event.getX(0) + event.getX(1)) / 2f)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (pinching && event.pointerCount >= 2) {
                    val d = spacing(event)
                    if (pinchStartDist > 10f && d > 10f) {
                        val target = (pinchStartVisible * pinchStartDist / d)
                            .roundToInt()
                            .coerceIn(MIN_VISIBLE, MAX_VISIBLE)
                        if (target != visible) {
                            // 以捏合中心那根为锚点缩放，手指下的内容不会跑掉
                            val frac = (pinchAnchor - start).toFloat() / visible
                            visible = target
                            start = ChartMath.visibleStart(
                                candles.size,
                                visible,
                                (pinchAnchor - frac * visible).roundToInt()
                            )
                            invalidate()
                        }
                    }
                    return true
                }

                val dx = event.x - downX
                val dy = event.y - downY
                if (!dragging) {
                    // 横向意图明确才接管手势，否则让父容器（ScrollView）纵向滚动
                    if (abs(dx) > 6f * density && abs(dx) > abs(dy)) {
                        dragging = true
                        selected = -1
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        return true
                    }
                }
                val slot = max(1f, (width - 56f * density) / visible)
                val shift = ((event.x - lastX) / slot).toInt()
                if (shift != 0) {
                    lastX += shift * slot
                    start = ChartMath.visibleStart(candles.size, visible, start - shift)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 抬起一根手指后不继续拖动，避免"跳一下"
                pinching = false
                dragging = false
                lastX = event.x
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging && !pinching) {
                    val hit = indexAt(event.x)
                    selected = if (hit == selected) -1 else hit
                    performClick()
                    invalidate()
                }
                dragging = false
                pinching = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun spacing(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        return hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    }

    /** 屏幕 x → 最近的 K 线下标（夹在可视区内） */
    private fun indexAt(px: Float): Int {
        if (candles.isEmpty()) return -1
        val left = 2f * density
        val right = width - 54f * density
        val slot = max(1f, (right - left) / visible)
        val to = (start + visible - 1).coerceAtMost(candles.lastIndex)
        val rel = ((px - left) / slot).toInt()
        return (start + rel).coerceIn(start, to)
    }

    private companion object {
        const val MIN_VISIBLE = 15
        const val MAX_VISIBLE = 120
    }
}
