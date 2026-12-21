package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 规则列表的渲染指纹（v1.87 修复「改完规则列表不更新」）。
 *
 * 这个 bug 的机制值得单独钉死：对话框保存走的是
 * `existing.apply { threshold = ... }`——**原地修改同一个对象**。
 * 于是新旧列表里装的是同一个实例，`List.equals` 逐元素比较时调用的是
 * data class 生成的 equals（比较字段），而「自己和自己」无论字段怎么改都相等。
 * 所以 `if (old == list) return` 永远成立，DiffUtil 被完全跳过，界面停在旧文案。
 *
 * 指纹是值而不是对象，改过就能发现。下面第一条测试就是复现旧写法的失效。
 */
class RuleRenderKeyTest {

    private fun rule(
        id: String = "r1",
        symbol: String = "BTCUSDT",
        type: RuleType = RuleType.CROSS,
        threshold: Double = 80_000.0
    ) = AlertRule(id = id, symbol = symbol, type = type, threshold = threshold)

    @Test
    fun `旧写法为什么会失效——同一对象自己等于自己`() {
        val r = rule()
        val old = listOf(r)
        r.threshold = 81_000.0            // 用户编辑
        val new = listOf(r)
        // 两边指向同一实例，字段是一起变的，所以永远「相等」
        assertEquals(old, new)
    }

    @Test
    fun `原地改阈值后指纹必须变化`() {
        val r = rule()
        val before = r.renderKey()
        r.threshold = 81_000.0
        assertNotEquals("改阈值必须让列表重绘", before, r.renderKey())
    }

    @Test
    fun `原地改方向、窗口、远近都要变化`() {
        val r = rule(type = RuleType.CHANGE)
        var before = r.renderKey()
        r.dir = -1
        assertNotEquals("方向进指纹", before, r.renderKey())

        before = r.renderKey()
        r.windowSec = RuleType.DAY_SEC
        assertNotEquals("窗口进指纹", before, r.renderKey())

        val n = rule(type = RuleType.NEAR_EXTREME)
        before = n.renderKey()
        n.far = true
        assertNotEquals("靠近/远离进指纹", before, n.renderKey())
    }

    @Test
    fun `改币种或换类型必须变化`() {
        val r = rule()
        var before = r.renderKey()
        r.symbol = "ETHUSDT"
        assertNotEquals(before, r.renderKey())

        val a = rule(threshold = 5.0)
        val b = AlertRule(id = "r1", symbol = "BTCUSDT", type = RuleType.WICK_SPIKE, threshold = 5.0)
        // 阈值相同但类型不同，列表文案完全不同（「价格 ≥ 5」vs「振幅 ≥ 5%」）
        assertNotEquals(a.renderKey(), b.renderKey())
    }

    @Test
    fun `开关状态变化要重绘`() {
        val r = rule()
        val before = r.renderKey()
        r.enabled = false
        assertNotEquals("停用的行要变灰，必须重绘", before, r.renderKey())
    }

    @Test
    fun `只改上次触发时间不能触发重绘`() {
        val r = rule()
        val before = r.renderKey()
        r.lastFireAt = System.currentTimeMillis()
        // 刻意排除：告警密集时 lastFireAt 一直在变，放进来会让列表莫名整行重绑
        assertEquals(before, r.renderKey())
    }

    @Test
    fun `同一对象连续取两次指纹稳定`() {
        val r = rule()
        assertEquals(r.renderKey(), r.renderKey())
    }

    @Test
    fun `模拟两次提交——编辑前后必须被识别为不同`() {
        val r = rule()
        var rendered = listOf(r.renderKey())     // 第一次 submit
        r.threshold = 79_000.0                   // 用户在对话框里改
        val incoming = listOf(r.renderKey())     // 第二次 submit
        assertNotEquals(rendered, incoming)

        // 再提交一次但没改：不该反复重绘
        rendered = incoming
        assertEquals("没改动时指纹必须一致", rendered, listOf(r.renderKey()))
    }
}
