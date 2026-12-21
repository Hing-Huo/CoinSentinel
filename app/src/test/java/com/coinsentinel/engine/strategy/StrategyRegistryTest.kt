package com.coinsentinel.engine.strategy

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.RuleSpecs
import com.coinsentinel.data.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 策略注册表的一致性护栏。
 *
 * 加一种规则要改三处（枚举 / RuleSpec / Strategy），而漏掉其中任何一处
 * **都不会编译报错**：
 *  - 缺 Strategy：规则能建、永远不响；
 *  - 缺 RuleSpec：编辑框里没有方向选项、窗口按默认 10 秒夹；
 *  - 枚举加了没进预设测试：用户看到第 7 种，但没人知道它没接线。
 *
 * 这组用例就是替编译器和人眼盯住这三件事。
 */
class StrategyRegistryTest {

    @Test
    fun `每个类型都有策略`() {
        for (t in RuleType.values()) {
            assertTrue("$t 没有注册策略，规则会永远不触发", StrategyRegistry.has(t))
        }
    }

    @Test
    fun `每个类型都有可读描述与方向定义`() {
        for (t in RuleType.values()) {
            val spec = RuleSpecs.of(t)
            val rule = AlertRule("x", "BTCUSDT", t, 1.0)
            assertTrue("$t 的描述为空", spec.describe(rule).isNotBlank())
            if (t.needDir) {
                assertTrue("$t 需要方向但没有可选项", spec.dirOptions.isNotEmpty())
                assertTrue("$t 的方向选项必须覆盖 +1 / -1", spec.dirOptions.any { it.dir == 1 })
                assertTrue("$t 的方向选项必须覆盖两端", spec.dirOptions.any { it.dir == -1 })
            }
        }
    }

    @Test
    fun `注册表没有重复实现`() {
        val types = StrategyRegistry.all.map { it.type }
        assertEquals("同一类型注册了两次", types.size, types.distinct().size)
        assertEquals("有类型没进注册表", RuleType.values().size, types.size)
    }

    @Test
    fun `唐奇安依赖柱缓冲且可回测`() {
        val s = StrategyRegistry.of(RuleType.DONCHIAN)
        assertTrue("唐奇安要读 5m 柱", s.needsBars)
        assertTrue("唐奇安可以回测", RuleSpecs.of(RuleType.DONCHIAN).backtestable)
        assertFalse("taker 占比不能回测", RuleSpecs.of(RuleType.TAKER_SURGE).backtestable)
    }
}
