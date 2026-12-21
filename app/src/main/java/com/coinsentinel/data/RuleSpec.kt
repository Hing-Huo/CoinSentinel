package com.coinsentinel.data

/**
 * 规则类型的**界面契约**：一个类型在编辑框里需要的全部元数据。
 *
 * 抽出来的原因：加一种规则原来要同时改五处 `when`（[AlertRule.describe]、引擎判定、
 * 回测判定、`RuleDialog` 的方向/提示、`RuleWindow` 的夹取）。漏掉任何一处都不会编译报错，
 * 而是表现为「能建规则但永远不响」「窗口被静默改小」这类线上才发现的错。
 *
 * 现在加一种规则只需要：
 *  1. [RuleType] 加一个枚举值；
 *  2. 这里加一个 [RuleSpec]；
 *  3. `engine/strategy` 里加一个 [com.coinsentinel.engine.strategy.Strategy] 并注册。
 *
 * 本文件只依赖 data 层，**不引用 engine**：阈值/窗口的合法性属于产品定义，
 * 引擎只是执行者，不能反过来约束「界面上能填什么」。
 */
data class RuleSpec(
    /** 窗口输入框上方的标签；空字符串表示不显示窗口 */
    val windowLabel: String = "观察窗口（秒）",
    /** 窗口输入框的默认值（**显示单位**，见 [windowUnit]） */
    val defaultWindow: Int = 60,
    /** 切换类型时给阈值输入框的默认值 */
    val defaultValue: String = "",
    /** 方向选项。空列表 = 该类型没有方向概念 */
    val dirOptions: List<DirOption> = emptyList(),
    /** 窗口显示单位。唐奇安按「根」输入，其余按秒 */
    val windowUnit: WindowUnit = WindowUnit.SECONDS,
    /** 阈值下限（含）。默认只挡 0，唐奇安允许 0（触线即报） */
    val minThreshold: Double = Double.MIN_VALUE,
    val maxThreshold: Double = Double.MAX_VALUE,
    val thresholdError: String = "请输入有效的阈值",
    /** 阈值输入框的占位提示，随方向/靠近-远离变化 */
    val thresholdHint: (dir: Int, far: Boolean) -> String = { _, _ -> "" },
    /** 窗口夹取。参数是**秒**（已按 [windowUnit] 换算），返回真正保存的值 */
    val fixWindow: (Int) -> RuleWindow.Fix = { raw -> RuleWindow.Fix(raw.coerceAtLeast(10)) },
    /** 规则的自然冷却（秒）。保存与回测必须用同一个值 */
    val cooldown: (windowSec: Int) -> Int = { 180 },
    /** 列表里的可读描述（不含附加条件/时段/联动，那部分由 AlertRule 拼） */
    val describe: (AlertRule) -> String,
    /** 是否依赖 5m 柱（只影响界面提示与引擎预热，不影响判定） */
    val needsBars: Boolean = false,
    /** 导入/手改 JSON 时允许的最大窗口（秒）。默认 24h，柱类策略可以更长 */
    val maxWindowSec: Int = RuleType.DAY_SEC,
    /** 能否回测。taker 占比在历史 K 线里没有字段 */
    val backtestable: Boolean = true,
    val backtestDisabledHint: String = ""
) {
    fun displayWindow(windowSec: Int): Int = when (windowUnit) {
        WindowUnit.SECONDS -> windowSec
        WindowUnit.BARS_5M -> windowSec / BAR_SEC
    }

    fun storeWindow(display: Int): Int = when (windowUnit) {
        WindowUnit.SECONDS -> display
        WindowUnit.BARS_5M -> display * BAR_SEC
    }

    companion object {
        const val BAR_SEC = 300
        /** 通道最长的根数（7 天 5m 柱） */
        const val MAX_BARS = 2016
        /**
         * 内存环实际要留的根数 = 通道长度 + 1。
         *
         * 判定需要「前 N 根通道」**加**「刚收盘那根」，也就是 N+1 根。
         * 环只留 [MAX_BARS] 时，用户把通道设成 2016 根（界面允许、夹取也放行）
         * 会永远取不到 2017 根，规则表现为「设到最大就再也不响」。
         */
        const val BUFFER_BARS = MAX_BARS + 1
        const val MAX_BAR_WINDOW_SEC = MAX_BARS * BAR_SEC
    }
}

enum class WindowUnit { SECONDS, BARS_5M }

data class DirOption(val label: String, val dir: Int, val far: Boolean = false)

object RuleSpecs {

    fun of(type: RuleType): RuleSpec = when (type) {
        RuleType.CROSS -> cross
        RuleType.CHANGE -> change
        RuleType.NEAR_EXTREME -> nearExtreme
        RuleType.VOLUME_SURGE -> volumeSurge
        RuleType.WICK_SPIKE -> wickSpike
        RuleType.TAKER_SURGE -> takerSurge
        RuleType.DONCHIAN -> donchian
    }

    private val cross = RuleSpec(
        defaultValue = "",
        dirOptions = listOf(
            DirOption("向上突破", 1),
            DirOption("向下跌破", -1)
        ),
        thresholdHint = { _, _ -> "价格，如 76000" },
        describe = { r ->
            if (r.dir >= 0) "价格 ≥ ${AlertRule.fmt(r.threshold)}"
            else "价格 ≤ ${AlertRule.fmt(r.threshold)}"
        }
    )

    private val change = RuleSpec(
        windowLabel = "窗口（秒）：86400 = 24 小时，60 = 1 分钟",
        defaultWindow = RuleType.DAY_SEC,
        defaultValue = "5",
        dirOptions = listOf(
            // dir = 0：双向。预载规则用它把「涨/跌」两条并成一条
            DirOption("涨跌都提醒（双向）", 0),
            DirOption("涨幅（向上）", 1),
            DirOption("跌幅（向下）", -1)
        ),
        thresholdHint = { dir, _ ->
            when {
                dir > 0 -> "涨幅百分比，如 5"
                dir < 0 -> "跌幅百分比，如 5"
                else -> "涨跌幅百分比，如 5（涨跌任一方向）"
            }
        },
        fixWindow = { raw ->
            when {
                raw > RuleType.DAY_SEC -> RuleWindow.Fix(
                    RuleType.DAY_SEC,
                    "窗口最长 86400 秒（24 小时），已按 24 小时保存"
                )
                // 注意是 >=：86400 本身是合法的一档，不能掉进下面的中间段
                raw >= RuleType.DAY_SEC -> RuleWindow.Fix(RuleType.DAY_SEC)
                raw > RuleWindow.TICK_HISTORY_SEC -> RuleWindow.Fix(
                    RuleWindow.TICK_HISTORY_SEC,
                    "这个窗口取不到那么早的数据，已按 35 分钟保存；要看更长的用 24h 涨跌"
                )
                else -> RuleWindow.Fix(raw.coerceAtLeast(10))
            }
        },
        cooldown = { win -> if (win >= RuleType.DAY_SEC) 900 else 240 },
        describe = { r ->
            // 窗口 24h 就是「24h 涨跌」，否则是「N 秒内涨跌」——同一个公式的两种说法
            val span = if (r.windowSec >= RuleType.DAY_SEC) "24h" else "${r.windowSec}s"
            val way = when {
                r.dir > 0 -> "涨"
                r.dir < 0 -> "跌"
                // dir = 0：双向，涨跌任一方向越界都报
                else -> "涨跌"
            }
            "$span 内$way ≥ ${AlertRule.fmt(r.threshold)}%"
        }
    )

    private val nearExtreme = RuleSpec(
        defaultValue = "2",
        dirOptions = listOf(
            DirOption("接近 24h 高点", 1, far = false),
            DirOption("自 24h 高点回撤", 1, far = true),
            DirOption("接近 24h 低点", -1, far = false),
            DirOption("自 24h 低点反弹", -1, far = true)
        ),
        thresholdHint = { _, far ->
            if (far) "回撤/反弹百分比，如 3" else "距高点/低点的百分比，如 2"
        },
        describe = { r ->
            val extreme = if (r.dir >= 0) "高点" else "低点"
            if (r.far) "自 24h $extreme ${if (r.dir >= 0) "回撤" else "反弹"} ≥ ${AlertRule.fmt(r.threshold)}%"
            else "距 24h $extreme ≤ ${AlertRule.fmt(r.threshold)}%"
        }
    )

    private val volumeSurge = RuleSpec(
        windowLabel = "统计窗口（秒，建议 300–600）",
        defaultWindow = 600,
        defaultValue = "2",
        minThreshold = 1.0000001,
        thresholdError = "放量倍数要大于 1（1 倍 = 和平时一样多）",
        thresholdHint = { _, _ -> "倍数，如 2.5（平时成交额的 2.5 倍）" },
        fixWindow = { raw ->
            RuleWindow.Fix(
                // 2026-11-05：上限 300 → 600 秒。5 分钟太短，一次持续 40 分钟的
                // 抛售被切成 8 个窗口，每个都「不够放量」；拉到 10 分钟才能看出
                // 「这一段时间的成交确实异常」。
                // 基线是前 5 个等长窗口（50 分钟），所以队列保留时长同步延到 65 分钟。
                raw.coerceIn(10, 600),
                if (raw > 600) "放量窗口最长 600 秒（10 分钟，更长取不到基线），已按 600 保存" else null
            )
        },
        cooldown = { 600 },
        // 卡片上必须写全：实盘还有「同窗口价格变化 ≥1%」这层门槛（见 VolumeSurgeStrategy），
        // 只写倍数会让用户困惑「明明设了 2 倍，为什么放量 3 倍却不响」。
        describe = { r ->
            "${r.windowSec}s 成交额 ≥ 平时 ${AlertRule.fmtExtra(r.threshold)} 倍（且价格变动 ≥1%）"
        }
    )

    private val wickSpike = RuleSpec(
        windowLabel = "观察窗口（秒，建议 30–120）",
        defaultValue = "0.5",
        thresholdHint = { _, _ -> "振幅百分比，如 0.5" },
        fixWindow = { raw ->
            RuleWindow.Fix(
                raw.coerceIn(10, RuleWindow.TICK_HISTORY_SEC),
                if (raw > RuleWindow.TICK_HISTORY_SEC) {
                    "插针窗口最长 35 分钟（更长取不到那么早的报价），已按 35 分钟保存"
                } else {
                    null
                }
            )
        },
        cooldown = { 300 },
        describe = { r -> "${r.windowSec}s 内振幅 ≥ ${AlertRule.fmtExtra(r.threshold)}%（上下都算）" }
    )

    private val takerSurge = RuleSpec(
        defaultValue = "60",
        minThreshold = 1.0,
        maxThreshold = 99.0,
        thresholdError = "主动买占比要填 1–99 之间的百分比",
        thresholdHint = { _, _ -> "占比，如 60（需中继 v5；纯 Gate 源不生效）" },
        cooldown = { 300 },
        describe = { r -> "5 分钟主动买占比 ≥ ${AlertRule.fmtExtra(r.threshold)}%" },
        backtestable = false,
        backtestDisabledHint = "主动买盘占比依赖实时数据，不支持历史回测"
    )

    /**
     * 唐奇安通道：收盘价突破前 N 根 5m 柱的最高价 / 最低价。
     *
     * 与 [RuleType.NEAR_EXTREME] 的区别：极值是「距 24h 高点还有多远」（靠近就报），
     * 唐奇安是「已经越过前 N 根的高点」（突破才报）。前者是位置，后者是事件。
     */
    private val donchian = RuleSpec(
        windowLabel = "通道长度（根，每根 5 分钟，如 20；新装需先攒够 N 根）",
        defaultWindow = 20,
        defaultValue = "0.3",
        dirOptions = listOf(
            DirOption("上轨突破（看涨）", 1),
            DirOption("下轨跌破（看跌）", -1),
            DirOption("上下轨都提醒（双向）", 0)
        ),
        windowUnit = WindowUnit.BARS_5M,
        minThreshold = 0.0,
        thresholdHint = { _, _ -> "突破缓冲百分比，如 0.3（0 = 触线即报）" },
        fixWindow = { raw ->
            // 柱子是 5 分钟一根，窗口必须对齐到整根；不对齐等于让用户以为
            // 自己在看 22 分钟通道，实际只用了 20 分钟的数据
            val bars = Math.round(raw.toDouble() / RuleSpec.BAR_SEC).toInt()
                .coerceIn(1, RuleSpec.MAX_BARS)
            val fixed = bars * RuleSpec.BAR_SEC
            when {
                bars < 1 -> RuleWindow.Fix(RuleSpec.BAR_SEC, "通道至少要 1 根 5 分钟柱")
                bars > RuleSpec.MAX_BARS -> RuleWindow.Fix(
                    RuleSpec.MAX_BAR_WINDOW_SEC,
                    "通道最长 ${RuleSpec.MAX_BARS} 根（7 天），已按上限保存"
                )
                fixed != raw -> RuleWindow.Fix(fixed, "通道长度按整根 5 分钟柱对齐，已改为 ${bars} 根")
                else -> RuleWindow.Fix(fixed)
            }
        },
        cooldown = { 300 },
        describe = { r ->
            val bars = (r.windowSec / RuleSpec.BAR_SEC).coerceAtLeast(1)
            val body = when {
                r.dir > 0 -> "突破 $bars 根 5m 通道上轨"
                r.dir < 0 -> "跌破 $bars 根 5m 通道下轨"
                else -> "$bars 根 5m 通道上/下轨突破"
            }
            if (r.threshold > 0.0) "$body ≥ ${AlertRule.fmtExtra(r.threshold)}%" else body
        },
        needsBars = true,
        maxWindowSec = RuleSpec.MAX_BAR_WINDOW_SEC
    )
}
