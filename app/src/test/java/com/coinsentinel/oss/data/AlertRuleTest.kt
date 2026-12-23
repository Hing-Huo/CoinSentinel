package com.coinsentinel.oss.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则持久化。
 *
 * 曾经出现过"改完阈值退出重进就变回去"，本质是落盘字段不完整或类型不对，
 * 这里用往返序列化把字段集合锁住。
 */
class AlertRuleTest {

    @Test
    fun `序列化往返不丢任何字段`() {
        val src = AlertRule(
            id = "rule-9",
            symbol = "SOLUSDT",
            type = RuleType.CHANGE,
            threshold = 2.5,
            windowSec = 300,
            enabled = false,
            armed = false,
            lastFireAt = 1_700_000_000_123L,
            cooldownSec = 600
        )

        val back = AlertRule.fromJson(src.toJson())
        assertEquals(src, back)
    }

    @Test
    fun `未知规则类型降级为突破而不是崩溃`() {
        val o = JSONObject().put("type", "SOMETHING_NEW").put("symbol", "BTCUSDT")
        assertEquals(RuleType.CROSS, AlertRule.fromJson(o).type)
    }

    @Test
    fun `缺字段时用默认值`() {
        val r = AlertRule.fromJson(JSONObject())
        assertEquals(60, r.windowSec)
        assertEquals(180, r.cooldownSec)
        assertTrue(r.enabled)
        assertTrue(r.armed)
    }

    @Test
    fun `保存未武装状态后重进不会重复报警`() {
        // armed=false 落盘 → 读回仍是 false，避免重启后又把同一个突破报一遍
        val r = AlertRule("id", "BTCUSDT", RuleType.CROSS, 100.0).apply {
            armed = false
            lastFireAt = 1_700_000_000_000L
        }
        val back = AlertRule.fromJson(r.toJson())
        assertEquals(false, back.armed)
        assertEquals(1_700_000_000_000L, back.lastFireAt)
    }

    @Test
    fun `descriptions 覆盖全部规则类型`() {
        RuleType.entries.forEach { type ->
            val text = AlertRule("id", "BTCUSDT", type, 1.2345).describe()
            assertTrue("$type 的描述不应为空", text.isNotEmpty())
        }
    }

    @Test
    fun `附加条件的百分比不用价格格式的小数位`() {
        // 曾出现「价格 ≥ 90000.00 且资金费率 ≥ 0.050000%」这种六位小数
        val r = AlertRule("id", "BTCUSDT", RuleType.CROSS, 90_000.0).apply {
            extra = ExtraCond.FUNDING
            extraValue = 0.05
            extraDir = -1
        }
        val text = r.describe()
        assertTrue(text, text.contains("0.05%"))
        assertTrue(text, !text.contains("0.050000"))
    }

    @Test
    fun `附加条件整数阈值不显示多余小数`() {
        val r = AlertRule("id", "BTCUSDT", RuleType.CROSS, 100.0).apply {
            extra = ExtraCond.CHANGE
            extraValue = 3.0
        }
        assertTrue(r.describe(), r.describe().contains("3%"))
    }

    @Test
    fun `主条件阈值不显示多余的尾零`() {
        // 按币定标后阈值大量是 9.5 / 17.5 这类值，列表里曾显示成「≥ 17.5000%」
        val chg = AlertRule("id", "BTCUSDT", RuleType.CHANGE, 9.5, windowSec = RuleType.DAY_SEC)
        assertTrue(chg.describe(), chg.describe().contains("9.5%"))
        assertTrue(chg.describe(), !chg.describe().contains("9.5000"))

        // 价格类阈值同理：90000.00 → 90000
        val cross = AlertRule("id", "BTCUSDT", RuleType.CROSS, 90_000.0)
        assertTrue(cross.describe(), cross.describe().contains("≥ 90000"))
        assertTrue(cross.describe(), !cross.describe().contains("90000.00"))

        // 小数位有意义时不能被抹掉
        val fine = AlertRule("id", "DOGEUSDT", RuleType.CROSS, 0.07737)
        assertTrue(fine.describe(), fine.describe().contains("0.07737"))
    }

    @Test
    fun `资金费率取负的条件说明带减号`() {
        val r = AlertRule("id", "BTCUSDT", RuleType.CROSS, 100.0).apply {
            extra = ExtraCond.FUNDING
            extraValue = 0.05
            extraDir = -1
        }
        assertTrue(r.describe(), r.describe().contains("-0.05%"))
    }

    @Test
    fun `没有附加条件时说明里不出现且字`() {
        val r = AlertRule("id", "BTCUSDT", RuleType.CROSS, 100.0)
        assertTrue(!r.describe().contains("且"))
        assertEquals("", r.describeExtra())
    }
}
