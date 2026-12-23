package com.coinsentinel.oss.data

/**
 * 历史数据落库的**纯逻辑**：时间桶、OHLC 聚合、CSV 转义。
 *
 * 单独拆出来是为了能在 JVM 单测里直接跑——Android 的 SQLite 在本地单测里不可用，
 * 但「桶对齐有没有差一根」「OHLC 的首尾有没有取反」这类错误恰恰最容易出，
 * 必须能脱离真机验证。
 */
object MarketHistoryCore {

    const val M5 = 300_000L
    const val H1 = 3_600_000L
    const val D1 = 86_400_000L

    // 指标名与 PC 端 bars.db 对齐，导出后可直接合并。
    //
    // 但**只有同源才能同名**：price/funding 来自币安，与 bars.db 一致；
    // 而 oi/mark/多空/taker 来自 Gate，与 bars.db 里的币安序列**不是一条曲线**。
    // 实测同一时刻 BTC：Gate 单边持仓 2.26B，币安 7.5B（差 3.3 倍）；
    // 混成同名 metric 后，导入 bars.db 会在接缝处出现 70% 断崖，静默污染研究数据。
    // 所以 Gate 来源一律带 `_gate` 后缀，绝不与币安序列混用。
    const val METRIC_PRICE = "price"
    /**
     * 秒级价格采样（行情卡迷你走势线用）。
     *
     * 与 5m 聚合的 [METRIC_PRICE] 分开：秒级采样量大得多，不能跟着 45 天的
     * raw 保留一起留着（见 MarketHistory.SEC_KEEP_MS）。
     */
    const val METRIC_PRICE_1S = "price_1s"
    /** 持仓量名义价值（USD），Gate 单边（position_size × quanto_multiplier × 标记价） */
    const val METRIC_OI_GATE = "oi_gate"
    /** 持仓量币数（Gate）。单独一个名字，绝不能和 USD 混在同一个 metric 里 */
    const val METRIC_OI_COIN_GATE = "oi_coin_gate"
    const val METRIC_MARK_GATE = "mark_gate"
    const val METRIC_LS_ALL_GATE = "ls_all_gate"
    const val METRIC_LS_TOP_GATE = "ls_top_gate"
    const val METRIC_TAKER_GATE = "taker_gate"

    /**
     * 八家聚合持仓（聚合接口），**单边名义额 USD**。
     *
     * 与上面几个 `_gate` 序列**不是一条曲线**：这是币安+Gate+Hyperliquid+OKX+Bybit+Bitget 的合计，
     * 各家都是标准单边口径，**不做任何 ×2**（2026-11-01 修正：上一版统一乘成双边，
     * 导致 App 显示的持仓量正好是真值的两倍）。数值量级与单所差一个数量级，
     * 混进同名 metric 会让导入 bars.db 时出现断崖，所以单独命名。
     */
    const val METRIC_OI_AGG = "oi_agg"
    const val METRIC_OI_COIN_AGG = "oi_coin_agg"
    const val METRIC_MARK_AGG = "mark_agg"

    /**
     * 币安单所持仓（2026-11-26 起 App 的采集口径）。
     *
     * 为什么不是直接写进 `oi_agg`：历史 `oi_agg` 行是八家合计（BTC ≈27B），
     * 币安单所只有 ≈8.4B，同名会在换版那一刻出现 3.2 倍断崖，污染已导出的研究数据。
     * 单独命名后，`oi_agg` 保持原样不新增点，新数据落在 `oi_binance`，谁要哪种口径取哪种。
     */
    const val METRIC_OI_BINANCE = "oi_binance"
    const val METRIC_OI_COIN_BINANCE = "oi_coin_binance"
    const val METRIC_MARK_BINANCE = "mark_binance"

    /** 持仓量采集口径。三个口径的量级互不相同，metric 名必须分开。 */
    enum class OiCaliber {
        /** 聚合接口 八家合计（v2.2 ~ 2026-11-26） */
        AGG,
        /** 币安单所（当前口径） */
        BINANCE,
        /** Gate 单所兜底（币安没有该合约时） */
        GATE
    }

    /** 按口径取 (持仓USD, 持仓币数, 标记价) 三个 metric 名 */
    fun oiMetricNamesOf(caliber: OiCaliber): Triple<String, String, String> = when (caliber) {
        OiCaliber.AGG -> Triple(METRIC_OI_AGG, METRIC_OI_COIN_AGG, METRIC_MARK_AGG)
        OiCaliber.BINANCE -> Triple(METRIC_OI_BINANCE, METRIC_OI_COIN_BINANCE, METRIC_MARK_BINANCE)
        OiCaliber.GATE -> Triple(METRIC_OI_GATE, METRIC_OI_COIN_GATE, METRIC_MARK_GATE)
    }

    /**
     * OI 采样按来源分流：聚合写 `_agg`，Gate 兜底写 `_gate`。
     *
     * 两者量级差一个数量级（BTC：八家合计约 27B vs Gate 约 2.26B），
     * 同名会让导入 `bars.db` 时出现断崖，也会让行情页把单所当全市场。
     */
    fun oiMetricNames(aggregated: Boolean): Triple<String, String, String> =
        if (aggregated) {
            Triple(METRIC_OI_AGG, METRIC_OI_COIN_AGG, METRIC_MARK_AGG)
        } else {
            Triple(METRIC_OI_GATE, METRIC_OI_COIN_GATE, METRIC_MARK_GATE)
        }
    /** 资金费率：来自币安，与 bars.db 同源同口径 */
    const val METRIC_FUNDING = "funding"

    /** 把时间戳对齐到 [size] 的整数倍（向下取整） */
    fun bucket(ts: Long, size: Long): Long {
        if (size <= 0L) return ts
        val r = ts % size
        return if (r < 0) ts - r - size else ts - r
    }

    /** 严格早于该时刻的数据视为「过期」，可压缩/清理 */
    fun cutoff(now: Long, keepMs: Long): Long = now - keepMs

    data class SnapRow(
        val symbol: String,
        val metric: String,
        val ts: Long,
        val value: Double
    )

    data class BarRow(
        val symbol: String,
        val metric: String,
        val interval: String,
        val ts: Long,
        val o: Double,
        val h: Double,
        val l: Double,
        val c: Double,
        /** 成交额（仅价格柱有意义）。旧库没有这一列，默认 0 */
        val v: Double = 0.0
    )

    /** 一根正在聚合的 OHLC。价格 tick 持续喂进来，桶切换时结算成 BarRow。 */
    class Agg(
        val bucket: Long,
        var o: Double,
        var h: Double,
        var l: Double,
        var c: Double,
        /** 本桶累计成交额：由 ticker 的 24h 累计成交额逐次差分累加 */
        var v: Double = 0.0
    ) {
        fun offer(p: Double) {
            if (p > h) h = p
            if (p < l) l = p
            c = p
        }

        /**
         * 累加成交额增量。
         *
         * 行情源给的是**24h 滚动累计值**，只能靠前后两次差分得到区间成交额。
         * 差值为负说明 24h 窗口发生了回卷（老数据被挤出去），这时不能当成负成交额，
         * 直接丢弃这一次增量——少算一小段，好过把累计值当成区间值算出天文数字。
         */
        fun addVolume(dq: Double) {
            if (dq.isFinite() && dq > 0.0) v += dq
        }

        fun toBar(symbol: String, metric: String, interval: String): BarRow =
            BarRow(symbol, metric, interval, bucket, o, h, l, c, v)
    }

    /**
     * 合并同一根桶的两段 OHLC（压缩边界必然发生）。
     *
     * 压缩的 cut 只会向前推进，所以**库里已有的那段一定更早**：
     * 保留旧 open、high/low 取并集、close 用新值。
     *
     * 不合并会怎样（已用 SQL 复现）：cut 落在整点桶中间时，
     * 第二轮压缩只拿到该桶的后半段，`INSERT OR REPLACE` 把前半段整段冲掉——
     * 1 小时柱从 o=100/h=110 变成 o=111/h=111，静默丢 11 个采样点。
     */
    fun mergeBar(old: BarRow, incoming: BarRow): BarRow = incoming.copy(
        o = old.o,
        h = maxOf(old.h, incoming.h),
        l = minOf(old.l, incoming.l),
        c = incoming.c,
        // 两段在时间上不重叠，成交额相加；旧库没有 v 列时旧值是 0，等于直接用新值
        v = old.v + incoming.v
    )

    /** CSV 单元格转义：逗号 / 引号 / 换行都要包起来 */
    fun csvEscape(s: String): String {
        val safe = HistoryExport.csvTextGuard(s)
        if (safe.indexOf(',') < 0 && safe.indexOf('"') < 0 &&
            safe.indexOf('\n') < 0 && safe.indexOf('\r') < 0
        ) return safe
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }

    /** 一行 CSV；Double 非有限值写空，避免导出后 Excel 里出现 NaN 字符串 */
    fun csvLine(vararg cells: Any?): String = cells.joinToString(",") { c ->
        when (c) {
            null -> ""
            is Double -> if (c.isFinite()) c.toString() else ""
            is Float -> if (c.isFinite()) c.toString() else ""
            else -> csvEscape(c.toString())
        }
    }
}
