package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主动买盘占优（TAKER_SURGE）。
 *
 * 这个条件最容易出错的地方不是阈值判断，而是**数据缺失**：
 * 中继没升级到 v5 时 takerBuyRatio 恒为 0，若把 0 当成"买盘占比 0%"参与比较，
 * 要么永远不触发（跟 ≥60 比），要么配上反向规则就天天误报。所以这里专门钉死。
 */
class RuleEngineTakerTest {

    private val engine = RuleEngine()
    private val base = 1_700_000_000_000L

    private fun rule(threshold: Double, cooldownSec: Int = 300) = AlertRule(
        id = "taker",
        symbol = "BTCUSDT",
        type = RuleType.TAKER_SURGE,
        threshold = threshold,
        cooldownSec = cooldownSec,
        armed = true
    )

    private fun tick(ratio: Double, atSec: Int = 0, price: Double = 100.0) =
        Ticker("BTCUSDT", price, 0.0, 0.0, 0.0, 0.0, base + atSec * 1000L, ratio)

    @Test
    fun `主动买占比超过阈值时触发`() {
        val r = rule(60.0)
        assertTrue(engine.onTicker(tick(0.65), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `占比不到阈值时不触发`() {
        val r = rule(60.0)
        assertFalse(engine.onTicker(tick(0.55), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `占比恰好等于阈值时触发`() {
        val r = rule(60.0)
        assertTrue(engine.onTicker(tick(0.60), listOf(r), 10).isNotEmpty())
    }

    /**
     * 关键回归：数据缺失（0）必须是「不判断」，不能当成 0%。
     * 中继没升级、或换到不提供该字段的数据源时，全靠这条兜住。
     */
    @Test
    fun `数据缺失时不触发`() {
        val r = rule(60.0)
        assertFalse(engine.onTicker(tick(0.0), listOf(r), 10).isNotEmpty())
        // 阈值设成 0 也不能被 0 触发
        assertFalse(engine.onTicker(tick(0.0, 1), listOf(rule(0.1)), 10).isNotEmpty())
    }

    @Test
    fun `冷却期内不重复触发`() {
        val r = rule(60.0, cooldownSec = 300)
        assertTrue(engine.onTicker(tick(0.8, 0), listOf(r), 10).isNotEmpty())
        // 冷却靠系统时钟，同一个测试里连续两次一定在冷却期内
        assertFalse(engine.onTicker(tick(0.9, 1), listOf(r), 10).isNotEmpty())
    }

    /**
     * 买盘占比完全可能连续几十分钟停在 60% 以上。只靠冷却的话会每 5 分钟响一次，
     * 属于纯骚扰——所以它必须和穿越型规则一样有 armed：报一次之后要回落到阈值
     * 以下才重新装填。
     */
    @Test
    fun `持续高于阈值只报一次，回落后再上穿才再报`() {
        val r = rule(60.0, cooldownSec = 0) // 冷却设 0，专测 armed 而不被测流挡住
        assertTrue("首次上穿应报", engine.onTicker(tick(0.70, 0), listOf(r), 10).isNotEmpty())
        assertFalse("仍在阈值上，armed 已解除，不该重复", engine.onTicker(tick(0.72, 1), listOf(r), 10).isNotEmpty())
        assertFalse("回落到阈值下不报，但要重新装填", engine.onTicker(tick(0.50, 2), listOf(r), 10).isNotEmpty())
        assertTrue("重新上穿应再报一次", engine.onTicker(tick(0.65, 3), listOf(r), 10).isNotEmpty())
    }

    /**
     * 回归：占比在阈值附近抖动（66%→39%→41%）不应反复触发。
     * 回落必须跌到 0.9× 阈值以下（54%）才重新装填——模拟器实测 80 秒内
     * 连响两次就是缺了这条滞回。
     */
    @Test
    fun `阈值附近抖动不反复触发`() {
        val r = rule(60.0, cooldownSec = 0)
        assertTrue("首次上穿应报", engine.onTicker(tick(0.65, 0), listOf(r), 10).isNotEmpty())
        assertFalse("回落到 55%，未到 0.9×阈值，不装填", engine.onTicker(tick(0.55, 1), listOf(r), 10).isNotEmpty())
        assertFalse("又上穿 61%，armed 仍解除，不报", engine.onTicker(tick(0.61, 2), listOf(r), 10).isNotEmpty())
        assertFalse("再回落 40% 仍未到 0.9×阈值", engine.onTicker(tick(0.40, 3), listOf(r), 10).isNotEmpty())
        assertTrue("跌到 30%（< 0.9×60=54），装填，下次上穿才报", engine.onTicker(tick(0.30, 4), listOf(r), 10).isEmpty())
        assertFalse("30% 本身低于阈值，不报", engine.onTicker(tick(0.30, 5), listOf(r), 10).isNotEmpty())
        assertTrue("回升到 66%，重新装填后正常报", engine.onTicker(tick(0.66, 6), listOf(r), 10).isNotEmpty())
    }

    /**
     * 数据缺失（ratio=0）不能当成「回落到阈值以下」，否则断流期间规则会被悄悄
     * 重新装填，一恢复就多报一次。
     */
    @Test
    fun `数据缺失不会重置装填状态`() {
        val r = rule(60.0, cooldownSec = 0)
        assertTrue(engine.onTicker(tick(0.70, 0), listOf(r), 10).isNotEmpty())
        assertFalse("断流不报", engine.onTicker(tick(0.0, 1), listOf(r), 10).isNotEmpty())
        assertFalse("恢复后仍在阈值上，不该把它当成新的一次上穿", engine.onTicker(tick(0.72, 2), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `占比超过 1 视作数据坏了，不触发`() {
        // 有的中继误传百分数（60 而不是 0.6）。按 6000% 处理会让规则每一拍都命中，
        // 而用户完全看不出是数据源的问题。
        val r = rule(60.0)
        assertFalse(engine.onTicker(tick(60.0), listOf(r), 10).isNotEmpty())
    }
}
