package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 规则生效时段：跨零点、全天、越界值 */
class AlertScheduleTest {

    private fun rule(from: Int, to: Int) = AlertRule(
        id = "w", symbol = "BTCUSDT", type = RuleType.CROSS, threshold = 1.0,
        activeFromHour = from, activeToHour = to
    )

    @Test
    fun `普通区间含头不含尾`() {
        assertTrue(AlertSchedule.inWindow(9, 9, 18))
        assertTrue(AlertSchedule.inWindow(17, 9, 18))
        assertFalse(AlertSchedule.inWindow(18, 9, 18))
        assertFalse(AlertSchedule.inWindow(8, 9, 18))
    }

    @Test
    fun `跨零点区间`() {
        // 23 点到次日 8 点
        assertTrue(AlertSchedule.inWindow(23, 23, 8))
        assertTrue(AlertSchedule.inWindow(0, 23, 8))
        assertTrue(AlertSchedule.inWindow(7, 23, 8))
        assertFalse(AlertSchedule.inWindow(8, 23, 8))
        assertFalse(AlertSchedule.inWindow(12, 23, 8))
    }

    @Test
    fun `起止相同表示全天`() {
        // 默认值就是 0/0，不能因此变成「只在 0 点生效一小时」
        assertTrue(AlertSchedule.inWindow(0, 0, 0))
        assertTrue(AlertSchedule.inWindow(13, 0, 0))
        assertEquals("全天", AlertSchedule.label(0, 0))
        assertTrue(AlertSchedule.inWindow(rule(0, 0), 3))
    }

    @Test
    fun `越界小时会被归一`() {
        assertEquals(21, AlertSchedule.normalizeHour(-3))
        assertEquals(1, AlertSchedule.normalizeHour(25))
        assertEquals(0, AlertSchedule.normalizeHour(24))
        // 用户填 -3 到 2，等价于 21 点到 2 点
        assertTrue(AlertSchedule.inWindow(23, -3, 2))
        assertFalse(AlertSchedule.inWindow(5, -3, 2))
    }

    @Test
    fun `时段文案`() {
        assertEquals("23:00–08:00", AlertSchedule.label(23, 8))
        assertEquals("09:00–18:00", AlertSchedule.label(9, 18))
    }

    @Test
    fun `规则判定用本地小时`() {
        val r = rule(9, 18)
        assertTrue(AlertSchedule.inWindow(r, 10))
        assertFalse(AlertSchedule.inWindow(r, 20))
    }
}
