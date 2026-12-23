package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 规则导出/导入：往返不丢字段、坏文件不崩、合并不覆盖现有规则 */
class RulesFileTest {

    private fun rule(
        id: String = "r1",
        symbol: String = "BTCUSDT",
        severity: Severity = Severity.RING
    ) = AlertRule(
        id = id, symbol = symbol, type = RuleType.CROSS, threshold = 65000.0,
        windowSec = 60, cooldownSec = 180, extra = ExtraCond.NONE,
        severity = severity, repeatMin = 15, activeFromHour = 9, activeToHour = 18,
        linkSymbol = "ETHUSDT", linkCond = LinkCond.CHANGE_UP, linkValue = 2.0
    )

    @Test
    fun `导出再导入字段完全一致`() {
        val src = listOf(rule())
        val text = RulesFile.export(src)
        val back = RulesFile.parse(text)
        assertNotNull(back)
        assertEquals(1, back!!.size)
        val r = back[0]
        assertEquals("BTCUSDT", r.symbol)
        assertEquals(65000.0, r.threshold, 1e-9)
        assertEquals(Severity.RING, r.severity)
        assertEquals(15, r.repeatMin)
        assertEquals(9, r.activeFromHour)
        assertEquals(18, r.activeToHour)
        assertEquals("ETHUSDT", r.linkSymbol)
        assertEquals(LinkCond.CHANGE_UP, r.linkCond)
        assertEquals(2.0, r.linkValue, 1e-9)
    }

    @Test
    fun `兼容纯数组格式`() {
        val arr = "[{\"id\":\"a\",\"symbol\":\"ETHUSDT\",\"type\":\"UP_CROSS\",\"threshold\":2500}]"
        val list = RulesFile.parse(arr)
        assertNotNull(list)
        assertEquals(1, list!!.size)
        assertEquals(2500.0, list[0].threshold, 1e-9)
    }

    @Test
    fun `非本应用文件返回 null`() {
        assertNull(RulesFile.parse(""))
        assertNull(RulesFile.parse("not json"))
        assertNull(RulesFile.parse("{\"foo\":1}"))
    }

    @Test
    fun `非法条目被跳过`() {
        val text = """{"rules":[{"id":"a","symbol":"","threshold":1},{"id":"b","symbol":"BTCUSDT","threshold":0},{"id":"c","symbol":"ETHUSDT","threshold":2500}]}"""
        val list = RulesFile.parse(text)!!
        assertEquals(1, list.size)
        assertEquals("c", list[0].id)
    }

    @Test
    fun `合并时保留现有规则`() {
        val cur = listOf(rule(id = "a"))
        val inc = listOf(rule(id = "a", symbol = "CHANGED"), rule(id = "b", symbol = "SOLUSDT"))
        val merged = RulesFile.merge(cur, inc)
        assertEquals(2, merged.size)
        // 同 id 不被覆盖
        assertEquals("BTCUSDT", merged[0].symbol)
        assertEquals("SOLUSDT", merged[1].symbol)
    }

    /**
     * 载入内置预设必须用「以预设为准」：预设阈值随版本由 rule_calibrate_auto.py
     * 重新校准，若同 id 永远以现有为准，老用户永远拿不到校准更新。
     * 手工导入仍保持「现有为准」（导回旧备份不能覆盖刚改过的规则）。
     */
    @Test
    fun `载入预设以预设为准刷新同id规则`() {
        val cur = listOf(
            rule(id = "p1", symbol = "BTCUSDT"),
            rule(id = "mine", symbol = "DOTUSDT")   // 用户自己的规则，不能被动
        )
        val preset = listOf(
            rule(id = "p1", symbol = "BTCUSDT").copy(threshold = 99000.0),
            rule(id = "p2", symbol = "ETHUSDT")
        )
        val m = RulesFile.mergeWithStats(cur, preset, updateExisting = true)
        assertEquals(3, m.rules.size)
        assertEquals(1, m.added)
        assertEquals(1, m.updated)
        // 同 id 被预设刷新
        assertEquals(99000.0, m.rules.first { it.id == "p1" }.threshold, 1e-9)
        // 用户自己的规则原样保留
        assertEquals("DOTUSDT", m.rules.first { it.id == "mine" }.symbol)
    }

    @Test
    fun `载入预设整组替换，旧预设清掉、用户规则保留`() {
        val userRule = rule(id = "b1e7c9d2-4a55-4c2f-9d17-2f6a0b8e3c11", symbol = "DOTUSDT")
        val cur = listOf(
            rule(id = "cs-old-ETHUSDT", symbol = "ETHUSDT"),   // 旧预设有、新的没有
            rule(id = "cs-up-BTCUSDT", symbol = "BTCUSDT"),    // 新旧都有
            userRule
        )
        val preset = listOf(
            rule(id = "cs-up-BTCUSDT", symbol = "BTCUSDT").copy(threshold = 99000.0),
            rule(id = "cs-wick-BTCUSDT", symbol = "BTCUSDT")
        )
        val m = RulesFile.replacePresetSubset(cur, preset)
        assertEquals(3, m.rules.size)
        assertEquals(1, m.removed)
        assertEquals(1, m.added)
        assertEquals(1, m.updated)
        assertTrue(m.rules.none { it.id == "cs-old-ETHUSDT" })
        assertTrue(m.rules.any { it.id == userRule.id && it.symbol == "DOTUSDT" })
        assertEquals(99000.0, m.rules.first { it.id == "cs-up-BTCUSDT" }.threshold, 1e-9)
    }

    @Test
    fun `没有 id 的导入项被丢弃`() {
        val inc = listOf(rule(id = ""))
        assertTrue(RulesFile.merge(emptyList(), inc).isEmpty())
    }

    @Test
    fun `导出空列表也合法`() {
        val text = RulesFile.export(emptyList())
        assertEquals(0, RulesFile.parse(text)!!.size)
    }

    /**
     * 导入/手写 JSON 绕过编辑框，超出本地价格队列（35 分钟）的窗口会被静默降级。
     * 这里要求解析时按编辑框同一口径夹取。
     */
    @Test
    fun `导入时超出本地历史的窗口被夹取`() {
        val src = listOf(
            rule(id = "c1").copy(type = RuleType.CHANGE, windowSec = 7200),
            rule(id = "w1").copy(type = RuleType.WICK_SPIKE, windowSec = 7200),
            rule(id = "v1").copy(type = RuleType.VOLUME_SURGE, windowSec = 3600)
        )
        val back = RulesFile.parse(RulesFile.export(src))!!
        assertEquals(3, back.size)
        assertEquals(RuleWindow.TICK_HISTORY_SEC, back[0].windowSec)
        assertEquals(RuleWindow.TICK_HISTORY_SEC, back[1].windowSec)
        // v2.3.23 起放量窗口上限 300 → 600 秒（基线随队列延长到 65 分钟）
        assertEquals(600, back[2].windowSec)
    }
}
