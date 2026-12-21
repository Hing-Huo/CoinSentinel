package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 响铃上限的计时语义。
 *
 * 这两条在真机上都是「静默失效」：上限不生效时铃声会一直响，
 * 而用户以为是「闹钟就该一直响」，不会想到是配置没被读。
 */
class RingWatchdogTest {

    @Test
    fun `首次告警排出完整上限`() {
        val wd = RingWatchdog()
        assertTrue(wd.arm(1_000L, 180_000L))
        assertEquals(181_000L, wd.deadline())
        assertTrue(wd.armed(1_500L))
    }

    @Test
    fun `密集告警不续期`() {
        // 每条告警都重排的话，上限会被无限续期：连续有信号时铃声能响一整夜
        val wd = RingWatchdog()
        assertTrue(wd.arm(1_000L, 180_000L))
        assertFalse(wd.arm(60_000L, 180_000L))
        assertFalse(wd.arm(120_000L, 180_000L))
        assertEquals("截止时刻不能因为后来的告警被推后", 181_000L, wd.deadline())
    }

    @Test
    fun `起播阶段不会解除已排的上限`() {
        // commitPrepared 只允许动播放器，不许调 disarm。
        // 这里钉住状态机本身：没有任何 disarm 时，计时必须一直在。
        val wd = RingWatchdog()
        assertTrue(wd.arm(1_000L, 180_000L))
        assertTrue("起播后上限必须仍然有效", wd.armed(1_200L))
    }

    @Test
    fun `停声后可以重新计时`() {
        val wd = RingWatchdog()
        assertTrue(wd.arm(1_000L, 180_000L))
        wd.disarm()
        assertFalse(wd.armed(2_000L))
        assertTrue("用户停声后来了新告警，必须重新排一轮", wd.arm(3_000L, 180_000L))
        assertEquals(183_000L, wd.deadline())
    }

    @Test
    fun `到点后可以重新计时`() {
        val wd = RingWatchdog()
        assertTrue(wd.arm(1_000L, 60_000L))
        // 到点：任务已触发，内部会 disarm；即便没来得及调，也不该挡住下一轮
        assertTrue(wd.arm(100_000L, 60_000L))
        assertEquals(160_000L, wd.deadline())
    }

    @Test
    fun `上限为 0 时永不排程`() {
        // 0 = 「不限（直到手动停止）」，属于用户明确选择，不能偷偷给个默认值
        val wd = RingWatchdog()
        assertFalse(wd.arm(1_000L, 0L))
        assertFalse(wd.armed(2_000L))
        assertEquals(0L, wd.deadline())
        // 负数同样当「不限」，不能算出过去的截止时刻
        assertFalse(wd.arm(1_000L, -5_000L))
    }
}
