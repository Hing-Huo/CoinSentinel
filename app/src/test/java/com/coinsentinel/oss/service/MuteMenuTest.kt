package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 告警页「暂停」菜单：档位是数据不是下标，永远不该点错档 */
class MuteMenuTest {

    @Test
    fun `未暂停时没有恢复项`() {
        val items = MuteMenu.items(0, false, 5)
        // 只有 3 个时长档 + 永不暂停档
        assertEquals(4, items.size)
        assertEquals(listOf(30, 120, 480), items.filterIsInstance<MuteMenu.Item.Pause>().map { it.minutes })
        assertEquals(1, items.count { it is MuteMenu.Item.StopPauseForever })
    }

    @Test
    fun `暂停中第一个是恢复项`() {
        val items = MuteMenu.items(12, false, 5)
        assertTrue(items.first() is MuteMenu.Item.Resume)
        // 恢复项插在最前，时长档原样在后
        assertEquals(listOf(30, 120, 480), items.filterIsInstance<MuteMenu.Item.Pause>().map { it.minutes })
    }

    @Test
    fun `永不暂停档永远排最后`() {
        for (left in listOf(0, 8)) {
            for (fromStop in listOf(false, true)) {
                val items = MuteMenu.items(left, fromStop, 5)
                assertTrue("left=$left fromStop=$fromStop", items.last() is MuteMenu.Item.StopPauseForever)
            }
        }
    }

    @Test
    fun `手动暂停的恢复文案不带自动字样`() {
        val items = MuteMenu.items(30, fromStop = false, stopPauseMinutes = 5)
        val resume = items.first() as MuteMenu.Item.Resume
        assertTrue(MuteMenu.label(resume).contains("取消暂停"))
    }

    @Test
    fun `自动暂停的恢复文案说清来源`() {
        val items = MuteMenu.items(5, fromStop = true, stopPauseMinutes = 5)
        val resume = items.first() as MuteMenu.Item.Resume
        assertTrue(MuteMenu.label(resume).contains("自动暂停"))
    }

    @Test
    fun `已设永不暂停时该档带勾选标记`() {
        val items = MuteMenu.items(0, false, 0)
        val forever = items.last() as MuteMenu.Item.StopPauseForever
        assertTrue(MuteMenu.label(forever).contains("✓"))
        // 未设时提示当前档位
        val items2 = MuteMenu.items(0, false, 5)
        val forever2 = items2.last() as MuteMenu.Item.StopPauseForever
        assertTrue(MuteMenu.label(forever2).contains("5 分钟"))
    }

    @Test
    fun `时长档文案小时和分钟`() {
        assertEquals("暂停 30 分钟", MuteMenu.label(MuteMenu.Item.Pause(30)))
        assertEquals("暂停 2 小时", MuteMenu.label(MuteMenu.Item.Pause(120)))
        assertEquals("暂停 8 小时", MuteMenu.label(MuteMenu.Item.Pause(480)))
    }

    @Test
    fun `labels 与 items 一一对应`() {
        val items = MuteMenu.items(3, true, 15)
        val labels = MuteMenu.labels(items)
        assertEquals(items.size, labels.size)
        // 永不暂停项是最后一条
        assertTrue(labels.last().contains("永不暂停"))
    }

    /**
     * 用户要的入口就叫「永不暂停」，菜单里必须原样出现这六个字，
     * 且排在最前——排在括号里的说明再清楚，用户找不到就等于没加。
     */
    @Test
    fun `永不暂停档以永不暂停开头`() {
        for (cur in listOf(0, 1, 5, 15, 30)) {
            val label = MuteMenu.label(MuteMenu.Item.StopPauseForever(cur))
            assertTrue("cur=$cur label=$label", label.startsWith("永不暂停"))
        }
    }

    /**
     * 只写「永不暂停」会被读成「一直静音」，与真正想做的事（永久暂停）相反。
     * 未设置时必须带「停止响铃」这个限定语，且不能出现「永久」二字。
     */
    @Test
    fun `未设置时文案限定为停止响铃后不再静音`() {
        val label = MuteMenu.label(MuteMenu.Item.StopPauseForever(5))
        assertTrue(label, label.contains("停止响铃后"))
        assertTrue(label, !label.contains("永久"))
        // 当前档位要能看见，否则用户不知道点下去改变了什么
        assertTrue(label, label.contains("5 分钟"))
    }

    /** 这一档是开关：已经关掉时再点一下要能改回默认档，不能只能关不能开 */
    @Test
    fun `已设永不暂停时再点改回默认档`() {
        assertEquals(AlarmPolicy.DEFAULT_STOP_PAUSE_MIN, MuteMenu.toggleTarget(0))
        assertEquals(0, MuteMenu.toggleTarget(AlarmPolicy.DEFAULT_STOP_PAUSE_MIN))
        assertEquals(0, MuteMenu.toggleTarget(30))
        // 已关闭时的文案要写明点一下会改回什么
        val label = MuteMenu.label(MuteMenu.Item.StopPauseForever(0))
        assertTrue(label, label.contains("改回"))
        assertTrue(label, label.contains("${AlarmPolicy.DEFAULT_STOP_PAUSE_MIN} 分钟"))
    }
}
