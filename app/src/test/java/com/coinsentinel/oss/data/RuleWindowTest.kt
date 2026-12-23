package com.coinsentinel.oss.data

import com.coinsentinel.oss.engine.RuleEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 观察窗口夹取（[RuleWindow]）。
 *
 * 这里钉的是一个真实发生过的 bug：判「超过 24 小时」用了 `>` 而不是 `>=`，
 * 于是 86400 落进「36 分钟 ~ 24 小时」那一档，被改成 2100。
 * 表现是——**任何 24h 涨跌规则只要在编辑框里点一次保存，就静默变成 35 分钟规则**，
 * 列表里还弹「已按 35 分钟保存」，用户只会以为自己填错了。
 */
class RuleWindowTest {

    @Test
    fun `24 小时窗口必须原样保留`() {
        val fix = RuleWindow.clamp(RuleType.CHANGE, RuleType.DAY_SEC)
        assertEquals("86400 是合法的一档，不能被夹成 35 分钟", 86_400, fix.windowSec)
        assertNull("合法值不该弹提示", fix.hint)
    }

    @Test
    fun `超过 24 小时夹到 24 小时并提示`() {
        val fix = RuleWindow.clamp(RuleType.CHANGE, 90_000)
        assertEquals(86_400, fix.windowSec)
        assertNotNull("静默截断最坑，必须提示", fix.hint)
    }

    @Test
    fun `中间段夹到 35 分钟并提示`() {
        // 36 分钟 ~ 23:59 这段本地队列没有点，只能按 35 分钟算
        for (raw in listOf(2_101, 3_600, 43_200, 86_399)) {
            val fix = RuleWindow.clamp(RuleType.CHANGE, raw)
            assertEquals("raw=$raw 应夹到 35 分钟", RuleWindow.TICK_HISTORY_SEC, fix.windowSec)
            assertNotNull("raw=$raw 应提示", fix.hint)
        }
    }

    @Test
    fun `短窗口原样保留且不提示`() {
        for (raw in listOf(60, 300, 2_100)) {
            val fix = RuleWindow.clamp(RuleType.CHANGE, raw)
            assertEquals(raw, fix.windowSec)
            assertNull(fix.hint)
        }
    }

    @Test
    fun `窗口下限是 10 秒`() {
        assertEquals(10, RuleWindow.clamp(RuleType.CHANGE, 0).windowSec)
        assertEquals(10, RuleWindow.clamp(RuleType.CROSS, -5).windowSec)
    }

    @Test
    fun `放量窗口最长 600 秒`() {
        // 2026-11-05：上限 300 → 600 秒。600 本身合法，不该弹提示
        val ok = RuleWindow.clamp(RuleType.VOLUME_SURGE, 600)
        assertEquals(600, ok.windowSec)
        assertNull("600 秒是合法上限，不该提示", ok.hint)
        // 超过才夹并提示
        val over = RuleWindow.clamp(RuleType.VOLUME_SURGE, 3_600)
        assertEquals(600, over.windowSec)
        assertNotNull("超上限必须提示，静默截断最坑", over.hint)
        assertEquals(60, RuleWindow.clamp(RuleType.VOLUME_SURGE, 60).windowSec)
        assertNull(RuleWindow.clamp(RuleType.VOLUME_SURGE, 60).hint)
    }

    @Test
    fun `插针窗口最长 35 分钟`() {
        val fix = RuleWindow.clamp(RuleType.WICK_SPIKE, 3_600)
        assertEquals(RuleWindow.TICK_HISTORY_SEC, fix.windowSec)
        assertNotNull(fix.hint)
        assertEquals(300, RuleWindow.clamp(RuleType.WICK_SPIKE, 300).windowSec)
    }

    @Test
    fun `规则窗口上限不能超过本地报价队列`() {
        // 两个常量分居 data / engine 两层（避免 data 反向依赖 engine）。
        // 2026-11-05 起不再要求相等：队列为了放量基线延长到 65 分钟，
        // 而用户能设的窗口仍是 35 分钟。但窗口上限绝不能超过队列，
        // 否则规则会静默降级成「按队列最早那个点算」。
        assertTrue(
            "窗口上限 ${RuleWindow.TICK_HISTORY_SEC}s 超过了队列 ${RuleEngine.HISTORY_WINDOW_SEC}s",
            RuleWindow.TICK_HISTORY_SEC <= RuleEngine.HISTORY_WINDOW_SEC
        )
    }
}
