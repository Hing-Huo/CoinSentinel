package com.coinsentinel.oss.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则内容相等的判断。
 *
 * AlertRule 是 data class，但字段都是 `var`，而引擎线程会就地改
 * `armed` / `lastFireAt`，主线程拿到的还是**同一个对象**——
 * 所以 `==`（引用相等）判断不出「内容变了」。
 *
 * 列表 DiffUtil 需要一个「内容是否相同」的判断，
 * 否则规则触发后卡片上那行「上次触发 X 分钟前」不会刷新。
 */
class AlertRuleContentTest {

    private fun rule(id: String = "r1") = AlertRule(
        id = id,
        symbol = "BTCUSDT",
        type = RuleType.CROSS,
        threshold = 79000.0
    )

    @Test
    fun `完全相同的规则内容相等`() {
        assertTrue(rule().contentEquals(rule()))
    }

    @Test
    fun `阈值不同则不等`() {
        val a = rule()
        val b = rule().apply { threshold = 80000.0 }
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `启用状态不同则不等`() {
        val a = rule()
        val b = rule().apply { enabled = false }
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `触发时间不同则不等`() {
        val a = rule()
        val b = rule().apply { lastFireAt = 1700000000000L }
        assertFalse("触发时间变了必须重绑，否则卡片不刷新", a.contentEquals(b))
    }

    @Test
    fun `方向不同则不等`() {
        // 类型收敛后「向上/向下」是 dir 字段，不再是两个枚举——这里钉住它仍参与内容比较
        val a = rule()
        val b = rule().apply { dir = -1 }
        assertFalse("方向变了必须重绑，否则卡片显示的还是旧方向", a.contentEquals(b))
    }

    @Test
    fun `生效时段不同则不等`() {
        val a = rule()
        val b = rule().apply { activeFromHour = 20; activeToHour = 8 }
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `联动条件不同则不等`() {
        val a = rule()
        val b = rule().apply { linkSymbol = "ETHUSDT"; linkCond = LinkCond.CHANGE_DOWN }
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `id 不同则不等`() {
        assertFalse(rule("r1").contentEquals(rule("r2")))
    }

    @Test
    fun `armed 变化不算内容变化`() {
        // armed 是引擎的内部装填状态，不出现在卡片文案上，
        // 不该触发重绑（否则每次行情来一次 armed 翻转就全量重绑）
        val a = rule()
        val b = rule().apply { armed = !a.armed }
        assertTrue(a.contentEquals(b))
    }
}
