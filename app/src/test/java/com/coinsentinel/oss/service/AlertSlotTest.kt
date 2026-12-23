package com.coinsentinel.oss.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警通知槽位轮转。
 *
 * 背景：`nm.notify` 同一个 ID 会覆盖。原先固定 1500，几秒内接连两条告警时
 * 通知栏只剩最后一条。去掉同币种 60 秒节流后这个坑会被放大，所以改成 4 槽轮转。
 */
class AlertSlotTest {

    @Test
    fun `槽位是连续的四个 id`() {
        assertArrayEquals(intArrayOf(1500, 1501, 1502, 1503), AlertSlot.all())
    }

    @Test
    fun `依次前进并在第四个之后回到第一个`() {
        assertEquals(1501, AlertSlot.next(1500))
        assertEquals(1502, AlertSlot.next(1501))
        assertEquals(1503, AlertSlot.next(1502))
        // 最后一个要回卷，否则下一次 notify 会落到没人 cancel 的 id 上
        assertEquals(1500, AlertSlot.next(1503))
    }

    @Test
    fun `脏值一律回到起始槽`() {
        assertEquals(1500, AlertSlot.next(0))
        assertEquals(1500, AlertSlot.next(-1))
        assertEquals(1500, AlertSlot.next(1499))
        assertEquals(1500, AlertSlot.next(1504))
        assertEquals(1500, AlertSlot.next(9999))
    }

    @Test
    fun `跑满一圈后回到起点`() {
        var id = AlertSlot.BASE
        repeat(AlertSlot.COUNT) { id = AlertSlot.next(id) }
        assertEquals(AlertSlot.BASE, id)
    }

    @Test
    fun `只在槽位范围内判定`() {
        assertTrue(AlertSlot.isSlot(1500))
        assertTrue(AlertSlot.isSlot(1503))
        assertFalse(AlertSlot.isSlot(1499))
        assertFalse(AlertSlot.isSlot(1504))
        // 前台服务通知用的 1001 不能被当成告警槽位误 cancel
        assertFalse(AlertSlot.isSlot(1001))
    }
}
