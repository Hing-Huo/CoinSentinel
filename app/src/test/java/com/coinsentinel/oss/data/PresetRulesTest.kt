package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 预设规则文件（`rules/coinsentinel-preset.json`）与内置资源
 * （`app/src/main/assets/coinsentinel-preset.json`），两者必须完全一致。
 *
 * **为什么要有这个测试**：规则文件是脚本生成的 JSON，一旦某条规则的
 * 字段名写错（比如 `windowSec` 写成 `window`），`RulesFile.parse`
 * 会**静默丢字段**——规则照样导入，但窗口变成默认 60 秒、方向变成向上。
 * 用户看到的是「导入成功但行为不对」，几乎不可能自己查出来。
 *
 * 所以这里直接拿真文件过一遍 `RulesFile.parse`，并逐条检查语义。
 *
 * v2.3.19 起预设**每币只给 3 条**（用户要求「每个币的预载提醒不要超过 3 条」）：
 * 插针 / 放量 / 24h 涨跌（双向）。阈值随每次重定标变化，**不把具体数值写死**，
 * 改钉结构与量级。
 */
class PresetRulesTest {

    /** 预设文件路径：模块工作目录 app/ → 上级是项目根 */
    private fun presetFile(): File {
        val candidates = listOf(
            File("../rules/coinsentinel-preset.json"),
            File("../../rules/coinsentinel-preset.json"),
            File("rules/coinsentinel-preset.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到预设规则文件，试过：${candidates.map { it.absolutePath }}")
    }

    /** 应用实际打包进 APK 的预设资源。 */
    private fun bundledPresetFile(): File {
        val candidates = listOf(
            File("src/main/assets/coinsentinel-preset.json"),
            File("app/src/main/assets/coinsentinel-preset.json")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到内置预设文件，试过：${candidates.map { it.absolutePath }}")
    }

    @Test
    fun `仓库预设与应用内置资源完全一致`() {
        assertEquals(
            "rules/coinsentinel-preset.json 与 app/src/main/assets/coinsentinel-preset.json 不一致，请同步后提交",
            presetFile().readText(),
            bundledPresetFile().readText()
        )
    }

    private fun parse(): List<AlertRule> {
        val text = presetFile().readText()
        val list = RulesFile.parse(text)
        assertNotNull("预设文件必须能被解析", list)
        return list!!
    }

    private val syms = listOf(
        "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT",
        "XRPUSDT", "DOGEUSDT", "ADAUSDT", "LINKUSDT"
    )

    /** 每个币必须有的 3 条规则 */
    private val requiredKeys = listOf("wick", "vol", "chg")

    @Test
    fun `预设文件能被解析且条数正确`() {
        val rules = parse()
        assertEquals("预设规则应为 8 币 × 3 条", 24, rules.size)
        val text = presetFile().readText()
        val count = org.json.JSONObject(text).optInt("count", -1)
        assertEquals("count 字段与实际条数不一致", count, rules.size)
    }

    /** 用户的硬要求：每个币的预载提醒不超过 3 条。 */
    @Test
    fun `每个币不超过三条规则`() {
        val rules = parse()
        for ((sym, list) in rules.groupBy { it.symbol }) {
            assertTrue(
                "$sym 有 ${list.size} 条预载规则（上限 3）：${list.map { it.id }}",
                list.size <= 3
            )
        }
    }

    @Test
    fun `所有规则 id 唯一`() {
        val rules = parse()
        val ids = rules.map { it.id }
        val dup = ids.groupBy { it }.filterValues { it.size > 1 }.keys
        assertTrue("存在重复 id（导入时会被静默丢掉）：$dup", dup.isEmpty())
        assertTrue("存在空 id（merge 时会被丢掉）", rules.none { it.id.isBlank() })
    }

    @Test
    fun `每个币的三条规则齐全`() {
        val rules = parse()
        for (sym in syms) {
            val ids = rules.filter { it.symbol == sym }.map { it.id }.toSet()
            for (key in requiredKeys) {
                assertTrue("$sym 缺少 cs-$key 规则，实际有 $ids", "cs-$key-$sym" in ids)
            }
        }
    }

    /** 阈值不再写死具体值，但要守住「量级」与「按币缩放」两条。 */
    @Test
    fun `阈值落在合理量级且按币缩放`() {
        val rules = parse()
        fun one(id: String) = rules.firstOrNull { it.id == id }

        for (sym in syms) {
            val wick = one("cs-wick-$sym")!!.threshold
            val vol = one("cs-vol-$sym")!!.threshold
            val chg = one("cs-chg-$sym")!!.threshold

            assertTrue("$sym 插针阈值 $wick 不在 0.5–8% 量级", wick in 0.5..8.0)
            // 2026-11-05：放量改成「10 分钟窗口 + 1% 方向门槛」后，倍数被窗口摊平，
            // 阈值落回 2–3×。护栏同步放宽到 2–10×，同时挡住「调回 20× 等于永不触发」这种退化。
            assertTrue("$sym 放量阈值 $vol 不在 2–10× 量级", vol in 2.0..10.0)
            assertTrue("$sym 24h 涨跌阈值 $chg 不在 5–40% 量级", chg in 5.0..40.0)
        }

        // 按币缩放：BTC 的 24h 阈值必须小于 DOGE（波动率差 3–8 倍）
        assertTrue(
            "BTC 的 24h 阈值应低于 DOGE",
            one("cs-chg-BTCUSDT")!!.threshold < one("cs-chg-DOGEUSDT")!!.threshold
        )
        assertTrue(
            "BTC 的插针阈值应低于 DOGE",
            one("cs-wick-BTCUSDT")!!.threshold < one("cs-wick-DOGEUSDT")!!.threshold
        )
    }

    @Test
    fun `窗口落在引擎真实支持的范围`() {
        val rules = parse()
        for (r in rules) {
            when (r.type) {
                RuleType.WICK_SPIKE ->
                    assertTrue("${r.id} 插针窗口应 ≤300 秒", r.windowSec in 10..300)
                RuleType.VOLUME_SURGE ->
                    // 上限 600 秒（10 分钟）：基线要往前取 5 个等长窗口（50 分钟），
                    // 引擎队列保留时长同步延到 65 分钟。再长就取不到基线，函数恒返回 0。
                    assertTrue("${r.id} 放量窗口应在 10–600 秒",
                        r.windowSec in 10..600)
                RuleType.CHANGE -> {
                    // 引擎只留 35 分钟历史：CHANGE 只能是 2100（35 分钟）或 86400（24h）。
                    // 36 分钟–24h 会被静默降级，预设里绝不能出现。
                    assertTrue(
                        "${r.id} 涨跌窗口异常：${r.windowSec}（只允许 2100 / 86400）",
                        r.windowSec == 2100 || r.windowSec == 86400
                    )
                }
                RuleType.NEAR_EXTREME ->
                    assertTrue("${r.id} 极值规则窗口异常：${r.windowSec}",
                        r.windowSec in 10..86400)
                RuleType.TAKER_SURGE ->
                    assertTrue("${r.id} 买盘窗口异常", r.windowSec in 10..300)
                RuleType.CROSS -> Unit
            }
            assertTrue("${r.id} 阈值必须为正", r.threshold > 0.0)
        }
    }

    @Test
    fun `分级与时段符合设计`() {
        val rules = parse()
        // 插针与放量是事实型 → 响铃
        for (r in rules.filter { it.id.startsWith("cs-wick-") || it.id.startsWith("cs-vol-") }) {
            assertEquals("${r.id} 应为响铃", Severity.RING, r.severity)
        }
        // 方向性判断 → 仅通知 + 限时段
        for (r in rules.filter { it.id.startsWith("cs-chg-") }) {
            assertEquals("${r.id} 应仅通知", Severity.NOTIFY, r.severity)
            assertTrue("${r.id} 应限时段", r.activeFromHour > 0)
        }
        // 放量限 8:00 起
        for (r in rules.filter { it.id.startsWith("cs-vol-") }) {
            assertEquals("${r.id} 放量应从 8 点起", 8, r.activeFromHour)
        }
    }

    /**
     * 24h 涨跌是一条**双向**规则：`dir = 0`。
     *
     * 这是「每币 3 条」能同时保住涨跌两个方向的前提——拆成两条就 4 条了。
     * 一旦有人把 dir 改回 1，用户在跌 15% 的那天会**收不到任何提醒**，
     * 而 App 里看上去「有 24h 涨跌规则」，极难发现。所以钉死。
     */
    @Test
    fun `24h 涨跌是双向单条规则`() {
        val rules = parse()
        for (sym in syms) {
            val chg = rules.firstOrNull { it.id == "cs-chg-$sym" }
            assertNotNull("$sym 缺少 24h 涨跌规则", chg)
            assertEquals("${chg!!.id} 方向应为 0（双向）", 0, chg.dir)
            assertEquals("${chg.id} 窗口应为 24h", 86400, chg.windowSec)
            assertEquals("${chg.id} 类型应为 CHANGE", RuleType.CHANGE, chg.type)
            assertTrue("${chg.id} 描述里应写明双向：${chg.describe()}",
                chg.describe().contains("涨跌"))
            // 双向规则必须带 armed：一波行情里只提醒一次
            assertTrue("${chg.id} 应带 armed", chg.armed)
        }
    }

    /**
     * 预设里不放联动规则：每币上限 3 条，加了联动就变 4 条。
     * 引擎仍支持 `linkCond`，用户需要时可手动加。
     */
    @Test
    fun `预设不含跨币联动规则`() {
        val rules = parse()
        val links = rules.filter { it.linkCond != LinkCond.NONE }
        assertTrue("预设里不该有联动规则（会突破每币 3 条上限）：${links.map { it.id }}",
            links.isEmpty())
    }

    @Test
    fun `导出再导入描述不变`() {
        val rules = parse()
        val back = RulesFile.parse(RulesFile.export(rules))
        assertNotNull(back)
        assertEquals(rules.size, back!!.size)
        for (i in rules.indices) {
            assertEquals("第 $i 条描述不一致", rules[i].describe(), back[i].describe())
        }
    }

    @Test
    fun `合并导入不会重复`() {
        val rules = parse()
        val merged = RulesFile.merge(rules, rules)
        assertEquals("重复导入不应增加条数", rules.size, merged.size)
    }

    /**
     * 预设里不能出现均线交叉语义的规则。
     *
     * 维护者在 8 币 4 年 2h 数据上实测：
     * MA5/20 金叉死叉净年化 **4.69%**（买入持有 20.64%）、Calmar **0.07**、每年 140 笔。
     * 也就是「胜率 17%、年化 <7%」这条外部经验在我们数据上完全成立。
     * 加一条均线规则进预设，等于默认给用户一个负期望信号，所以用测试钉死。
     */
    @Test
    fun `预设规则不含均线交叉语义`() {
        val rules = parse()
        val allowed = setOf(
            RuleType.CROSS, RuleType.CHANGE, RuleType.NEAR_EXTREME,
            RuleType.VOLUME_SURGE, RuleType.WICK_SPIKE, RuleType.TAKER_SURGE
        )
        for (r in rules) {
            assertTrue("${r.symbol} 的规则类型 ${r.type} 不在允许集合内", r.type in allowed)
            val desc = r.describe()
            assertTrue("规则描述里出现了均线语义：$desc", !desc.contains("均线") && !desc.contains("MA"))
        }
    }
}
