package com.coinsentinel.engine

import android.os.Handler
import android.os.Looper
import com.coinsentinel.data.AlertHistory
import com.coinsentinel.data.Numbers
import com.coinsentinel.net.OiHistoryApi
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * 报警真实性验证。
 *
 * 设计原则：
 *  1. **独立复核**：不复用产生报警时的同一份聚合值，而是回查服务器 `market.db` 的
 *     5m 持仓/价格序列，用另一个口径（币安合约单所）重算同一时间窗的变化。
 *  2. **只验事实**：核对报警里可量化的事实（持仓变化 / 价格阈值 / 方向），
 *     不预测涨跌、不评价「该不该操作」。
 *  3. **缺数据不猜**：数据覆盖不足、口径不可比或该类型没有独立数据源时，
 *     明确返回「无法确认」并说明原因，绝不硬给结论。
 *
 * 判定口径（持仓）：
 *  - 验证通过：独立数据同方向，且量级达到报警值的 50% 以上；
 *  - 验证失败：方向相反且变化显著，或独立数据几乎无变化（<20%）；
 *  - 无法确认：只部分支持、数据缺失、或报警来自 Gate 单所（与币安不可横向比较）。
 */
object AlertVerifier {

    enum class Status { PASSED, FAILED, UNCONFIRMED, ERROR }

    data class Result(val status: Status, val headline: String, val detail: String) {
        val statusLabel: String
            get() = when (status) {
                Status.PASSED -> "验证通过"
                Status.FAILED -> "验证失败"
                Status.UNCONFIRMED -> "无法确认"
                Status.ERROR -> "验证未完成"
            }
    }

    /**
     * 从报警记录还原出的「可验证声明」。
     *
     * 新记录直接读 [AlertHistory.Rec.verifyMeta]；旧记录回退解析标题/正文。
     * type 取值：OI / RULE_CROSS / RULE_CHANGE / RULE_NEAR_EXTREME /
     * RULE_DONCHIAN / RULE_UNSUPPORTED / WALL / SYSTEM。
     */
    data class Claim(
        val kind: AlertHistory.Kind,
        val symbol: String,
        val at: Long,
        val type: String,
        val changePct: Double = 0.0,
        val up: Boolean = true,
        val windowMin: Int = 0,
        val fromValue: Double = 0.0,
        val toValue: Double = 0.0,
        val byNotional: Boolean = true,
        val pricePct: Double? = null,
        val sourceGate: Boolean = false,
        val rule: String = "",
        val threshold: Double = 0.0,
        val dir: Int = 1,
        val windowSec: Int = 0,
        val far: Boolean = false,
        val side: String = "",
        val wallPrice: Double = 0.0,
        val wallUsd: Double = 0.0,
        val filled: Boolean = false,
        val priceEvidence: Boolean = false
    )

    private const val MIN = 60_000L
    private const val MAX_HISTORY_HOURS = 720L

    private val mainHandler: Handler? by lazy {
        try {
            Looper.getMainLooper()?.let { Handler(it) }
        } catch (e: Throwable) {
            null
        }
    }

    private fun post(block: () -> Unit) {
        val h = mainHandler
        if (h != null) h.post(block) else block()
    }

    // ================= 入口 =================

    fun verify(rec: AlertHistory.Rec, cb: (Result) -> Unit) {
        val claim = parseClaim(rec)
        if (claim == null) {
            post { cb(unconfirmed("无法确认 · 无法提取可复核条件", "这条记录没有可量化的报警条件（例如旧版本只存了标题），没有可核对的对象。")) }
            return
        }
        when {
            claim.type == "SYSTEM" -> post {
                cb(unconfirmed("无法确认 · 系统提示无可验证对象", "系统告警不是行情信号，没有可复核的持仓或价格事实。"))
            }
            claim.type == "OI" -> verifyOi(claim, cb)
            claim.type.startsWith("RULE_") -> verifyRule(claim, cb)
            claim.type == "WALL" -> verifyWall(claim, cb)
            // v2.12.0：成交大单暂未接入独立复核（需要回查交易所逐笔成交，当前没有对应数据源）。
            // 按「缺数据不猜」原则明确返回无法确认，而不是拿报警自己的字段自证。
            claim.type == "BIGTRADE" -> post {
                cb(unconfirmed("无法确认 · 成交大单暂未接入独立复核", "这条记录来自实时成交流；独立复核需要回查交易所逐笔成交，当前版本尚未接入，不做猜测。"))
            }
            else -> post { cb(unconfirmed("无法确认 · 该类型暂不支持独立复核", "这类报警没有接入可复核的独立数据源。")) }
        }
    }

    private fun verifyOi(claim: Claim, cb: (Result) -> Unit) {
        if (claim.windowMin <= 0) {
            post { cb(unconfirmed("无法确认 · 缺少复核口径", "这条持仓报警没有保存窗口长度（旧版本记录），无法复原当时的比较起点，不能事后硬算。")) }
            return
        }
        val oldestNeeded = claim.at - claim.windowMin * MIN - 30 * MIN
        if (tooOld(oldestNeeded)) {
            post { cb(unconfirmed("无法确认 · 超出数据覆盖范围", "服务器实时库只保留最近 30 天的 5m 序列，这条报警早于覆盖范围。")) }
            return
        }
        val hours = hoursFor(oldestNeeded)
        OiHistoryApi.fetch(claim.symbol, hours) { points, err ->
            when {
                points == null -> post { cb(error(err ?: "历史数据请求失败")) }
                points.isEmpty() -> post { cb(unconfirmed("无法确认 · 服务器没有该币种的历史序列", "服务器未采集 ${claim.symbol} 的 5m 持仓（可能不在采集列表），无法独立复核。")) }
                else -> post { cb(evaluateOi(claim, points)) }
            }
        }
    }

    private fun verifyRule(claim: Claim, cb: (Result) -> Unit) {
        if (claim.type == "RULE_UNSUPPORTED") {
            val label = ruleLabel(claim.rule)
            post { cb(unconfirmed("无法确认 · 该规则类型不支持独立复核", "$label 依赖成交量/主动买盘/插针等实时明细，当前验证通道只接入 5m 价格与持仓序列，无法独立复核。")) }
            return
        }
        if (claim.windowSec <= 0) {
            post { cb(unconfirmed("无法确认 · 缺少规则窗口", "这条规则报警没有保存判定窗口，无法复原。")) }
            return
        }
        val lookback = when (claim.type) {
            "RULE_NEAR_EXTREME" -> 24 * 3600L
            else -> claim.windowSec.toLong()
        }
        val oldestNeeded = claim.at - lookback * 1000L - 30 * MIN
        if (tooOld(oldestNeeded)) {
            post { cb(unconfirmed("无法确认 · 超出数据覆盖范围", "服务器实时库只保留最近 30 天的 5m 序列，这条报警早于覆盖范围。")) }
            return
        }
        val hours = hoursFor(oldestNeeded)
        OiHistoryApi.fetch(claim.symbol, hours) { points, err ->
            when {
                points == null -> post { cb(error(err ?: "历史数据请求失败")) }
                points.isEmpty() -> post { cb(unconfirmed("无法确认 · 服务器没有该币种的历史序列", "服务器未采集 ${claim.symbol} 的 5m 价格（可能不在采集列表），无法独立复核。")) }
                else -> post { cb(evaluateRule(claim, points)) }
            }
        }
    }

    private fun verifyWall(claim: Claim, cb: (Result) -> Unit) {
        if (!claim.filled) {
            post { cb(unconfirmed("无法确认 · 历史盘口不保存", "大单报警来自实时盘口快照，服务器不保留历史挂单明细，无法事后复盘这堵墙是否真实存在。可参考下方「回看」的后续价格走势。")) }
            return
        }
        if (!claim.priceEvidence) {
            post { cb(unconfirmed("无法确认 · 原报警缺少价格证据", "这条成交判定没有记录「价格走到过该价位」，无法用历史价格复核。")) }
            return
        }
        if (claim.wallPrice <= 0.0) {
            post { cb(unconfirmed("无法确认 · 缺少挂单价位", "这条大单报警没有保存挂单价位，无法复核。")) }
            return
        }
        val oldestNeeded = claim.at - 40 * MIN
        if (tooOld(oldestNeeded)) {
            post { cb(unconfirmed("无法确认 · 超出数据覆盖范围", "服务器实时库只保留最近 30 天的 5m 序列，这条报警早于覆盖范围。")) }
            return
        }
        val hours = hoursFor(oldestNeeded)
        OiHistoryApi.fetch(claim.symbol, hours) { points, err ->
            when {
                points == null -> post { cb(error(err ?: "历史数据请求失败")) }
                else -> post { cb(evaluateWallFilled(claim, points)) }
            }
        }
    }

    private fun tooOld(oldestNeeded: Long): Boolean =
        System.currentTimeMillis() - oldestNeeded > MAX_HISTORY_HOURS * 3_600_000L

    private fun hoursFor(oldestNeeded: Long): Int {
        val span = System.currentTimeMillis() - oldestNeeded + 30 * MIN
        return ceil(span / 3_600_000.0).toInt().coerceIn(2, MAX_HISTORY_HOURS.toInt())
    }

    // ================= 解析 =================

    fun parseClaim(rec: AlertHistory.Rec): Claim? {
        if (rec.kind == AlertHistory.Kind.SYSTEM) {
            return Claim(rec.kind, rec.symbol, rec.at, "SYSTEM")
        }
        if (rec.verifyMeta.isNotEmpty()) {
            claimFromMeta(rec, rec.verifyMeta)?.let { return it }
        }
        return when (rec.kind) {
            AlertHistory.Kind.OI -> parseOiLegacy(rec)
            AlertHistory.Kind.RULE -> parseRuleLegacy(rec)
            AlertHistory.Kind.WALL -> parseWallLegacy(rec)
            // 成交大单只有新版本才有（必然带 verifyMeta）；没有 meta 的旧记录不可能是这类
            AlertHistory.Kind.TRADE -> null
            AlertHistory.Kind.SYSTEM -> null
        }
    }

    private fun claimFromMeta(rec: AlertHistory.Rec, meta: String): Claim? = try {
        val o = JSONObject(meta)
        when (o.optString("type")) {
            "OI" -> Claim(
                kind = rec.kind,
                symbol = rec.symbol,
                at = rec.at,
                type = "OI",
                changePct = Numbers.parse(o.opt("changePct")?.toString()) ?: 0.0,
                up = o.optBoolean("up", true),
                windowMin = o.optInt("windowMin", 0),
                fromValue = Numbers.parse(o.opt("from")?.toString()) ?: 0.0,
                toValue = Numbers.parse(o.opt("to")?.toString()) ?: 0.0,
                byNotional = o.optBoolean("byNotional", true),
                pricePct = Numbers.parse(o.opt("pricePct")?.toString()),
                sourceGate = o.optString("source") == "GATE"
            )
            "RULE" -> Claim(
                kind = rec.kind,
                symbol = rec.symbol,
                at = rec.at,
                type = ruleTypeOf(o.optString("rule")),
                rule = o.optString("rule"),
                threshold = Numbers.parse(o.opt("threshold")?.toString()) ?: 0.0,
                dir = o.optInt("dir", 1),
                windowSec = o.optInt("windowSec", 0)
            )
            "WALL" -> Claim(
                kind = rec.kind,
                symbol = rec.symbol,
                at = rec.at,
                type = "WALL",
                side = o.optString("side"),
                wallPrice = Numbers.parse(o.opt("price")?.toString()) ?: 0.0,
                wallUsd = Numbers.parse(o.opt("usd")?.toString()) ?: 0.0,
                filled = o.optBoolean("filled", false),
                priceEvidence = o.optBoolean("priceEvidence", false)
            )
            "BIGTRADE" -> Claim(
                kind = rec.kind,
                symbol = rec.symbol,
                at = rec.at,
                type = "BIGTRADE",
                side = o.optString("side"),
                wallUsd = Numbers.parse(o.opt("usd")?.toString()) ?: 0.0,
                threshold = Numbers.parse(o.opt("thresholdUsd")?.toString()) ?: 0.0,
                windowSec = o.optInt("windowSec", 0)
            )
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    private fun ruleTypeOf(rule: String): String = when (rule) {
        "CROSS" -> "RULE_CROSS"
        "CHANGE" -> "RULE_CHANGE"
        "NEAR_EXTREME" -> "RULE_NEAR_EXTREME"
        "DONCHIAN" -> "RULE_DONCHIAN"
        else -> "RULE_UNSUPPORTED"
    }

    private fun parseOiLegacy(rec: AlertHistory.Rec): Claim? {
        val m = Regex("""持仓量\s*(激增|骤降)\s*([0-9]+(?:\.[0-9]+)?)\s*%""").find(rec.title) ?: return null
        val up = m.groupValues[1] == "激增"
        val pct = m.groupValues[2].toDoubleOrNull() ?: return null
        var windowMin = 0
        var fromValue = 0.0
        var toValue = 0.0
        var byNotional = true
        var pricePct: Double? = null
        if (rec.note.isNotEmpty()) {
            Regex("""窗口\s*(\d+)\s*分钟""").find(rec.note)?.let {
                windowMin = it.groupValues[1].toIntOrNull() ?: 0
            }
            Regex("""OI\s+([0-9][0-9,]*(?:\.[0-9]+)?)\s*(亿|万)?\s*→\s*([0-9][0-9,]*(?:\.[0-9]+)?)\s*(亿|万)?\s*(USDT|币)""")
                .find(rec.note)?.let {
                    fromValue = it.groupValues[1].replace(",", "").toDoubleOrNull() ?: 0.0
                    fromValue *= unitMultiplier(it.groupValues[2])
                    toValue = it.groupValues[3].replace(",", "").toDoubleOrNull() ?: 0.0
                    toValue *= unitMultiplier(it.groupValues[4])
                    byNotional = it.groupValues[5] == "USDT"
                }
            Regex("""同期价格\s*([+\-]?[0-9]+(?:\.[0-9]+)?)\s*%""").find(rec.note)?.let {
                pricePct = it.groupValues[1].toDoubleOrNull()
            }
            if (rec.note.contains("持仓币数")) byNotional = false
        }
        return Claim(
            kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "OI",
            changePct = pct, up = up, windowMin = windowMin,
            fromValue = fromValue, toValue = toValue, byNotional = byNotional,
            pricePct = pricePct,
            sourceGate = rec.title.contains("Gate 单所") || rec.note.contains("Gate 单所")
        )
    }

    private fun unitMultiplier(unit: String): Double = when (unit) {
        "亿" -> 1e8
        "万" -> 1e4
        else -> 1.0
    }

    private fun parseRuleLegacy(rec: AlertHistory.Rec): Claim {
        val title = rec.title
        val label = title.substringBefore(" · ").trim()
        val body = title.substringAfter(" · ", "")
        fun num(s: String): Double = s.replace(",", "").toDoubleOrNull() ?: 0.0
        when (label) {
            "价格穿越" -> {
                Regex("""价格\s*([≥≤])\s*([0-9][0-9,]*\.?[0-9]*)""").find(body)?.let {
                    return Claim(
                        kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "RULE_CROSS",
                        rule = "CROSS", threshold = num(it.groupValues[2]),
                        dir = if (it.groupValues[1] == "≥") 1 else -1, windowSec = 10
                    )
                }
            }
            "涨跌幅" -> {
                Regex("""(24h|[0-9]+s)\s*内\s*(涨|跌|涨跌)\s*≥\s*([0-9]+(?:\.[0-9]+)?)\s*%""").find(body)?.let {
                    val win = if (it.groupValues[1] == "24h") 86_400 else it.groupValues[1].dropLast(1).toIntOrNull() ?: 60
                    val dir = when (it.groupValues[2]) {
                        "涨" -> 1
                        "跌" -> -1
                        else -> 0
                    }
                    return Claim(
                        kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "RULE_CHANGE",
                        rule = "CHANGE", threshold = it.groupValues[3].toDoubleOrNull() ?: 0.0,
                        dir = dir, windowSec = win
                    )
                }
            }
            "距 24h 极值" -> {
                Regex("""距\s*24h\s*(高点|低点)\s*≤\s*([0-9]+(?:\.[0-9]+)?)\s*%""").find(body)?.let {
                    return Claim(
                        kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "RULE_NEAR_EXTREME",
                        rule = "NEAR_EXTREME", threshold = it.groupValues[2].toDoubleOrNull() ?: 0.0,
                        dir = if (it.groupValues[1] == "高点") 1 else -1, windowSec = 86_400
                    )
                }
                Regex("""自\s*24h\s*(高点|低点)\s*(回撤|反弹)\s*≥\s*([0-9]+(?:\.[0-9]+)?)\s*%""").find(body)?.let {
                    return Claim(
                        kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "RULE_NEAR_EXTREME",
                        rule = "NEAR_EXTREME", threshold = it.groupValues[3].toDoubleOrNull() ?: 0.0,
                        dir = if (it.groupValues[1] == "高点") 1 else -1,
                        windowSec = 86_400, far = true
                    )
                }
            }
            "唐奇安通道" -> {
                Regex("""(突破|跌破)\s*([0-9]+)\s*根\s*5m\s*通道(?:上轨|下轨)(?:\s*≥\s*([0-9]+(?:\.[0-9]+)?)\s*)?""").find(body)?.let {
                    val dir = if (it.groupValues[1] == "突破") 1 else -1
                    val bars = it.groupValues[2].toIntOrNull() ?: 0
                    return Claim(
                        kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "RULE_DONCHIAN",
                        rule = "DONCHIAN", threshold = it.groupValues[3].toDoubleOrNull() ?: 0.0,
                        dir = dir, windowSec = bars * 300
                    )
                }
            }
        }
        return Claim(
            kind = rec.kind, symbol = rec.symbol, at = rec.at,
            type = "RULE_UNSUPPORTED", rule = ruleNameOfLabel(label)
        )
    }

    private fun ruleNameOfLabel(label: String): String = when (label) {
        "放量异动" -> "VOLUME_SURGE"
        "瞬时插针" -> "WICK_SPIKE"
        "主动买盘占优" -> "TAKER_SURGE"
        else -> label
    }

    private fun parseWallLegacy(rec: AlertHistory.Rec): Claim {
        val title = rec.title
        val filled = title.contains("被吃穿")
        val side = when {
            title.contains("买单墙") || title.contains("大额买单") -> "B"
            title.contains("卖单墙") || title.contains("大额卖单") -> "A"
            else -> ""
        }
        var price = 0.0
        var priceEvidence = false
        Regex("""价格(?:跌破|涨破)\s*([0-9][0-9,]*\.?[0-9]*)""").find(rec.note.ifEmpty { title })?.let {
            price = it.groupValues[1].replace(",", "").toDoubleOrNull() ?: 0.0
            priceEvidence = true
        }
        if (price <= 0.0) {
            Regex("""(?:墙价位|大额(?:买单|卖单))\s*([0-9][0-9,]*\.?[0-9]*)""")
                .find(rec.note.ifEmpty { title })?.let {
                    price = it.groupValues[1].replace(",", "").toDoubleOrNull() ?: 0.0
                }
        }
        return Claim(
            kind = rec.kind, symbol = rec.symbol, at = rec.at, type = "WALL",
            side = side, wallPrice = price, filled = filled, priceEvidence = priceEvidence
        )
    }

    // ================= 持仓判定 =================

    internal fun evaluateOi(claim: Claim, points: List<OiHistoryApi.Point>): Result {
        if (claim.windowMin <= 0) {
            return unconfirmed("无法确认 · 缺少复核口径", "这条持仓报警没有保存窗口长度，无法复原比较起点。")
        }
        val end = lastAtOrBefore(points, claim.at, 15 * MIN)
        val start = closestWithin(points, claim.at - claim.windowMin * MIN, 10 * MIN)
        if (end == null || start == null || end.t <= start.t) {
            return unconfirmed(
                "无法确认 · 缺少该时段的 5m 序列",
                "服务器实时库没有覆盖 ${fmtTime(claim.at - claim.windowMin * MIN)} ~ ${fmtTime(claim.at)} 的 ${claim.symbol} 持仓数据（可能不在采集列表或该时段断采），无法复核。"
            )
        }

        // 第一道：报警自身数据是否自洽（from→to 与标题百分比必须对得上）
        if (claim.fromValue > 0.0 && claim.toValue > 0.0) {
            val recomputed = (claim.toValue / claim.fromValue - 1.0) * 100.0
            if (recomputed.isFinite() && abs(recomputed - claim.changePct) > 0.3) {
                return failed(
                    "验证失败 · 报警正文自相矛盾",
                    "核对：${oiClaimLine(claim)}\n按正文 from→to 重算为 ${fmtPct(recomputed)}，标题却写 ${fmtPct(claim.changePct)}。同一份报警里的两个数字对不上，先不要按它操作。"
                )
            }
        }

        val actualNotional = (end.oiUsd / start.oiUsd - 1.0) * 100.0
        val actualPx = (end.px / start.px - 1.0) * 100.0
        val actual = if (claim.byNotional) {
            actualNotional
        } else {
            // 报警按「持仓币数」算：用（名义值变化 ÷ 价格变化）还原币数变化
            ((1.0 + actualNotional / 100.0) / (1.0 + actualPx / 100.0) - 1.0) * 100.0
        }
        if (!actual.isFinite()) {
            return unconfirmed("无法确认 · 复核计算失败", "服务器序列里的持仓/价格存在异常值，无法计算变化。")
        }

        val evidence = buildString {
            append("核对：").append(oiClaimLine(claim)).append("\n")
            append("独立复核（币安合约单所 5m）：").append(fmtTime(start.t)).append(" → ").append(fmtTime(end.t))
            append("，持仓 ").append(fmtOi(start.oiUsd)).append(" → ").append(fmtOi(end.oiUsd)).append(" USDT")
            append("，名义值 ").append(fmtPct(actualNotional))
            if (!claim.byNotional) append("（按币数口径折算后 ").append(fmtPct(actual)).append("）")
            claim.pricePct?.let {
                append("\n同期价格：正文 ").append(fmtPct(it)).append("，复核 ").append(fmtPct(actualPx))
            }
        }
        val foot = "\n口径：报警为多所合计，复核为币安合约单所；单所与合计存在正常差异，只比方向与量级。"

        if (claim.sourceGate) {
            return unconfirmed(
                "无法确认 · 单所口径无法交叉复核",
                evidence + "\n说明：这条报警来自 Gate 单所兜底源，服务器独立序列是币安口径，两家单所不可横向比较。" + foot
            )
        }

        val claimedAbs = abs(claim.changePct)
        val actualAbs = abs(actual)
        val sameDir = (actual >= 0.0) == claim.up
        return when {
            sameDir && actualAbs >= max(0.2, claimedAbs * 0.5) -> passed(
                "验证通过 · 独立数据支持该报警",
                evidence + "\n结论：方向一致、量级相当（复核 " + fmtPct(actual) + " vs 报警 " + fmtPct(claim.changePct) + "），该持仓异动在独立数据中得到复现。" + foot
            )
            !sameDir && actualAbs >= max(0.2, claimedAbs * 0.3) -> failed(
                "验证失败 · 独立数据方向相反",
                evidence + "\n结论：报警称持仓" + (if (claim.up) "增加" else "减少") + "，独立复核却为 " + fmtPct(actual) + "，方向相反，这条报警不成立或对应另一套口径。" + foot
            )
            actualAbs <= claimedAbs * 0.2 && claimedAbs >= 1.0 -> failed(
                "验证失败 · 独立数据未复现该变化",
                evidence + "\n结论：报警称 " + fmtPct(claim.changePct) + "，独立复核仅 " + fmtPct(actual) + "，几乎没有变化。历史上这类「单所几乎没动、合计大幅跳变」多为聚合口径异常（某交易所短暂掉线/换源），请勿据此操作。" + foot
            )
            else -> unconfirmed(
                "无法确认 · 独立数据仅部分支持",
                evidence + "\n结论：方向一致但量级差异较大（复核 " + fmtPct(actual) + " vs 报警 " + fmtPct(claim.changePct) + "），无法排除单所差异或数据源异常。" + foot
            )
        }
    }

    private fun oiClaimLine(claim: Claim): String =
        claim.symbol + " 持仓量" + (if (claim.up) "激增" else "骤降") + " " +
            fmtPct(abs(claim.changePct), signed = false) + "（窗口 " + claim.windowMin + " 分钟）"

    // ================= 规则判定 =================

    internal fun evaluateRule(claim: Claim, points: List<OiHistoryApi.Point>): Result {
        if (claim.windowSec <= 0) {
            return unconfirmed("无法确认 · 缺少规则窗口", "这条规则报警没有保存判定窗口。")
        }
        val end = lastAtOrBefore(points, claim.at, 15 * MIN)
            ?: return unconfirmed("无法确认 · 报警时点附近没有 5m 价格", "服务器序列没有覆盖报警时间点，无法复核。")
        if (claim.at - end.t > 12 * MIN) {
            return unconfirmed("无法确认 · 报警时点附近没有 5m 价格", "最近一根 5m 价格距报警时间超过 12 分钟，无法代表触发时点。")
        }
        return when (claim.type) {
            "RULE_CROSS" -> evaluateCross(claim, end)
            "RULE_CHANGE" -> evaluateChange(claim, points, end)
            "RULE_NEAR_EXTREME" -> evaluateNearExtreme(claim, points, end)
            "RULE_DONCHIAN" -> evaluateDonchian(claim, points, end)
            else -> unconfirmed("无法确认 · 该规则类型不支持独立复核", ruleLabel(claim.rule) + " 当前没有可用的独立数据源。")
        }
    }

    private fun evaluateCross(claim: Claim, end: OiHistoryApi.Point): Result {
        if (claim.threshold <= 0.0) {
            return unconfirmed("无法确认 · 阈值缺失", "这条穿越规则没有保存阈值。")
        }
        val diff = (end.px - claim.threshold) / claim.threshold * 100.0
        val margin = if (claim.dir >= 0) diff else -diff
        val op = if (claim.dir >= 0) "≥" else "≤"
        val evidence = "核对：价格穿越 · 价格 " + op + " " + fmtPrice(claim.threshold) +
            "\n独立复核（币安合约单所 5m）：" + fmtTime(end.t) + " 价格 " + fmtPrice(end.px) +
            "（相对阈值 " + fmtPct(diff) + "）"
        return when {
            margin >= -0.15 -> passed("验证通过 · 价格记录支持该报警", evidence + "\n结论：触发时点价格确实在阈值" + (if (claim.dir >= 0) "之上" else "之下") + "。")
            margin <= -0.5 -> failed("验证失败 · 价格记录不支持该报警", evidence + "\n结论：复核价格未达到规则要求的阈值，报警条件当时不成立。")
            else -> unconfirmed("无法确认 · 价格贴着阈值", evidence + "\n结论：复核价与阈值相差不到 0.5%，可能是 5m 聚合与触发时点的正常误差，不能下确定结论。")
        }
    }

    private fun evaluateChange(claim: Claim, points: List<OiHistoryApi.Point>, end: OiHistoryApi.Point): Result {
        val start = closestWithin(points, claim.at - claim.windowSec * 1000L, 10 * MIN)
            ?: return unconfirmed("无法确认 · 缺少窗口起点", "服务器序列没有覆盖规则窗口的起点。")
        if (start.t >= end.t) return unconfirmed("无法确认 · 窗口数据不完整", "规则窗口内的价格点不足。")
        val actual = (end.px / start.px - 1.0) * 100.0
        if (!actual.isFinite()) return unconfirmed("无法确认 · 复核计算失败", "价格序列存在异常值。")
        val margin = when {
            claim.dir > 0 -> actual - claim.threshold
            claim.dir < 0 -> -actual - claim.threshold
            else -> abs(actual) - claim.threshold
        }
        val way = when (claim.dir) {
            1 -> "涨"
            -1 -> "跌"
            else -> "涨跌"
        }
        val span = if (claim.windowSec >= 86_400) "24h" else "${claim.windowSec}s"
        val evidence = "核对：涨跌幅 · " + span + " 内" + way + " ≥ " + fmtPct(claim.threshold, signed = false) +
            "\n独立复核（币安合约单所 5m）：" + fmtTime(start.t) + " → " + fmtTime(end.t) +
            "，价格 " + fmtPct(actual)
        return when {
            margin >= -0.15 -> passed("验证通过 · 价格记录支持该报警", evidence + "\n结论：窗口内价格变动达到规则阈值。")
            margin <= -0.5 -> failed("验证失败 · 价格记录不支持该报警", evidence + "\n结论：窗口内价格变动未达到规则阈值，报警条件当时不成立。")
            else -> unconfirmed("无法确认 · 与阈值过于接近", evidence + "\n结论：复核值与阈值相差不到 0.5 个百分点，可能是采样时点差异。")
        }
    }

    private fun evaluateNearExtreme(claim: Claim, points: List<OiHistoryApi.Point>, end: OiHistoryApi.Point): Result {
        val from = claim.at - 24 * 3600_000L
        val window = points.filter { it.t in from - 15 * MIN..end.t }
        val earliest = window.firstOrNull()?.t ?: return unconfirmed("无法确认 · 24h 数据不足", "服务器序列没有覆盖 24 小时窗口。")
        if (earliest > from + 30 * MIN) {
            return unconfirmed("无法确认 · 24h 数据不足", "服务器序列的 24 小时覆盖不完整，无法计算极值。")
        }
        val high = window.maxOf { it.px }
        val low = window.minOf { it.px }
        val dist = when {
            claim.dir >= 0 -> (high - end.px) / high * 100.0
            else -> (end.px - low) / low * 100.0
        }
        val margin = if (claim.far) dist - claim.threshold else claim.threshold - dist
        val desc = when {
            claim.dir >= 0 && claim.far -> "自 24h 高点回撤 ≥ " + fmtPct(claim.threshold, false)
            claim.dir >= 0 -> "距 24h 高点 ≤ " + fmtPct(claim.threshold, false)
            claim.far -> "自 24h 低点反弹 ≥ " + fmtPct(claim.threshold, false)
            else -> "距 24h 低点 ≤ " + fmtPct(claim.threshold, false)
        }
        val evidence = "核对：" + desc + "\n独立复核（币安合约单所 5m）：24h 高 " + fmtPrice(high) + " / 低 " + fmtPrice(low) +
            "，当前 " + fmtPrice(end.px) + "（距离 " + fmtPct(dist) + "）"
        return when {
            margin >= -0.2 -> passed("验证通过 · 极值位置支持该报警", evidence + "\n结论：价格相对 24h 极值的距离满足规则条件。")
            margin <= -1.0 -> failed("验证失败 · 极值位置不支持该报警", evidence + "\n结论：价格相对 24h 极值的距离明显未达到规则条件。")
            else -> unconfirmed("无法确认 · 与阈值过于接近", evidence + "\n结论：复核距离与阈值相差不到 1 个百分点，可能是 5m 聚合误差。")
        }
    }

    private fun evaluateDonchian(claim: Claim, points: List<OiHistoryApi.Point>, end: OiHistoryApi.Point): Result {
        val bars = (claim.windowSec / 300).coerceAtLeast(1)
        val endIdx = points.indexOf(end)
        if (endIdx < bars) {
            return unconfirmed("无法确认 · 通道数据不足", "服务器序列不足 $bars 根 5m 柱，无法计算通道。")
        }
        val prior = points.subList(endIdx - bars, endIdx)
        val upper = prior.maxOf { it.px }
        val lower = prior.minOf { it.px }
        if (upper <= 0.0 || lower <= 0.0) return unconfirmed("无法确认 · 通道数据异常", "通道上下轨计算失败。")

        // dir=0 是「上下轨都提醒」：任一方向突破都算满足，取更大的余量
        val upDiff = (end.px - upper) / upper * 100.0
        val downDiff = (lower - end.px) / lower * 100.0
        val margin = when {
            claim.dir > 0 -> upDiff - claim.threshold
            claim.dir < 0 -> downDiff - claim.threshold
            else -> maxOf(upDiff, downDiff) - claim.threshold
        }
        val evidence = if (claim.dir == 0) {
            "核对：唐奇安通道 · $bars 根 5m 上/下轨突破" +
                "\n独立复核（币安合约单所 5m）：前 $bars 根上轨 " + fmtPrice(upper) + " / 下轨 " + fmtPrice(lower) +
                "，触发价 " + fmtPrice(end.px) + "（上破 " + fmtPct(upDiff) + "，下破 " + fmtPct(downDiff) + "）"
        } else {
            val ref = if (claim.dir > 0) upper else lower
            val diff = if (claim.dir > 0) upDiff else downDiff
            "核对：唐奇安通道 · " + (if (claim.dir > 0) "突破" else "跌破") + " $bars 根 5m " +
                (if (claim.dir > 0) "上轨" else "下轨") +
                "\n独立复核（币安合约单所 5m）：前 $bars 根 " + (if (claim.dir > 0) "最高 " else "最低 ") + fmtPrice(ref) +
                "，触发价 " + fmtPrice(end.px) + "（" + fmtPct(diff) + "）"
        }
        return when {
            margin >= -0.15 -> passed("验证通过 · 通道突破支持该报警", evidence + "\n结论：价格确实越过了通道轨。")
            margin <= -0.5 -> failed("验证失败 · 通道突破不支持该报警", evidence + "\n结论：价格没有越过规则要求的通道轨。")
            else -> unconfirmed("无法确认 · 与轨线过于接近", evidence + "\n结论：复核价与通道轨相差不到 0.5%，无法确定是否有效突破。")
        }
    }

    // ================= 大单判定 =================

    internal fun evaluateWallFilled(claim: Claim, points: List<OiHistoryApi.Point>): Result {
        if (!claim.filled) {
            return unconfirmed("无法确认 · 历史盘口不保存", "大单报警来自实时盘口快照，服务器不保留历史挂单明细，无法事后复核这堵墙是否真实存在。")
        }
        if (!claim.priceEvidence) {
            return unconfirmed("无法确认 · 原报警缺少价格证据", "这条成交判定没有记录「价格走到过该价位」，无法用历史价格复核。")
        }
        if (claim.side != "B" && claim.side != "A") {
            return unconfirmed("无法确认 · 缺少买卖方向", "这条大单报警没有保存是买单墙还是卖单墙。")
        }
        if (claim.wallPrice <= 0.0) return unconfirmed("无法确认 · 缺少挂单价位", "报警没有保存挂单价位。")
        val window = points.filter { it.t in claim.at - 40 * MIN..claim.at }
        if (window.size < 2) {
            return unconfirmed("无法确认 · 缺少报警前后的价格序列", "服务器没有覆盖该时段的 5m 价格数据。")
        }
        val min = window.minOf { it.px }
        val max = window.maxOf { it.px }
        val isBid = claim.side == "B"
        val hit = if (isBid) min <= claim.wallPrice * 1.001 else max >= claim.wallPrice * 0.999
        val far = if (isBid) min > claim.wallPrice * 1.005 else max < claim.wallPrice * 0.995
        val sideText = if (isBid) "买单墙" else "卖单墙"
        val evidence = "核对：" + sideText + "被吃穿 @ " + fmtPrice(claim.wallPrice) +
            "\n独立复核（币安合约单所 5m）：报警前 40 分钟最低 " + fmtPrice(min) + " / 最高 " + fmtPrice(max)
        return when {
            hit -> passed("验证通过 · 价格确实触及该价位", evidence + "\n结论：价格走到过 $sideText 的价位，成交判定有价格证据支持。")
            far -> failed("验证失败 · 价格未触及该价位", evidence + "\n结论：价格从未接近 " + fmtPrice(claim.wallPrice) + "，这条「被吃穿」判定缺少价格证据。")
            else -> unconfirmed("无法确认 · 价格接近但未确认穿过", evidence + "\n结论：价格与挂单价位相差不到 0.5%，5m 聚合无法判定是否真正穿过。")
        }
    }

    // ================= 工具 =================

    private fun lastAtOrBefore(points: List<OiHistoryApi.Point>, target: Long, tolerance: Long): OiHistoryApi.Point? {
        var best: OiHistoryApi.Point? = null
        for (p in points) {
            if (p.t <= target) best = p else break
        }
        return best?.takeIf { target - it.t <= tolerance }
    }

    private fun closestWithin(points: List<OiHistoryApi.Point>, target: Long, tolerance: Long): OiHistoryApi.Point? {
        var best: OiHistoryApi.Point? = null
        var bestDiff = Long.MAX_VALUE
        for (p in points) {
            val d = abs(p.t - target)
            if (d < bestDiff) {
                best = p
                bestDiff = d
            }
        }
        return best?.takeIf { bestDiff <= tolerance }
    }

    private fun ruleLabel(rule: String): String = when (rule) {
        "CROSS" -> "价格穿越"
        "CHANGE" -> "涨跌幅"
        "NEAR_EXTREME" -> "距 24h 极值"
        "VOLUME_SURGE" -> "放量异动"
        "WICK_SPIKE" -> "瞬时插针"
        "TAKER_SURGE" -> "主动买盘占优"
        "DONCHIAN" -> "唐奇安通道"
        else -> rule.ifEmpty { "该规则" }
    }

    private fun fmtTime(ts: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

    private fun fmtPct(v: Double, signed: Boolean = true): String =
        if (signed) String.format(Locale.US, "%+.2f%%", v)
        else String.format(Locale.US, "%.2f%%", v)

    private fun fmtOi(v: Double): String = when {
        v >= 1e8 -> String.format(Locale.US, "%.2f 亿", v / 1e8)
        v >= 1e4 -> String.format(Locale.US, "%.0f 万", v / 1e4)
        else -> String.format(Locale.US, "%.0f", v)
    }

    private fun fmtPrice(v: Double): String =
        if (v >= 1000) String.format(Locale.US, "%,.2f", v)
        else String.format(Locale.US, "%.6g", v)

    private fun passed(headline: String, detail: String) = Result(Status.PASSED, headline, detail)
    private fun failed(headline: String, detail: String) = Result(Status.FAILED, headline, detail)
    private fun unconfirmed(headline: String, detail: String) = Result(Status.UNCONFIRMED, headline, detail)
    private fun error(message: String) = Result(Status.ERROR, "验证未完成 · 数据请求失败", message)
}
