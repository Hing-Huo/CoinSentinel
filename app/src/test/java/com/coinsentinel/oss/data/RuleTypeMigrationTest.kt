package com.coinsentinel.oss.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 类型收敛（v1.85，13 种 → 6 种）的旧数据迁移。
 *
 * 这组用例是**唯一的证据**：一旦这里有名字漏掉，用户升级后那条规则会静默退化成
 * 「价格穿越」，从此在错误的价位报警——比不报更难发现。
 */
class RuleTypeMigrationTest {

    private fun legacy(type: String, windowSec: Int = 60, extra: String = "NONE"): AlertRule {
        val o = JSONObject()
            .put("id", "old")
            .put("symbol", "BTCUSDT")
            .put("type", type)
            .put("threshold", 5.0)
            .put("windowSec", windowSec)
            .put("extra", extra)
        return AlertRule.fromJson(o)
    }

    @Test
    fun `穿越两个方向迁移成同一类型加方向`() {
        val up = legacy("UP_CROSS")
        assertEquals(RuleType.CROSS, up.type)
        assertEquals(1, up.dir)

        val down = legacy("DOWN_CROSS")
        assertEquals(RuleType.CROSS, down.type)
        assertEquals(-1, down.dir)
    }

    @Test
    fun `24h 涨跌迁移后窗口必须是 1 天`() {
        // 老备份里 CHANGE_UP 的 windowSec 是 60（它根本不看窗口）。
        // 迁移时若原样保留，规则会从「24h 涨 5%」变成「1 分钟涨 5%」——几乎永远不触发。
        val up = legacy("CHANGE_UP", windowSec = 60)
        assertEquals(RuleType.CHANGE, up.type)
        assertEquals(1, up.dir)
        assertEquals(RuleType.DAY_SEC, up.windowSec)

        val down = legacy("CHANGE_DOWN")
        assertEquals(RuleType.CHANGE, down.type)
        assertEquals(-1, down.dir)
        assertEquals(RuleType.DAY_SEC, down.windowSec)
    }

    @Test
    fun `短时急涨跌迁移后保留原窗口`() {
        val up = legacy("SPIKE_UP", windowSec = 120)
        assertEquals(RuleType.CHANGE, up.type)
        assertEquals(1, up.dir)
        assertEquals(120, up.windowSec)

        val down = legacy("SPIKE_DOWN", windowSec = 90)
        assertEquals(-1, down.dir)
        assertEquals(90, down.windowSec)
    }

    @Test
    fun `四个位置类迁移成极值类型的方向加远近`() {
        val nearHigh = legacy("NEAR_HIGH")
        assertEquals(RuleType.NEAR_EXTREME, nearHigh.type)
        assertEquals(1, nearHigh.dir)
        assertFalse("接近高点 = 靠近", nearHigh.far)

        val drawdown = legacy("DRAWDOWN")
        assertEquals(RuleType.NEAR_EXTREME, drawdown.type)
        assertEquals(1, drawdown.dir)
        assertTrue("回撤 = 高点方向的远离", drawdown.far)

        val nearLow = legacy("NEAR_LOW")
        assertEquals(-1, nearLow.dir)
        assertFalse(nearLow.far)

        val rebound = legacy("REBOUND")
        assertEquals(-1, rebound.dir)
        assertTrue("反弹 = 低点方向的远离", rebound.far)
    }

    @Test
    fun `附加条件的方向迁移`() {
        assertEquals(ExtraCond.CHANGE, legacy("UP_CROSS", extra = "CHANGE_UP").extra)
        assertEquals(1, legacy("UP_CROSS", extra = "CHANGE_UP").extraDir)

        val down = legacy("UP_CROSS", extra = "CHANGE_DOWN")
        assertEquals(ExtraCond.CHANGE, down.extra)
        assertEquals(-1, down.extraDir)

        // 持仓量附加条件已下线：旧规则迁移为无条件，但主规则仍保留
        assertEquals(ExtraCond.NONE, legacy("UP_CROSS", extra = "OI_UP").extra)
        assertEquals(ExtraCond.NONE, legacy("UP_CROSS", extra = "OI_DOWN").extra)

        val funding = legacy("UP_CROSS", extra = "FUNDING_BELOW")
        assertEquals(ExtraCond.FUNDING, funding.extra)
        assertEquals(-1, funding.extraDir)
    }

    @Test
    fun `成交额附加条件被移除后退化成无条件`() {
        // 这个条件与「放量异动」规则重复，v1.85 直接删掉。
        // 退化时必须回到 NONE，不能留一个「条件存在但没有数据」的状态把报警拦住。
        val r = legacy("UP_CROSS", extra = "VOLUME_ABOVE")
        assertEquals(ExtraCond.NONE, r.extra)
    }

    @Test
    fun `未知类型退化成价格穿越而不是崩掉`() {
        val r = legacy("SOME_FUTURE_TYPE")
        assertEquals(RuleType.CROSS, r.type)
        assertEquals(1, r.dir)
    }

    @Test
    fun `新格式存读一轮后方向与远近不丢`() {
        val original = AlertRule(
            id = "r1", symbol = "ETHUSDT", type = RuleType.NEAR_EXTREME,
            threshold = 3.0, dir = -1, far = true,
            extra = ExtraCond.FUNDING, extraValue = 0.05, extraDir = -1
        )
        val back = AlertRule.fromJson(original.toJson())
        assertEquals(RuleType.NEAR_EXTREME, back.type)
        assertEquals(-1, back.dir)
        assertTrue(back.far)
        assertEquals(ExtraCond.FUNDING, back.extra)
        assertEquals(-1, back.extraDir)
    }

    @Test
    fun `规则描述把方向说清楚`() {
        // 描述文案是用户在列表里唯一能看到的东西：写错方向等于报错方向
        val cross = AlertRule("i", "BTCUSDT", RuleType.CROSS, 65000.0, dir = -1)
        assertTrue(cross.describe(), cross.describe().contains("价格 ≤"))

        val change = AlertRule("i", "BTCUSDT", RuleType.CHANGE, 5.0, dir = -1, windowSec = RuleType.DAY_SEC)
        assertTrue(change.describe(), change.describe().contains("24h 内跌"))

        val near = AlertRule("i", "BTCUSDT", RuleType.NEAR_EXTREME, 2.0, dir = 1)
        assertTrue(near.describe(), near.describe().contains("距 24h 高点"))

        val drawdown = AlertRule("i", "BTCUSDT", RuleType.NEAR_EXTREME, 3.0, dir = 1, far = true)
        assertTrue(drawdown.describe(), drawdown.describe().contains("回撤"))

        val rebound = AlertRule("i", "BTCUSDT", RuleType.NEAR_EXTREME, 5.0, dir = -1, far = true)
        assertTrue(rebound.describe(), rebound.describe().contains("反弹"))
    }
}
