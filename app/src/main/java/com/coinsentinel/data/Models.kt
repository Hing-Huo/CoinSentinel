package com.coinsentinel.data

import org.json.JSONObject

/**
 * 规则类型（v2.3.21 起 7 种）。
 *
 * 收敛的判据只有一条：**两个类型是不是同一个判断的不同说法**。
 * 原来的 13 种里有一半是这种重复，用户在弹窗里看到「24h 涨幅」「短时急涨」
 * 分不清该选哪个，配置错的代价是规则不响或乱响。
 *
 * 合并后的对应关系（旧规则在 [AlertRule.fromJson] 里自动迁移，不会丢）：
 *  - [CROSS]        ← 价格向上突破 / 价格向下跌破
 *  - [CHANGE]       ← 24h 涨幅 / 24h 跌幅 / 短时急涨 / 短时急跌（窗口 24h 即 24h 涨跌）
 *  - [NEAR_EXTREME] ← 接近高点 / 接近低点 / 自高点回撤 / 自低点反弹（方向 + 靠近/远离）
 *  - [VOLUME_SURGE]、[WICK_SPIKE]、[TAKER_SURGE] 原样保留
 *  - [DONCHIAN]     ← 新增：N 根 5m 柱的唐奇安通道突破
 *
 * 每个类型的界面元数据在 [RuleSpecs]，判定逻辑在 `engine/strategy`。加类型时
 * 三处各加一条即可，不再散落在引擎/回测/弹窗的 `when` 里。
 */
enum class RuleType(
    val label: String,
    val short: String,
    val needWindow: Boolean,
    /** 需要用户选方向（向上/向下，或高点/低点） */
    val needDir: Boolean
) {
    CROSS("价格穿越", "穿越", false, true),

    CHANGE("涨跌幅", "涨跌", true, true),

    NEAR_EXTREME("距 24h 极值", "极值", false, true),

    /**
     * 放量异动：最近一段时间成交额相对平时放大到阈值倍数。
     *
     * 补的是「价格没怎么动、但量爆了」这类行情——v1.71 及以前所有条件都只看价格，
     * 2026-10-24 22:15 那次 BTC 五分钟放量 50 倍、价格只跌 0.75%，一条都触发不了。
     */
    VOLUME_SURGE("放量异动", "放量", true, false),

    /**
     * 瞬时插针：窗口内最高最低的振幅（不看首尾方向）。
     *
     * 与涨跌幅的区别：插针是「跌下去又拉回来」，首尾几乎没变，
     * 涨跌幅只看首尾差，正好漏掉这种形态。
     */
    WICK_SPIKE("瞬时插针", "插针", true, false),

    /**
     * 主动买盘占优：最近 5 分钟 taker 主动买成交额占总额的比例超过阈值。
     *
     * 与放量的区别：放量只说"有人在成交"，这个说**是谁在吃单**。
     * 同样是 50 倍量，主动买占 65% 和占 35%，含义完全相反。
     *
     * 数据来自中继 v5 的 `takerBuyRatio`（5 分钟 K 线的 takerBuyQuote / quoteVolume）；
     * 中继没升级时该值为 0，规则自动不触发（不会误报）。
     */
    TAKER_SURGE("主动买盘占优", "买盘", false, false),

    /**
     * 唐奇安通道：收盘价突破前 N 根 5m 柱的最高价（上轨）或最低价（下轨）。
     *
     * 与 [NEAR_EXTREME] 的区别必须说清楚，否则用户会以为两个是重复的：
     *  - 极值是**位置**：「距 24h 高点还有 1%」就提醒，不管有没有真的突破；
     *  - 唐奇安是**事件**：「已经越过前 N 根的高点」才提醒。
     *
     * 数据来自本地 5m 柱缓冲（[BarWindow]），不是 35 分钟的价格队列，
     * 所以窗口可以到 7 天。判定在**柱子收盘时**做一次，盘中刺穿不算。
     */
    DONCHIAN("唐奇安通道", "通道", true, true);

    /**
     * 触发后是否需要「价格回到阈值另一侧」才重新装填。
     *
     * 放量 / 插针是事件型：一波行情里可能连着响几下，靠 `cooldownSec` 节流；
     * 其余（穿越 / 涨跌 / 极值 / 主动买盘）靠 armed 保证「同一波只响一次」，
     * 回退到阈值另一侧才重新装填。
     *
     * 回测和规则状态说明都引用这一份定义，避免三处各写各的。
     */
    val needArmed: Boolean get() = this != VOLUME_SURGE && this != WICK_SPIKE

    companion object {
        /** 24h 涨跌用 86400 秒表示，不再需要单独的「24h 涨跌」类型 */
        const val DAY_SEC = 86_400
    }
}

/**
 * 附加条件：主条件命中后还要同时满足的第二道判断（逻辑与）。
 *
 * 用途是把"单条件报警"升级成"双条件确认"，例如
 * 「价格突破 65000 **且** 持仓量同步增加 3%」，用来过滤掉无量突破这类假信号。
 *
 * v1.85 起从 10 种收到 6 种：涨跌、持仓、资金费率三种原先各有向上/向下两个枚举，
 * 而方向本来就是 [AlertRule.extraDir] 一个字段的事，不值两个入口。
 * 「24h 成交额」这个条件直接删掉——它和「放量异动」规则表达的是同一件事。
 *
 * 注：持仓量附加条件已下线；旧规则中的 OI 条件在迁移时降级为无条件。
 */
enum class ExtraCond(
    val label: String,
    val unit: String,
    val needOi: Boolean,
    /** 是否需要用户选方向（涨/跌、增/减、正/负费率） */
    val needDir: Boolean
) {
    NONE("无条件", "", false, false),
    PRICE_ABOVE("且价格高于", "", false, false),
    PRICE_BELOW("且价格低于", "", false, false),
    CHANGE("且涨跌幅", "%", false, true),
    FUNDING("且资金费率", "%", false, true)
}

/**
 * 打扰级别。同一条规则在不同时段该不该吵人，是这个应用最容易被卸载的地方：
 * 一条「BNB 涨 2%」的规则白天想响，凌晨三点只想在通知栏留个记录。
 */
enum class Severity(val label: String, val short: String) {
    RING("响铃 + 通知 + 全屏", "响铃"),
    NOTIFY("仅通知（不响铃）", "通知"),
    SILENT("完全静默（只记历史并推送）", "静默")
}

/**
 * 联动条件：除了主条件，还要求**另一个币种**同时满足某个状态。
 *
 * 典型用法：「ETH 突破 2500 且 BTC 24h 涨幅 ≥ 2%」——单看 ETH 容易追到
 * 逆势假突破，加上大盘同向这个约束能过滤掉一大半。
 */
enum class LinkCond(val label: String, val unit: String, val negate: Boolean = false) {
    NONE("不联动", ""),
    CHANGE_UP("联动币 24h 涨幅 ≥", "%"),
    CHANGE_DOWN("联动币 24h 跌幅 ≥", "%", negate = true),
    PRICE_ABOVE("联动币价格 ≥", ""),
    PRICE_BELOW("联动币价格 ≤", ""),
    SPIKE_UP("联动币 15 分钟涨 ≥", "%"),
    SPIKE_DOWN("联动币 15 分钟跌 ≥", "%", negate = true)
}

data class AlertRule(
    var id: String,
    var symbol: String,
    var type: RuleType,
    var threshold: Double,
    var windowSec: Int = 60,
    /**
     * 方向：+1 = 向上 / 高点，-1 = 向下 / 低点。
     *
     * 收敛类型后方向成了一个字段，而不是两个枚举值。
     * 只对 [RuleType.needDir] 为真的类型有意义（其余类型恒为 +1，不参与判定）。
     */
    var dir: Int = 1,
    /**
     * 「远离」而不是「靠近」。仅 [RuleType.NEAR_EXTREME] 使用：
     * `far=false` 是「接近 24h 高点 ≤ x%」，`far=true` 是「自高点回撤 ≥ x%」。
     * 两者算的是同一个距离，只是不等号方向相反，所以合成一个类型 + 一个开关。
     */
    var far: Boolean = false,
    var enabled: Boolean = true,
    var armed: Boolean = true,
    var lastFireAt: Long = 0L,
    var cooldownSec: Int = 180,
    /** 附加条件（与主条件同时成立才报警） */
    var extra: ExtraCond = ExtraCond.NONE,
    /** 附加条件的阈值，含义由 extra.unit 决定 */
    var extraValue: Double = 0.0,
    /** 附加条件的方向：+1 = 涨/增/正，-1 = 跌/减/负（仅 extra.needDir 为真时有意义） */
    var extraDir: Int = 1,
    /** 打扰级别：响铃 / 仅通知 / 静默 */
    var severity: Severity = Severity.RING,
    /**
     * 重复提醒间隔（分钟）。0 = 只提醒一次（穿越型规则原来就是一次性装填）。
     * 大于 0 时，只要价格还在阈值外就按这个间隔再提醒一次——
     * 「涨上去之后一直没下来」是用户很关心、但旧版再也收不到消息的情况。
     */
    var repeatMin: Int = 0,
    /** 规则生效时段（小时 0–23）。起止相同表示全天生效。支持跨零点，如 23 点到 8 点 */
    var activeFromHour: Int = 0,
    var activeToHour: Int = 0,
    /** 联动币种（空 = 不联动） */
    var linkSymbol: String = "",
    var linkCond: LinkCond = LinkCond.NONE,
    var linkValue: Double = 0.0,
    /**
     * 上一次参与判定的 5m 柱时间戳（仅 [RuleType.DONCHIAN] 用，不落 JSON）。
     *
     * 唐奇安按「柱收盘」评估，同一根柱只能判一次：否则盘中每次刺穿都会命中，
     * 冷却期间价格回撤又会被重新装填，5 分钟里能连报三四次。
     * 不序列化是刻意的——重启后重判最后一根已收盘柱最多多一次，不影响正确性；
     * 而把它写进 JSON 会让规则文件随行情每秒变化，备份/同步都变得没有意义。
     */
    var lastBarTs: Long = 0L
) {
    /**
     * 内容相等（忽略对象身份）。
     *
     * AlertRule 是 data class，但字段都是 `var`，而 `equals` 用的是引用相等——
     * 引擎线程会就地改 `armed` / `lastFireAt`，主线程拿到的还是同一个对象，
     * 所以 `==` 判断不出「内容变了」。
     *
     * 列表 DiffUtil 需要一个「内容是否相同」的判断：展示上关心的字段
     * （阈值、类型、启用状态、描述文案）一样时就不必重绑那一行。
     */
    fun contentEquals(other: AlertRule): Boolean =
        id == other.id &&
            symbol == other.symbol &&
            type == other.type &&
            threshold == other.threshold &&
            windowSec == other.windowSec &&
            dir == other.dir &&
            far == other.far &&
            enabled == other.enabled &&
            cooldownSec == other.cooldownSec &&
            extra == other.extra &&
            extraValue == other.extraValue &&
            extraDir == other.extraDir &&
            severity == other.severity &&
            repeatMin == other.repeatMin &&
            activeFromHour == other.activeFromHour &&
            activeToHour == other.activeToHour &&
            linkSymbol == other.linkSymbol &&
            linkCond == other.linkCond &&
            linkValue == other.linkValue &&
            // 上次触发时间也算内容：卡片上那行「上次触发 X 分钟前」依赖它，
            // 不算的话规则触发后列表不会更新显示
            lastFireAt == other.lastFireAt

    /**
     * 列表渲染指纹：这一行**画出来长什么样**的字符串摘要。
     *
     * 为什么需要它，而不是直接用 `contentEquals` 或 `==`：
     * 对话框编辑规则走的是 `existing.apply { threshold = ... }`，也就是**原地修改同一个对象**。
     * 这时新旧列表里装的是同一个实例，任何基于对象的比较（data class 的 equals、
     * contentEquals）都会返回「相同」——自己当然等于自己，字段改没改都一样。
     * 结果就是 DiffUtil 判定「无变化」，列表永远停在旧文案上（v1.86 的真实 bug）。
     *
     * 指纹是**值**：同一个对象被改过字段，指纹就不同，列表才会重绘。
     *
     * 刻意**不含 lastFireAt**：那个字段每触发一次就变，放进来会让列表在告警密集时
     * 莫名其妙地整行重绑。卡片上那行相对时间刷新慢一点无所谓，优先保证不卡。
     */
    fun renderKey(): String = "$id|$symbol|${type.name}|$enabled|${describe()}"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("symbol", symbol)
        put("type", type.name)
        // 三个 double 字段必须过 sanitize：JSONObject.put(name, NaN) 会抛
        // JSONException("Forbidden numeric value")，而 saveRules 由多个 UI 回调直接调用，
        // 一条坏规则就能让**整份规则列表**存不进去，还顺带崩掉界面。
        // 出口兜底比在每个入口记得校验更可靠——全项目 115 处 toDoubleOrNull，漏一处就够了。
        put("threshold", Numbers.sanitize(threshold, 0.0))
        put("windowSec", windowSec)
        put("dir", dir)
        put("far", far)
        put("enabled", enabled)
        put("armed", armed)
        put("lastFireAt", lastFireAt)
        put("cooldownSec", cooldownSec)
        put("extra", extra.name)
        put("extraValue", Numbers.sanitize(extraValue, 0.0))
        put("extraDir", extraDir)
        put("severity", severity.name)
        put("repeatMin", repeatMin)
        put("activeFromHour", activeFromHour)
        put("activeToHour", activeToHour)
        put("linkSymbol", linkSymbol)
        put("linkCond", linkCond.name)
        put("linkValue", Numbers.sanitize(linkValue, 0.0))
    }

    fun describe(): String = buildString {
        // 描述文案属于类型自己的定义，放在 [RuleSpecs] 里：
        // 加一种规则时不必再回来改这里，也不会出现「类型加了、描述漏了」
        // 而静默显示成上一种规则文案的情况。
        append(RuleSpecs.of(type).describe(this@AlertRule))
        if (extra != ExtraCond.NONE) append("  ").append(extraText())
        if (repeatMin > 0) append(" · 每 ").append(repeatMin).append(" 分钟重提")
        if (activeFromHour != activeToHour) {
            append(" · ").append(hourText(activeFromHour)).append("–")
                .append(hourText(activeToHour)).append(" 点生效")
        }
        if (linkCond != LinkCond.NONE && linkSymbol.isNotBlank()) {
            // label 形如「24h 跌幅 ≥」，统一成「label 空格 负号 数值 单位」
            append(" · ").append(linkSymbol).append(' ')
                .append(linkCond.label.substringAfter(' ').trim())
                .append(' ')
                .append(if (linkCond.negate) "-" else "")
                .append(fmtExtra(linkValue)).append(linkCond.unit)
        }
    }

    /** 时段文案：23 点 / 08 点 */
    private fun hourText(h: Int): String = Fmt.f("%02d", ((h % 24) + 24) % 24)

    /**
     * 附加条件的可读说明。
     *
     * 方向词拼在文字里，而不是靠阈值带负号：`且跌幅 ≥ -5%` 数学上等价于
     * `且跌幅 ≥ 5%`，但用户读到的是一句别扭的话，会怀疑自己填错了。
     */
    fun extraText(): String = when (extra) {
        ExtraCond.NONE -> ""
        ExtraCond.PRICE_ABOVE -> "且价格高于 ${fmt(extraValue)}"
        ExtraCond.PRICE_BELOW -> "且价格低于 ${fmt(extraValue)}"
        ExtraCond.CHANGE ->
            "且${if (extraDir >= 0) "涨" else "跌"}幅 ≥ ${fmtExtra(extraValue)}%"
        ExtraCond.FUNDING ->
            if (extraDir >= 0) "且费率 ≥ ${fmtExtra(extraValue)}%"
            else "且费率 ≤ -${fmtExtra(extraValue)}%"
    }

    /** 附加条件的可读说明，供规则列表第二行展示 */
    fun describeExtra(): String = extraText()

    companion object {
        /** 附加条件的数值展示：百分比去尾零，价格仍用 [fmt] */
        internal fun fmtExtra(v: Double): String {
            if (v >= 1000) return Fmt.f("%.2f", v)
            val body = if (v >= 1) Fmt.f("%.2f", v) else Fmt.f("%.4f", v)
            return if (body.contains(".")) body.trimEnd('0').trimEnd('.') else body
        }

        fun fmt(v: Double): String {
            val body = if (v >= 100) Fmt.f("%.2f", v) else if (v >= 1) Fmt.f("%.4f", v) else Fmt.f("%.6f", v)
            // 去掉无意义的尾零：9.5000% → 9.5%、90000.00 → 90000。
            // 阈值按币定标后大量出现 9.5 / 13.5 / 17.5 这类值，四位小数在列表里
            // 既占宽度又难读（"24h 内涨跌 ≥ 17.5000%"）。
            return if (body.contains('.')) body.trimEnd('0').trimEnd('.') else body
        }

        fun fromJson(o: JSONObject): AlertRule {
            // 旧名字在这里一次性翻译成新类型（v1.85 类型收敛）。
            // 备份文件、SharedPreferences 里的老规则、用户手改的 JSON 都走这条路，
            // 所以翻译必须覆盖 v1.84 及以前出现过的每一个枚举名——
            // 漏一个就会静默退化成「价格穿越」，规则从此按别的语义报警。
            val rawType = o.optString("type", "CROSS")
            val rawWindow = o.optInt("windowSec", 60)
            val parsed = Lexicon.migrateType(rawType)
            val t = parsed.type
            val tSpec = RuleSpecs.of(t)
            val windowSec = Lexicon.migrateWindow(rawType, rawWindow)
                // 上限按类型取：唐奇安用 5m 柱，最长 7 天（604800 秒）；
                // 其余类型仍按 24h 夹。写死 DAY_SEC 会把导入的 60 根（5 小时）以上
                // 唐奇安规则静默缩成 288 根（1 天），通道长度直接少一半。
                .coerceIn(10, tSpec.maxWindowSec)
            // 这里刻意**不做**「按整根柱对齐」：fromJson 是备份恢复的最后一道关口，
            // 必须保证 toJson→fromJson 逐字段不变（属性测试会钉住）。
            // 对齐发生在编辑框（RuleWindow）与导入（RulesFile）：外部 JSON 走那两个入口，
            // 自家 rules.json 只会存对齐后的值。
            val ex = Lexicon.migrateExtra(o.optString("extra", ExtraCond.NONE.name))

            val sev = try {
                Severity.valueOf(o.optString("severity", Severity.RING.name))
            } catch (e: Exception) {
                Severity.RING
            }
            val link = try {
                LinkCond.valueOf(o.optString("linkCond", LinkCond.NONE.name))
            } catch (e: Exception) {
                LinkCond.NONE
            }
            // 阈值必须是有限数。
            //
            // 这里不能用 optDouble：它对字符串 "NaN" 会**静默退回 fallback**，
            // 读出来是 0.0 —— 一条「价格 ≥ 0」的规则，恒成立，比静默更糟，
            // 而且从数据上完全看不出它原来是坏的。所以自己取值，让非法值
            // 以 NaN 的形式露出来，再据此判定。
            //
            // 判定方式选「置为已暂停」而不是「钳到某个边界值」：
            // 钳位会让用户看到一个自己没输过的数字，他只会更困惑；
            // 已暂停是在列表里一眼可见的状态，删还是改由他决定。
            val thresholdRaw = finiteOrNull(o, "threshold")
            // 「缺这个键」和「有这个键但是坏值」必须分开：
            // 缺键是老备份/构造中的对象，按默认值正常启用就好；
            // 有键却是 NaN/Infinity 才是真的坏了，那种才停用。
            val thresholdBad = o.has("threshold") && thresholdRaw == null
            return AlertRule(
                id = o.optString("id", ""),
                symbol = o.optString("symbol", ""),
                type = t,
                threshold = thresholdRaw ?: 0.0,
                // 范围夹紧放在这里而不是弹窗里：导入的 JSON、未来可能的同步、手改配置
                // 都走同一个入口。cooldownSec=0 会让事件型规则每个 tick 弹一条，
                // windowSec=0 会让窗口恒为当前价（永远不触发），都是真实可造的坏数据。
                //
                // 上限是 24h：涨跌幅规则用「窗口 = 1 天」表示 24h 涨跌，
                // 夹到 3600 会把所有 24h 涨跌规则悄悄变成 1 小时规则。
                windowSec = windowSec,
                // 新字段优先；老备份没有这两个键时用迁移结果兜底
                dir = if (o.has("dir")) o.optInt("dir", parsed.dir) else parsed.dir,
                far = if (o.has("far")) o.optBoolean("far", parsed.far) else parsed.far,
                enabled = o.optBoolean("enabled", true) && !thresholdBad,
                armed = o.optBoolean("armed", true),
                lastFireAt = o.optLong("lastFireAt", 0L),
                cooldownSec = o.optInt("cooldownSec", 180).coerceIn(30, 86_400),
                extra = ex.cond,
                // 附加/联动的阈值非法时退回 0（等价于「该条件恒满足」）。
                // 这两个是「再加一层限制」，退回最宽松比退回最严格安全：
                // 前者最多多报一次，后者会把主规则永久拦死且用户无从发现。
                extraValue = finiteOrNull(o, "extraValue") ?: 0.0,
                extraDir = if (o.has("extraDir")) o.optInt("extraDir", ex.dir) else ex.dir,
                severity = sev,
                repeatMin = o.optInt("repeatMin", 0).coerceIn(0, 1440),
                activeFromHour = normalizeHour(o.optInt("activeFromHour", 0)),
                activeToHour = normalizeHour(o.optInt("activeToHour", 0)),
                linkSymbol = o.optString("linkSymbol", ""),
                linkCond = link,
                linkValue = finiteOrNull(o, "linkValue") ?: 0.0
            )
        }

        /** 越界小时归一到 0–23，避免显示「24 点」而引擎按 0 点算 */
        private fun normalizeHour(h: Int): Int = ((h % 24) + 24) % 24

        /**
         * 取一个**有限**的 double；缺失、非数字、NaN、±Infinity 一律返回 null。
         *
         * 存在的理由是 `optDouble` 的两处行为都不能用：
         *  - 对字符串 "NaN" 退回 fallback（看起来读到了 0，实际数据是坏的）；
         *  - 对真正的 NaN 原样返回（后续所有比较恒 false）。
         * 两种都得靠调用方自己区分「没有」和「有但是坏的」。
         */
        private fun finiteOrNull(o: JSONObject, key: String): Double? {
            val v = when (val raw = o.opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.toDoubleOrNull()
                else -> null
            } ?: return null
            return if (v.isFinite()) v else null
        }
    }

    /**
     * 旧枚举名 → 新模型的翻译表。
     *
     * 单独放一个对象是为了能被单测直接调用：迁移逻辑写在 [fromJson] 里面时，
     * 只能靠「造一个 JSON 再断言」间接验证，漏掉一个名字也看不出来。
     */
    object Lexicon {

        data class Migrated(val type: RuleType, val dir: Int, val far: Boolean)
        data class MigratedExtra(val cond: ExtraCond, val dir: Int)

        /**
         * 旧枚举名 → 新类型的翻译。
         *
         * 窗口的改写不在这里：它要按类型给不同上限，由 [migrateWindow] 单独负责。
         * （早先这里多带了一个 windowSec 参数却从未使用，容易让人以为窗口也在这里迁移。）
         */
        fun migrateType(raw: String): Migrated = when (raw) {
            // —— 新的 6 种：原样（方向、靠近/远离从字段读，这里给默认值）
            "CROSS" -> Migrated(RuleType.CROSS, 1, false)
            "CHANGE" -> Migrated(RuleType.CHANGE, 1, false)
            "NEAR_EXTREME" -> Migrated(RuleType.NEAR_EXTREME, 1, false)
            "VOLUME_SURGE" -> Migrated(RuleType.VOLUME_SURGE, 1, false)
            "WICK_SPIKE" -> Migrated(RuleType.WICK_SPIKE, 1, false)
            "TAKER_SURGE" -> Migrated(RuleType.TAKER_SURGE, 1, false)
            "DONCHIAN" -> Migrated(RuleType.DONCHIAN, 1, false)

            // —— v1.84 及以前（13 种）
            "UP_CROSS" -> Migrated(RuleType.CROSS, 1, false)
            "DOWN_CROSS" -> Migrated(RuleType.CROSS, -1, false)
            // 24h 涨跌：窗口记成 1 天。原来这两个类型不看窗口，迁移后必须显式写上，
            // 否则窗口沿用老备份里的 60 秒，24h 规则会变成「1 分钟涨 5%」。
            "CHANGE_UP" -> Migrated(RuleType.CHANGE, 1, false)
            "CHANGE_DOWN" -> Migrated(RuleType.CHANGE, -1, false)
            "SPIKE_UP" -> Migrated(RuleType.CHANGE, 1, false)
            "SPIKE_DOWN" -> Migrated(RuleType.CHANGE, -1, false)
            "NEAR_HIGH" -> Migrated(RuleType.NEAR_EXTREME, 1, false)
            "NEAR_LOW" -> Migrated(RuleType.NEAR_EXTREME, -1, false)
            "DRAWDOWN" -> Migrated(RuleType.NEAR_EXTREME, 1, true)
            "REBOUND" -> Migrated(RuleType.NEAR_EXTREME, -1, true)

            // 未知类型（回退版本、手改文件）→ 价格穿越，方向向上。
            // 不认识的规则至少还能在原价位附近提醒，比静默失效好。
            else -> Migrated(RuleType.CROSS, 1, false)
        }

        /** 老备份里 24h 涨跌类的窗口要改写成 1 天；其余保持原窗口 */
        fun migrateWindow(raw: String, windowSec: Int): Int = when (raw) {
            "CHANGE_UP", "CHANGE_DOWN" -> RuleType.DAY_SEC
            else -> windowSec
        }

        fun migrateExtra(raw: String): MigratedExtra = when (raw) {
            "CHANGE_UP" -> MigratedExtra(ExtraCond.CHANGE, 1)
            "CHANGE_DOWN" -> MigratedExtra(ExtraCond.CHANGE, -1)
            "OI_UP", "OI_DOWN" -> MigratedExtra(ExtraCond.NONE, 1)
            "FUNDING_ABOVE" -> MigratedExtra(ExtraCond.FUNDING, 1)
            "FUNDING_BELOW" -> MigratedExtra(ExtraCond.FUNDING, -1)
            // 「24h 成交额 ≥ x 亿」没有替代品，也不值得为它留一个枚举：
            // 它和「放量异动」规则表达的是同一件事，直接用那条规则更准。
            "VOLUME_ABOVE" -> MigratedExtra(ExtraCond.NONE, 1)
            else -> {
                val c = try {
                    ExtraCond.valueOf(raw)
                } catch (e: Exception) {
                    ExtraCond.NONE
                }
                MigratedExtra(c, 1)
            }
        }
    }
}

data class Ticker(
    var symbol: String = "",
    var price: Double = 0.0,
    var changePercent: Double = 0.0,
    var high: Double = 0.0,
    var low: Double = 0.0,
    var quoteVolume: Double = 0.0,
    var ts: Long = 0L,
    /**
     * 最近 5 分钟的主动买入占比（0–1）。0 表示未知——中继未升级、
     * 或该数据源根本不提供。规则判定时按 0 直接跳过，不做猜测。
     */
    var takerBuyRatio: Double = 0.0
)

/**
 * 行情卡迷你走势线的合法采样间隔。
 *
 * 白名单而不是「任意正整数」：≥5 分钟的间隔要用本地 5m K 线柱降采样，
 * 间隔不是 300 秒整数倍时，桶边界和柱边界对不齐，会凭空造出空槽（假断线）。
 * 配置来自 SharedPreferences 的 `optInt`，手改或损坏的配置文件能塞进任意值，
 * 所以在唯一入口 [normalize] 里夹回白名单，读取侧不必各自防御。
 */
object SparkInterval {
    /** 秒；顺序即设置页与行情卡周期 chip 的切换顺序 */
    val VALUES = intArrayOf(1, 60, 300, 900, 1800, 7200)
    val LABELS = arrayOf("1 秒", "1 分钟", "5 分钟", "15 分钟", "30 分钟", "2 小时")

    /** 行情卡周期 chip 的紧凑写法，与 [VALUES] 一一对应 */
    val SHORT_LABELS = arrayOf("1s", "1m", "5m", "15m", "30m", "2h")

    const val DEFAULT = 60

    /** 非法值夹到最近的合法值（0/负数 → 默认 1 分钟） */
    fun normalize(sec: Int): Int {
        if (VALUES.contains(sec)) return sec
        if (sec <= 0) return DEFAULT
        return VALUES.minByOrNull { kotlin.math.abs(it - sec) } ?: DEFAULT
    }

    /** 任意秒数 → 完整中文标签（「5 分钟」）；非法值先夹回合法档位，绝不越界 */
    fun label(sec: Int): String = LABELS[indexOf(sec)]

    /** 任意秒数 → 紧凑标签（「5m」），行情卡上明确标出当前横轴周期 */
    fun shortLabel(sec: Int): String = SHORT_LABELS[indexOf(sec)]

    /** 按 [VALUES] 顺序循环到下一档：行情卡上点一下周期 chip 就切到下一个周期 */
    fun next(sec: Int): Int {
        val i = indexOf(sec)
        return VALUES[(i + 1) % VALUES.size]
    }

    private fun indexOf(sec: Int): Int {
        val i = VALUES.indexOf(normalize(sec))
        return if (i >= 0) i else VALUES.indexOf(DEFAULT)
    }
}

data class AppConfig(
    var tgToken: String = "",
    var tgChatId: String = "",
    var pushplusToken: String = "",
    var enableLocal: Boolean = true,
    /**
     * 响铃时长上限（分钟）。≤0 表示「不限」——但为避免响到没电，
     * 实际执行时按 10 分钟兜底（见 AlarmPolicy.effectiveMaxMin）。
     * 默认 3 分钟：闹钟语义保留，但人不在手机旁时不至于响到没电。
     */
    var alarmMaxMin: Int = com.coinsentinel.service.AlarmPolicy.DEFAULT_MAX_MIN,
    /**
     * 点「停止响铃」后自动暂停多少分钟。0 = 永不暂停（只停当前这一声）。
     * 与手动的「暂停告警」不是一回事，那个是主动选的时长，这个是每次停声的副作用。
     */
    var stopPauseMin: Int = com.coinsentinel.service.AlarmPolicy.DEFAULT_STOP_PAUSE_MIN,
    /** 夜间静音：时段内只发通知，不响铃不震动（默认关闭，不改用户现有习惯） */
    var nightQuiet: Boolean = false,
    var nightFromHour: Int = com.coinsentinel.service.NightPolicy.DEFAULT_FROM,
    var nightToHour: Int = com.coinsentinel.service.NightPolicy.DEFAULT_TO,
    var enableTg: Boolean = false,
    var enablePushplus: Boolean = false,
    var redUp: Boolean = true,
    var sound: Boolean = true,
    /**
     * 警报铃声的 URI（用户自选）。空字符串 = 系统默认闹钟铃声。
     *
     * 存字符串而不是 Uri：配置要落 SharedPreferences，Uri 不便序列化；
     * 合法性校验统一走 [com.coinsentinel.service.AlarmSound.normalize]，
     * 播放时解析失败会自动回退默认铃声，不会出现「换了铃声之后一声不响」。
     */
    var alarmSoundUri: String = "",
    var vibrate: Boolean = true,
    /**
     * 跳变降级：被判为「一次性冲击」的大 K 线只发通知、不响铃。
     *
     * 依据决策基线 C2：跳变之后 24h 波动反而更小（8/8 币一致），
     * 所以它不该比「同等大小的正常波动」更吵。默认开启，用户可关。
     */
    var jumpDowngrade: Boolean = true,
    /** 价格列表是否用合约价。v1.36 起默认开启，用户可在设置里关掉 */
    var futures: Boolean = true,
    /** 一次性迁移标记：老配置首次升级时自动切到合约行情。
     *  默认 true —— 全新安装没有旧配置要迁移；只有读到老 JSON（缺这个键）时才会补迁一次。
     *  若默认 false，全新安装第一次保存会把 false 写盘，下次启动被误判成老配置，
     *  把用户刚改的「使用合约行情 / 刷新间隔」强行改回去。 */
    var priceModeMigrated: Boolean = true,
    var autoStart: Boolean = true,
    var restOnly: Boolean = false,
    /**
     * 用户自定义中继地址（可带路径前缀）。留空表示使用构建时内置中继（仅 cloud），
     * 或未配置中继（selfhosted）。默认地址不写入磁盘。
     */
    var relayBase: String = "",
    /**
     * 合约**价格**数据源：auto=优先中继、失败回落 Gate；binance=只用中继；
     * gate=只用 Gate 直连（不占中继出网流量）。
     */
    var priceSource: String = SourceMode.AUTO,
    /**
     * 合约**指标**（资金费率 / 持仓量 / 多空结构）数据源，与价格解耦。
     *
     * 拆开的原因：中继每月只有 2 GB 免费出网流量，价格链路按秒轮询就要吃掉大半；
     * 而费率和持仓量是分钟级慢变量，让它们走中继几乎不花钱。旧版一个
     * `futuresSource` 同时管两者，导致「价格走 Gate 省钱」和「指标要币安」无法兼得。
     */
    var metaSource: String = SourceMode.AUTO,
    /** 一次性迁移标记：单个 futuresSource 已拆成 priceSource + metaSource。
     *  默认 true —— 全新安装没有旧配置要迁移，只有读到老 JSON（缺这个键）时才补迁一次 */
    var sourceSplitMigrated: Boolean = true,
    /** 行情刷新间隔（秒），1–10。v1.38 起默认 1 秒 */
    var refreshSec: Int = 1,
    /** 一次性迁移标记：老配置首次升级时把 3 秒改成 1 秒。
     *  默认 true，理由同 priceModeMigrated：全新安装不该被当成老配置再迁一次。 */
    var refreshMigrated: Boolean = true,
    /** 行情卡迷你走势线的采样间隔（秒）：1 / 60 / 300 / 900 / 1800 / 7200，默认 1 分钟 */
    var sparkIntervalSec: Int = 60,
    /** 断连多少分钟后推送告警，0 = 关闭 */
    var disconnectAlertMin: Int = 5,
    /** 存活心跳间隔（小时），0 = 关闭 */
    var heartbeatHours: Int = 0,
    /** 行情页排序：0 默认 / 1 涨幅 / 2 跌幅 / 3 价格 / 4 名称 */
    var marketSort: Int = 0,

    /** 点击报警通知本体直接跳币安（总开关，默认开） */
    var binanceJump: Boolean = true,
    /** 哪些报警类型点击通知跳币安（逗号分隔 key，见 BinanceJumpType）。空 = 都不跳 */
    var binanceJumpTypes: String = BinanceJumpType.ALL_KEYS
) {
    /**
     * data class 自动生成的 toString 会把 tgToken / pushplusToken / 中继地址（含路径 token）
     * 原样打出来。这里只保留排查需要的非敏感字段，凭证与中继地址一律脱敏。
     */
    override fun toString(): String {
        fun secret(v: String) = if (v.isEmpty()) "\"\"" else "\"***\""
        fun url(v: String) = if (v.isEmpty()) "\"\"" else com.coinsentinel.data.RelayUrl.redact(v)
        return "AppConfig(tgToken=${secret(tgToken)}, tgChatId=${secret(tgChatId)}, " +
            "pushplusToken=${secret(pushplusToken)}, relayBase=${url(relayBase)}, " +
            "enableLocal=$enableLocal, enableTg=$enableTg, enablePushplus=$enablePushplus, " +
            "futures=$futures, refreshSec=$refreshSec, autoStart=$autoStart, " +
            "nightQuiet=$nightQuiet, ...)"
    }
}
