package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「距触发」文案。
 *
 * 这些字会直接出现在规则列表里，用户拿它判断「阈值是不是定得太严」。
 * 算错一个百分点比不显示更糟：他会照着这个数把规则改坏。
 */
class RuleProgressTest {

    @Test
    fun `穿越未到阈值时按百分比报差距`() {
        val up = RuleProgress.cross(75_000.0, 1, 76_000.0)!!
        assertEquals("差 1.33%", up.text)
        assertFalse(up.met)

        // 向下穿越：价格还在阈值上方，同样是「差」
        val down = RuleProgress.cross(75_000.0, -1, 74_000.0)!!
        assertEquals("差 1.33%", down.text)
        assertFalse(down.met)
    }

    @Test
    fun `穿越已经越过时报越过的幅度`() {
        val up = RuleProgress.cross(77_000.0, 1, 76_000.0)!!
        assertEquals("已越过 1.30%", up.text)
        assertTrue(up.met)

        val down = RuleProgress.cross(73_500.0, -1, 74_000.0)!!
        assertEquals("已越过 0.68%", down.text)
        assertTrue(down.met)
    }

    @Test
    fun `穿越的数据无效时不给数字`() {
        assertNull(RuleProgress.cross(Double.NaN, 1, 76_000.0))
        assertNull(RuleProgress.cross(0.0, 1, 76_000.0))
        assertNull(RuleProgress.cross(75_000.0, 1, 0.0))
    }

    @Test
    fun `涨跌按百分点报差距`() {
        val up = RuleProgress.change(1.24, 1, 2.0)!!
        assertEquals("差 0.76%", up.text)
        assertFalse(up.met)

        // 反向时离得更远，差距是 2 - (-0.5) = 2.5
        val opposite = RuleProgress.change(-0.5, 1, 2.0)!!
        assertEquals("差 2.50%", opposite.text)
    }

    @Test
    fun `双向涨跌按绝对值算差距`() {
        val notYet = RuleProgress.change(-1.2, 0, 2.0)!!
        assertEquals("差 0.80%", notYet.text)

        // 跌 2.6% 同样算越过（dir=0 是双向）
        val met = RuleProgress.change(-2.6, 0, 2.0)!!
        assertEquals("已 -2.60%", met.text)
        assertTrue(met.met)
    }

    @Test
    fun `下跌方向到达阈值时报当前值`() {
        val met = RuleProgress.change(-2.5, -1, 2.0)!!
        assertEquals("已 -2.50%", met.text)
        assertTrue(met.met)

        val notYet = RuleProgress.change(-1.5, -1, 2.0)!!
        assertEquals("差 0.50%", notYet.text)
    }

    @Test
    fun `历史不足的涨跌不显示`() {
        assertNull(RuleProgress.change(Double.NaN, 1, 2.0))
    }

    @Test
    fun `放量先报倍数差距`() {
        val i = RuleProgress.surge(2.7, 0.5, 3.0)
        assertEquals("2.7× / 3.0×", i.text)
        assertFalse(i.met)
    }

    @Test
    fun `量够但价格没动时要说清还差多少`() {
        // 3.2 倍已经过线，但价格只动了 0.4%，策略的方向门槛是 1%
        val i = RuleProgress.surge(3.2, 0.4, 3.0)
        assertEquals("量够 · 价差 0.60%", i.text)
        assertFalse(i.met)
    }

    @Test
    fun `量价都满足时报已达成`() {
        val i = RuleProgress.surge(3.2, 2.0, 3.0)
        assertEquals("已 3.2×", i.text)
        assertTrue(i.met)
    }

    @Test
    fun `放量历史不足时说量能不足而不是差三倍`() {
        // 引擎用 0 表示「无从判断」。说「差 3 倍」会让用户以为快到了
        assertEquals("量能数据不足", RuleProgress.surge(0.0, 0.0, 3.0).text)
        // move 无法计算（0 视为历史不足）时不拦，只说倍数
        assertEquals("已 3.2×", RuleProgress.surge(3.2, 0.0, 3.0).text)
    }
}
