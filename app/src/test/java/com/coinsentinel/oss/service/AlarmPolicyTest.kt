package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 响铃策略：通知不可见时不能响，响铃必须有上限 */
class AlarmPolicyTest {

    @Test
    fun `分钟数换算成毫秒`() {
        assertEquals(60_000L, AlarmPolicy.maxRingMs(1))
        assertEquals(180_000L, AlarmPolicy.maxRingMs(3))
        assertEquals(600_000L, AlarmPolicy.maxRingMs(10))
    }

    @Test
    fun `零和负数按兜底上限`() {
        // 「不限」不能真的无上限：<= 0 一律按 FALLBACK_MAX_MIN 执行，
        // 否则声/震/锁三者会一起无上限（P0-4）
        assertEquals(600_000L, AlarmPolicy.maxRingMs(0))
        assertEquals(600_000L, AlarmPolicy.maxRingMs(-5))
        assertEquals(AlarmPolicy.FALLBACK_MAX_MIN, AlarmPolicy.effectiveMaxMin(0))
        assertEquals(AlarmPolicy.FALLBACK_MAX_MIN, AlarmPolicy.effectiveMaxMin(AlarmPolicy.FALLBACK_MAX_MIN))
    }

    @Test
    fun `WakeLock 超时比响铃上限多留余量`() {
        assertEquals(180_000L + 30_000L, AlarmPolicy.wakeLockTimeoutMs(3))
        // 不限档位同样有硬超时，不会出现「WakeLock 永不释放」
        assertEquals(600_000L + 30_000L, AlarmPolicy.wakeLockTimeoutMs(0))
        // 超时必须严格大于上限，否则系统会先放锁、熄屏后铃声被 Doze 掐掉
        assertTrue(AlarmPolicy.wakeLockTimeoutMs(10) > AlarmPolicy.maxRingMs(10))
    }

    @Test
    fun `默认上限是三分钟`() {
        assertEquals(3, AlarmPolicy.DEFAULT_MAX_MIN)
        assertEquals(180_000L, AlarmPolicy.maxRingMs(AlarmPolicy.DEFAULT_MAX_MIN))
    }

    @Test
    fun `通知不可见时不允许响铃`() {
        assertTrue(AlarmPolicy.canRing(notificationsVisible = true))
        assertFalse(AlarmPolicy.canRing(notificationsVisible = false))
    }

    @Test
    fun `档位按分钟递增，不限排在最后`() {
        val options = AlarmPolicy.OPTIONS_MIN
        assertEquals(5, options.size)
        // 前四个是具体分钟数，严格递增
        assertEquals(listOf(1, 3, 5, 10), options.take(4).toList())
        // 「不限」放最后：放中间会让单选列表读起来很别扭
        assertEquals(0, options.last())
    }

    @Test
    fun `档位文案`() {
        assertEquals("3 分钟", AlarmPolicy.label(3))
        assertTrue(AlarmPolicy.label(0).contains("不限"))
    }

    @Test
    fun `停止后暂停默认五分钟`() {
        assertEquals(5, AlarmPolicy.DEFAULT_STOP_PAUSE_MIN)
    }

    @Test
    fun `停止后暂停档位永不暂停排第一`() {
        val options = AlarmPolicy.STOP_PAUSE_OPTIONS
        assertEquals(5, options.size)
        // 0 档排第一：想关掉这个副作用的人最多，藏到列表末尾等于没给
        assertEquals(0, options.first())
        assertEquals(listOf(1, 5, 15, 30), options.drop(1).toList())
    }

    @Test
    fun `停止后暂停文案`() {
        assertEquals("永不暂停", AlarmPolicy.stopPauseLabel(0))
        // 负数一律按「永不暂停」处理：配置坏了也不能变成「暂停 -1 分钟」这种怪状态
        assertEquals("永不暂停", AlarmPolicy.stopPauseLabel(-3))
        assertEquals("1 分钟", AlarmPolicy.stopPauseLabel(1))
        assertEquals("5 分钟", AlarmPolicy.stopPauseLabel(5))
        assertEquals("1 小时", AlarmPolicy.stopPauseLabel(60))
    }
}
