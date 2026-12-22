package com.coinsentinel.oss.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.MarketHistory
import com.coinsentinel.oss.data.SparkInterval
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.net.KlineApi
import com.coinsentinel.oss.service.TickerBus
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 行情列表（暖白印刷风 · 参考图 1）。
 *
 * 刷新策略（卡顿优化，未改）：
 * - 价格变动只发带 payload 的局部通知，onBindViewHolder 里只改价格区 TextView，
 *   不重设 symbol、不整行重绑；
 * - 带 payload 的 notifyItemChanged 会让 DefaultItemAnimator 复用 ViewHolder、
 *   跳过 change 动画（无 payload 时会做一次淡入淡出，每秒三次刷屏就是卡顿主因）；
 * - 颜色与字号在 ViewHolder 创建时从 design_tokens 读取一次（[Palette]）；
 * - 数字统一开 tabular figures（'tnum' 1），价格刷新时列宽不跳动；
 * - setText / setTextColor 前先比对，值没变就不碰 View。
 *
 * 印刷风色板：纸底/纸卡/细边/砖红唯一强调；涨=砖红、跌=墨绿（保持行情哨兵口径）。
 * 卡片背景取 `@drawable/bg_paper_card`（1dp 细边 + 11dp 圆角），不再由代码生成；
 * 焦点卡（最该盯的那个币种）换成 `@drawable/bg_paper_card_focus`（暖金描边 + 亮一档）。
 */
class MarketAdapter(
    private val onTap: (String) -> Unit,

    private val onToggleMode: (String) -> Unit,

    /** 点行情卡上的周期 chip（如「5m ▾」）切到下一个横轴周期 */
    private val onSparkPeriodTap: () -> Unit = {}
) : RecyclerView.Adapter<MarketAdapter.VH>() {

    companion object {
        /** 只刷新价格区的局部更新标记 */
        const val PAYLOAD_PRICE = "price"

        /** 市场徽标圆角（dp）：参考图是 16dp 高的小胶囊，圆角取半高 */
        private const val BADGE_RADIUS_DP = 8f

        /** 迷你走势线保留的采样槽位数（= 48 个采样周期） */
        internal const val SPARK_POINTS = 48

        /** 本地库 / 交易所 K 线失败后的重试退避：既不永不重试，也不每 320ms 查一次库 */
        private const val SPARK_RETRY_MS = 30_000L

        /**
         * 实时价「新鲜度」上限：超过这个时间没更新过的 ticker 价不写进走势线。
         *
         * TickerBus 里会保留最后一条价格：WS 断流后它不再更新，旧实现仍每 320ms
         * 把它写进新的时间桶，画出来是一条横盘直线——那不是真实走势，是拿陈旧价格伪造的。
         */
        private const val SPARK_LIVE_MAX_AGE_MS = 20_000L

        /**
         * 交易所 K 线的兜底刷新间隔。
         *
         * 正常换桶时（`nowBucket > klineBucket`）会立刻重拉上一根已收盘 K 线；
         * 这个定时兜底只防「App 休眠 / 系统杀后台错过了换桶」导致当前桶长期不校准。
         */
        private const val SPARK_KLINE_REFRESH_MS = 60_000L

        /** 行情卡上成交大单标记的保留时长：超过 30 分钟不再显示，避免陈旧信息一直挂在卡片上 */
        private const val BIG_TRADE_SHOW_MS = 30 * 60_000L
    }

    /**
     * 迷你走势线序列：按 [Store.config.sparkIntervalSec] 分桶采样。
     *
     * **按时间桶存，不按「第几个点」存**。旧实现是 ArrayList<Float>，画图时按
     * 点数等距铺满整宽：冷启动只有 2 个桶时，两个点被放在最左与最右，
     * 「3 秒的波动」就画成了「48 分钟的趋势」，ETH 那种中间一个尖峰的假形态
     * 就是这么来的。现在每个点都带自己的桶号，渲染时按桶号落到固定槽位，
     * 没有采样的桶留空（NaN），横向位置才有时间含义。
     *
     * 数据来源口径（v2.12.1 重做）：
     * - 周期 ≥ 1 分钟：**交易所同周期 K 线的收盘价**是唯一权威来源（[replaceWith] 整体重铺），
     *   只有当前还没收盘的那一桶由实时成交价覆盖；
     * - 1 秒周期：只用本地落库的真实秒级采样（[fillMissing] 只补空槽）；
     * - 同一个时间桶内保留最新价（桶内最后一个 tick 覆盖前面的）；
     * - 超出最近 SPARK_POINTS 个桶的旧点直接丢掉；
     * - 设置里改了间隔后整条序列作废重采（新旧间隔的桶不能混在一起画）。
     */
    internal class SparkSeries {
        /** bucket（epochMs / intervalMs）→ 该桶最后一条真实价格 */
        val points = LinkedHashMap<Long, Float>(SPARK_POINTS * 2)
        var intervalMs: Long = 0L

        /** 只保留最近 [SPARK_POINTS] 个桶；[nowBucket] 是当前桶号 */
        fun trim(nowBucket: Long) {
            val oldest = nowBucket - (SPARK_POINTS - 1)
            points.keys.removeAll { it < oldest }
        }

        /**
         * 展开成固定长度的槽位数组交给 [SparklineView]：
         * 最后一槽 = 当前桶，向左依次是更早的桶，没数据的槽为 NaN。
         *
         * 不把已有数据拉伸到满宽，是这张图唯一诚实的横轴语义。
         */
        fun slots(nowBucket: Long): FloatArray {
            val out = FloatArray(SPARK_POINTS) { Float.NaN }
            val oldest = nowBucket - (SPARK_POINTS - 1)
            for ((b, p) in points) {
                if (b < oldest || b > nowBucket) continue
                val idx = SPARK_POINTS - 1 - (nowBucket - b).toInt()
                if (idx in 0 until SPARK_POINTS) out[idx] = p
            }
            return out
        }

        /**
         * 用交易所 K 线整体重铺序列（权威数据）。
         *
         * 历史桶全部替换为 K 线的真实收盘价——旧实现用 `putIfAbsent`，本地库/实时点
         * 一旦占住桶就永不修正，K 线补进来的点与本地任意时刻的采样点混在同一条线上，
         * 口径前后不一致，看起来就是「走势对不上」。
         * 只有**当前桶**保留已有的实时价：它比 K 线更新，K 线里当前桶的 close 只是拉取那一刻的价。
         */
        fun replaceWith(authoritative: Map<Long, Float>, nowBucket: Long) {
            val live = points[nowBucket]
            points.clear()
            points.putAll(authoritative)
            if (live != null) points[nowBucket] = live
            trim(nowBucket)
        }

        /** 本地历史兜底：只补空槽，不覆盖 K 线或实时价已经写好的桶 */
        fun fillMissing(local: Map<Long, Float>, nowBucket: Long) {
            for ((b, p) in local) points.putIfAbsent(b, p)
            trim(nowBucket)
        }
    }

    /**
     * 每个币种一条走势线的状态（v2.12.1 起合并原来散落的 4 张 map）。
     *
     * 一个对象承载「序列 + 交易所 K 线刷新进度 + 本地库兜底进度」，切周期时直接换掉
     * 整个对象：在途回调只要比对 `sparkStates[symbol] === st` 就能识别自己已过期，
     * 不需要再逐个清理四张表，也不会出现「旧周期的回调把新周期序列写脏」。
     */
    private class SparkState(val symbol: String, val intervalMs: Long) {
        val series = SparkSeries().also { it.intervalMs = intervalMs }
        /** 上次成功应用 K 线的时间（0 = 还没拿到过） */
        var klineAt = 0L
        /** 上次成功应用 K 线时的当前桶号：换桶后要重拉，上一根才有真实收盘价 */
        var klineBucket = Long.MIN_VALUE
        var klineInflight = false
        var klineFailUntil = 0L
        /** 本地库兜底进度 */
        var localAt = 0L
        var localInflight = false
        var localFailUntil = 0L
        var localLoaded = false
    }

    private val sparkStates = HashMap<String, SparkState>()

    private fun stateFor(symbol: String, intervalMs: Long): SparkState {
        val cur = sparkStates[symbol]
        if (cur != null && cur.intervalMs == intervalMs) return cur
        val fresh = SparkState(symbol, intervalMs)
        sparkStates[symbol] = fresh
        return fresh
    }

    /**
     * 用本地历史（秒级采样 / 5m 柱）填充走势线。
     *
     * 两种用途：
     *  - 1 秒周期的主数据源（交易所没有 1s K 线，本地秒级采样是唯一真实来源）；
     *  - 周期 ≥ 1 分钟且交易所 K 线拿不到时的兜底（断网 / 中继不可用 / 该币没有该周期）。
     *
     * 本地库只在 App 活着时采样，所以定位是兜底而不是主数据源；
     * 只补空槽（[SparkSeries.fillMissing]），不覆盖 K 线已经铺好的桶。
     * 读库在 MarketHistory 的单线程上，回调回来后 post 到主线程填充并局部刷新该行。
     */
    private fun ensureLocalHistory(
        st: SparkState,
        symbol: String,
        intervalSec: Int,
        intervalMs: Long,
        now: Long
    ) {
        if (st.localInflight || now < st.localFailUntil) return
        if (st.localLoaded && now - st.localAt < SPARK_RETRY_MS) return
        st.localInflight = true
        st.localAt = now
        val useSeconds = intervalSec < 300
        // 5m 柱的降采样倍率：10 分钟 = 2 根，2 小时 = 24 根。
        // 用向上取整算根数：间隔不是 300 整数倍时（配置被改坏）向下取整会少读，
        // 右侧几个槽永远空着，看起来像「刚启动」，实际是读数不够。
        val k = if (useSeconds) 1 else (intervalSec + 299) / 300
        // 秒级采样约 1 条/秒；5m 柱按倍率取根数
        val need = SPARK_POINTS * if (useSeconds) intervalSec else k

        fun apply(rows: List<Pair<Long, Double>>) {
            main.post {
                if (sparkStates[symbol] !== st) return@post
                st.localInflight = false
                if (rows.isEmpty()) {
                    st.localFailUntil = System.currentTimeMillis() + SPARK_RETRY_MS
                    return@post
                }
                val nb = System.currentTimeMillis() / intervalMs
                st.series.fillMissing(SparkData.bucketize(rows, intervalMs, nb, SPARK_POINTS), nb)
                st.localLoaded = true
                val pos = items.indexOf(symbol)
                if (pos >= 0) notifyItemChanged(pos, PAYLOAD_PRICE)
            }
        }

        if (useSeconds) {
            MarketHistory.readPriceSeconds(symbol, need) { rows ->
                apply(rows.map { it.ts to it.value })
            }
        } else {
            MarketHistory.readPriceBars(symbol, need) { bars ->
                apply(bars.map { it.ts to it.c })
            }
        }
    }

    /**
     * 周期 ≥ 1 分钟：以交易所同周期 K 线为准铺满 48 个桶（v2.12.1）。
     *
     * 什么时候重新拉：
     *  - 首次（还没有任何 K 线数据）；
     *  - 换桶（`nowBucket > klineBucket`）：上一根已收盘，需要它的**真实收盘价**；
     *  - 距上次成功超过 [SPARK_KLINE_REFRESH_MS]：兜底（休眠 / 杀后台错过换桶）。
     *
     * 取数市场固定为用户当前选择的现货/合约（[KlineApi.fetchTailPinned]），
     * 与行情卡上的实时价同源；失败退避 [SPARK_RETRY_MS]，期间由本地历史兜底，
     * 不留空白也不拿 K 线去「补」不存在的桶。
     */
    private fun ensureKline(
        st: SparkState,
        symbol: String,
        intervalSec: Int,
        intervalMs: Long,
        nowBucket: Long,
        now: Long
    ) {
        if (st.klineInflight || now < st.klineFailUntil) return
        val kInterval = sparkKlineInterval(intervalSec) ?: return
        val need = st.klineAt == 0L ||
            nowBucket > st.klineBucket ||
            now - st.klineAt >= SPARK_KLINE_REFRESH_MS
        if (!need) return
        st.klineInflight = true
        KlineApi.fetchTailPinned(
            symbol, kInterval, SPARK_POINTS + 2, Store.isFutures(symbol)
        ) { candles ->
            // KlineApi 回调保证在主线程
            if (sparkStates[symbol] !== st) return@fetchTailPinned
            st.klineInflight = false
            if (candles.isEmpty()) {
                st.klineFailUntil = System.currentTimeMillis() + SPARK_RETRY_MS
                return@fetchTailPinned
            }
            val nb = System.currentTimeMillis() / intervalMs
            val rows = candles.map { it.t to it.close }
            st.series.replaceWith(SparkData.bucketize(rows, intervalMs, nb, SPARK_POINTS), nb)
            st.klineBucket = nb
            st.klineAt = System.currentTimeMillis()
            val pos = items.indexOf(symbol)
            if (pos >= 0) notifyItemChanged(pos, PAYLOAD_PRICE)
        }
    }

    /** 周期秒数 → 币安 K 线 interval；1 秒没有可用的交易所 K 线，返回 null */
    private fun sparkKlineInterval(intervalSec: Int): String? = when (intervalSec) {
        60 -> "1m"
        300 -> "5m"
        900 -> "15m"
        1800 -> "30m"
        7200 -> "2h"
        else -> null
    }

    /**
     * 为**全部币种**采样走势线，由行情批处理每 320ms 调一次。
     *
     * 为什么不在 `bindPrice` 里采：绑定只发生在可见行，屏幕外的币收不到 tick，
     * 滚回来时中间几十个桶是空的——旧图的断档/突变有一半来自这里。
     * 采样是数据层的事，与是否可见无关；10 个币写 10 个 map 的代价可以忽略。
     */
    fun samplePrices() {
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        for (sym in items) {
            val t = TickerBus.prices[sym] ?: continue
            // NaN 必须显式挡掉：上游用 toDoubleOrNull 解析，"NaN" 会解析成功，
            // 而 NaN <= 0.0 为 false，只写 `price <= 0.0` 会让它整条穿过去。
            // 一旦 NaN 落进桶里，同桶已有的好价格会被覆盖成断点。
            if (!t.price.isFinite() || t.price <= 0.0) continue
            // 陈旧 ticker 不能当实时价：WS 断流时 TickerBus 里留着最后一条价格，
            // 旧实现每个采样拍都把它写进「当前桶」，画出来是一条横盘直线——那是伪造的走势
            if (t.ts <= 0L || now - t.ts > SPARK_LIVE_MAX_AGE_MS) continue
            sampleSpark(sym, t.price, t.ts, now)
        }
    }

    /**
     * 记录一笔真实价格并推进该币的数据刷新。
     *
     * 实时价按 **tick 自己的时间戳** 落桶（不是采样时刻），且只写窗口内的桶：
     * 迟到的旧 tick 不会被写成当前价，更不会改写窗口外的历史。
     */
    private fun sampleSpark(symbol: String, price: Double, tickTs: Long, now: Long) {
        val intervalSec = SparkInterval.normalize(Store.config.sparkIntervalSec)
        val intervalMs = intervalSec * 1000L
        val st = stateFor(symbol, intervalMs)
        val nowBucket = now / intervalMs
        val tickBucket = tickTs / intervalMs
        val oldest = nowBucket - (SPARK_POINTS - 1)
        if (tickBucket in oldest..nowBucket) {
            st.series.points[tickBucket] = price.toFloat()
            st.series.trim(nowBucket)
        }
        // 周期 ≥ 1 分钟：交易所 K 线为准，本地库只在 K 线拿不到时兜底
        if (intervalSec >= 60) {
            ensureKline(st, symbol, intervalSec, intervalMs, nowBucket, now)
            if (st.klineAt == 0L) ensureLocalHistory(st, symbol, intervalSec, intervalMs, now)
        } else {
            // 1 秒周期没有交易所 1s K 线，只用本地真实秒级采样
            ensureLocalHistory(st, symbol, intervalSec, intervalMs, now)
        }
    }

    /** 当前币的槽位数组（最后一槽 = 当前桶，空槽为 NaN），供 [SparklineView] 绘制 */
    private fun sparkSlots(symbol: String): FloatArray {
        val intervalMs = SparkInterval.normalize(Store.config.sparkIntervalSec) * 1000L
        val st = sparkStates[symbol] ?: return FloatArray(SPARK_POINTS) { Float.NaN }
        if (st.intervalMs != intervalMs) return FloatArray(SPARK_POINTS) { Float.NaN }
        return st.series.slots(System.currentTimeMillis() / intervalMs)
    }

    /**
     * 横轴周期被切换后调用（行情卡周期 chip / 设置页「走势线周期」都会走到这里）。
     *
     * 把全部币的走势线状态一并作废（序列、K 线刷新进度、本地库兜底进度都在
     * [SparkState] 里，一次 clear 就干净），然后立刻重采：
     * 下一次 sampleSpark 发现周期变了会建新状态并触发 K 线拉取（1s 周期读本地秒级采样）。
     * 旧实现只靠下一次价格 tick 顺带重置——冷门币几分钟没 tick 就迟迟不刷新，
     * 界面上看着像「点了没反应」。
     */
    fun onSparkIntervalChanged() {
        sparkStates.clear()
        notifyDataSetChanged()
        samplePrices()
    }

    private val items = ArrayList<String>()

    private val main = Handler(Looper.getMainLooper())

    /** 结构变化（增删币种、切换排序）时整表提交，频率很低 */
    fun submit(list: List<String>) {
        items.clear()
        items.addAll(list)
        val keep = items.toHashSet()
        sparkStates.keys.retainAll(keep)
        notifyDataSetChanged()
    }

    /** 当前列表顺序是否与给定顺序一致，用于判断排序模式要不要真的重排 */
    fun sameOrder(list: List<String>): Boolean = items == list

    /** 拖动排序：把 [from] 位置的币种移到 [to]，返回是否真的移动。 */
    fun moveItem(from: Int, to: Int): Boolean {
        if (from == to) return false
        if (from !in items.indices || to !in items.indices) return false
        val moved = items.removeAt(from)
        items.add(to, moved)
        notifyItemMoved(from, to)
        return true
    }

    /** 拖动结束后的最终顺序，供持久化 */
    fun currentOrder(): List<String> = ArrayList(items)

    fun symbolAt(pos: Int): String? = items.getOrNull(pos)

    /** 焦点卡固定为第一条（波动分位逻辑已删除） */
    private fun focusSymbol(): String? = items.firstOrNull()

    /** 只刷新某个币的价格区 */
    fun notifyPrice(symbol: String) {
        val i = items.indexOf(symbol)
        if (i >= 0) notifyItemChanged(i, PAYLOAD_PRICE)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_market, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            holder.bind(items[position])
            return
        }
        // 复用防御：payload 到达时 holder 可能已被回收/挪走，位置不可信就什么都不碰
        if (holder.bindingAdapterPosition == RecyclerView.NO_POSITION) return
        val symbol = items.getOrNull(position) ?: return

        if (payloads.contains(PAYLOAD_PRICE)) {
            holder.bindPrice(symbol)
        }
    }

    /**
     * 纸面调色板：只读 paper_* / brick / paper_down 令牌。
     *
     * 深色弹层（DialogTheme、*Page.kt 覆盖层）仍用旧的 surface 组 / text 组令牌，互不影响。
     */
    private class Palette(context: Context) {
        /** 唯一强调色（徽标 / 波动 / ⚡）：融合方案的金 */
        val brick: Int = context.getColor(R.color.fusion_gold)
        /** 红（跌 / 红涨模式下的涨） */
        val upRed: Int = context.getColor(R.color.fusion_down)
        /** 绿（涨 / 红涨模式下的跌） */
        val upGreen: Int = context.getColor(R.color.fusion_up)
        val ink: Int = context.getColor(R.color.fusion_t1)
        val ink2: Int = context.getColor(R.color.fusion_t2)
        /** 指标标签灰（与次文字同级） */
        val ink3: Int = context.getColor(R.color.fusion_t2)
        /** 指标数值：比价格暗一档 */
        val value: Int = context.getColor(R.color.fusion_value)
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {

        private val ctx: Context = itemView.context
        private val palette: Palette = Palette(ctx)
        private val tvSymbol: TextView = itemView.findViewById(R.id.tvSymbol)
        private val tvMode: TextView = itemView.findViewById(R.id.tvMode)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvMeta)
        private val tvHigh: TextView = itemView.findViewById(R.id.tvHigh)
        private val tvPrice: TextView = itemView.findViewById(R.id.tvPrice)
        private val tvChange: TextView = itemView.findViewById(R.id.tvChange)

        /** 迷你走势线（融合方案新增；旧布局没有该 id 时为 null） */
        private val sparkline: SparklineView? = itemView.findViewById(R.id.sparkline)

        /** v2.12.0：当前横轴周期 chip（「5m ▾」），点击切到下一档 */
        private val tvSparkPeriod: TextView? = itemView.findViewById(R.id.tvSparkPeriod)

        /** 数字与币名统一用衬线体，靠字重区分层级 */
        private val serifNormal: Typeface = Typeface.create("serif", Typeface.NORMAL)
        private val serifBold: Typeface = Typeface.create("serif", Typeface.BOLD)

        /** 当前卡片底色是否是「焦点态」，null 表示还没绑过 */
        private var showingFocus: Boolean? = null

        init {
            // 卡片底/描边/圆角在 XML 里引用 @drawable/bg_paper_card（1dp 细边 + 5dp 小圆角）
            applyTypography()
            tvMode.background = badgeBackground()

            itemView.setOnClickListener {
                val sym = symbolAt(bindingAdapterPosition)
                if (sym != null) onTap(sym)
            }
            // 长按交给 ItemTouchHelper 做拖动排序（见 MainActivity.setupMarket）；
            // 「移除币种」已移到点击菜单里，长按不再承担删除。
            // 点这个小标签直接切该币种的合约/现货，不弹菜单
            tvMode.setOnClickListener {
                val sym = symbolAt(bindingAdapterPosition)
                if (sym != null) onToggleMode(sym)
            }
            // 点周期 chip 切横轴周期（1s → 1m → 5m → 15m → 30m → 2h 循环）
            tvSparkPeriod?.setOnClickListener { onSparkPeriodTap() }
        }

        /** 市场徽标：砖红描边（约 0.75dp 细线，参考图是发丝边）+ 透明底，小圆角 8dp */
        private fun badgeBackground(): GradientDrawable {
            val dm = ctx.resources.displayMetrics
            val strokeWidth = (0.75f * dm.density).roundToInt().coerceAtLeast(1)
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.TRANSPARENT)
                setStroke(strokeWidth, palette.brick)
                cornerRadius = BADGE_RADIUS_DP * dm.density
            }
        }

        /**
         * 字号与数字排版一次性设好（XML 里已引用同一组令牌，这里显式再设，
         * 保证代码路径不写死字号，也便于以后换 token 时只改一处）。
         */
        private fun applyTypography() {
            val res = ctx.resources
            fun px(dimen: Int): Float = res.getDimensionPixelSize(dimen).toFloat()

            tvSymbol.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(R.dimen.font_symbol))
            tvMode.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(R.dimen.font_badge))
            tvPrice.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(R.dimen.font_price))
            // 涨跌与价格同一行，字号要小一档（font_change），不能沿用币名字号
            tvChange.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(R.dimen.font_change))
            for (tv in arrayOf(tvMeta, tvHigh)) {
                tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(R.dimen.font_meta))
            }
            // 等宽数字：否则价格/涨跌幅刷新时列宽跳动
            for (tv in arrayOf(tvPrice, tvChange, tvMeta, tvHigh)) {
                tv.fontFeatureSettings = "'tnum' 1"
            }
            // 融合方案：币名/价格/涨跌用衬线粗体；指标由 setEmphasis 在衬线常规/粗体间切换
            tvSymbol.typeface = serifBold
            tvPrice.typeface = serifBold
            tvChange.typeface = serifBold
        }

        /** 整行绑定：仅首次显示或结构变化时调用 */
        fun bind(symbol: String) {
            set(tvSymbol, symbol)
            bindMode(symbol)
            bindFocus(symbol)
            bindPrice(symbol)
            // 走势线的历史由 sampleSpark 首次采样时补（见 Adapter.samplePrices）：
            // 采样已经移到数据层，这里不再按绑定次数重复读库。
        }

        /** 焦点卡：票券容器换底色 + 更亮一档的金色描边（参考图第一张卡的处理） */
        private fun bindFocus(symbol: String) {
            val focus = focusSymbol()
            val isFocus = symbol == focus
            if (showingFocus == isFocus) return
            showingFocus = isFocus
            val card = itemView as? TicketCardView
            if (card != null) {
                card.cardColor = ctx.getColor(
                    if (isFocus) R.color.fusion_card_focus else R.color.fusion_card
                )
                card.strokeColor = ctx.getColor(
                    if (isFocus) R.color.fusion_line_focus else R.color.fusion_line
                )
            } else {
                itemView.setBackgroundResource(
                    if (isFocus) R.drawable.bg_paper_card_focus else R.drawable.bg_paper_card
                )
            }
        }

        private fun bindMode(symbol: String) {
            val isFut = Store.isFutures(symbol)
            set(tvMode, if (isFut) "合约" else "现货")
            // 合约用砖红（唯一强调色），现货退到次文字色——徽标描边一律砖红
            val color = if (isFut) palette.brick else palette.ink2
            if (tvMode.currentTextColor != color) tvMode.setTextColor(color)
        }

        /** 局部绑定：只动价格区与次级指标 */
        fun bindPrice(symbol: String) {
            val t = TickerBus.prices[symbol]
            if (t == null || t.price <= 0.0) {
                set(tvPrice, "--")
                val hint = TickerBus.detail
                set(tvChange, if (hint.isBlank()) "等待行情" else hint)
                tint(tvChange, palette.ink3)
                setMetric(tvMeta, "量", "--")
                hide(tvHigh)
                bindSparkMeta(symbol)
                return
            }
            set(tvPrice, Fmt.price(t.price))
            set(tvChange, Fmt.pct(t.changePercent))
            tint(tvChange, colorOf(t.changePercent))

            // L3 第 1 位：量
            setMetric(tvMeta, "量", Fmt.compact(t.quoteVolume))

            // L3 第 2 位：24h 高。中继批量接口只回价格/涨跌/成交额，没有高低，
            // 此时不要显示「高 0」。
            if (t.high > 0.0) {
                setMetric(tvHigh, "高", Fmt.price(t.high))
                show(tvHigh)
            } else {
                hide(tvHigh)
            }

            // 迷你走势线：固定槽位 + 时间桶对齐，空槽留白（见 SparkSeries.slots）
            val view = sparkline
            if (view != null) {
                view.setValues(sparkSlots(symbol), colorOf(t.changePercent))
            }
            bindSparkMeta(symbol)
        }

        /**
         * 走势线一行的两个附属信息（v2.12.0）：
         *  - 当前横轴周期 chip：明确写出「5m ▾」，点一下切下一档，解决「看不出是几分钟」；
         *  - 最近一笔成交大单标记：30 分钟内有效，买红卖绿（跟随红涨绿跌设置），点击看明细。
         */
        private fun bindSparkMeta(symbol: String) {
            tvSparkPeriod?.let { tv ->
                val sec = SparkInterval.normalize(Store.config.sparkIntervalSec)
                val label = SparkInterval.shortLabel(sec) + " ▾"
                if (tv.text.toString() != label) tv.text = label
                tv.contentDescription = "走势线周期 ${SparkInterval.label(sec)}，点击切换"
            }
        }

        /**
         * 指标「标签 + 数值」双色：默认标签 paper_ink3、数值 paper_value。
         *
         * 强调项（波动 / 风险徽标）在参考图里是整组金色，所以额外开放 labelColor，
         * 让标签也跟着变色，而不是只有数字变金、标签还是灰的。
         *
         * 只在纯文本变化时重建 Spannable —— 每秒三次价格刷新里，指标大多不变，
         * 反复 new SpannableString 会造成无谓的 requestLayout。
         */
        private fun setMetric(
            tv: TextView,
            label: String,
            value: String,
            valueColor: Int = palette.value,
            space: Boolean = true,
            labelColor: Int = palette.ink3
        ) {
            val plain = when {
                label.isEmpty() -> value
                space -> "$label $value"
                else -> label + value
            }
            if (tv.text.toString() == plain) return

            val sp = SpannableString(plain)
            if (label.isNotEmpty()) {
                sp.setSpan(
                    ForegroundColorSpan(labelColor),
                    0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (value.isNotEmpty()) {
                sp.setSpan(
                    ForegroundColorSpan(valueColor),
                    label.length, plain.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tv.text = sp
        }

        private fun set(tv: TextView, value: String) {
            if (tv.text.toString() != value) tv.text = value
        }

        private fun tint(tv: TextView, color: Int) {
            if (tv.currentTextColor != color) tv.setTextColor(color)
        }

        private fun show(tv: TextView) {
            if (tv.visibility != View.VISIBLE) tv.visibility = View.VISIBLE
        }

        private fun hide(tv: TextView) {
            if (tv.text.isNotEmpty()) tv.text = ""
            if (tv.visibility != View.GONE) tv.visibility = View.GONE
        }

        private fun setEmphasis(tv: TextView, on: Boolean) {
            val face = if (on) serifBold else serifNormal
            if (tv.typeface != face) tv.typeface = face
        }

        /**
         * 涨跌配色：跟随设置页的「红涨绿跌」开关 [Store.config.redUp]。
         * - redUp = true（国内习惯，默认）：涨=红（paper_down）、跌=绿（up_green）
         * - redUp = false（国际习惯）：涨=绿（up_green）、跌=红（paper_down）
         * 开关切换后由 MainActivity 的 swRedUp 监听触发 notifyDataSetChanged() 重绑生效。
         */
        private fun colorOf(v: Double): Int {
            val redUp = Store.config.redUp
            return when {
                v > 0 -> if (redUp) palette.upRed else palette.upGreen
                v < 0 -> if (redUp) palette.upGreen else palette.upRed
                else -> palette.ink2
            }
        }
    }
}