package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 穿越类规则的重新装填门槛（v1.94）。
 *
 * 修复前只要 `!hit` 就重新装填：阈值 80000，价格回到 79999 就装填好了，
 * 涨回 80000 又是一次报警。配合 180 秒冷却就变成「每 3 分钟响一次」——
 * **阈值设得越准越吵**，用户会以为软件出问题了。
 *
 * 现在要求回退到阈值里侧至少 0.15%（80000 → 120 USDT）才重新装填。
 */
class RuleEngineCrossRearmTest {

    private val engine = RuleEngine()
    private val base = 1_700_000_000_000L

    private fun rule(dir: Int = 1, threshold: Double = 80_000.0) = AlertRule(
        id = "c1",
        symbol = "BTCUSDT",
        type = RuleType.CROSS,
        threshold = threshold,
        dir = dir,
        cooldownSec = 0,        // 排除冷却干扰，只测装填逻辑
        armed = true
    )

    private fun tick(price: Double, atSec: Int) =
        Ticker("BTCUSDT", price, 0.0, 0.0, 0.0, 0.0, base + atSec * 1000L)

    @Test
    fun `向上穿越首次触发`() {
        val r = rule()
        assertTrue(engine.onTicker(tick(80_050.0, 0), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `只回撤零点零零六不重新装填`() {
        val r = rule()
        engine.onTicker(tick(80_050.0, 0), listOf(r), 10)          // 触发，armed = false
        engine.onTicker(tick(79_995.0, 1), listOf(r), 10)          // 回撤 0.006%，远不到 0.15%
        assertFalse(
            "0.006% 的回撤不该重新装填，否则价格在阈值附近抖一下就再响一次",
            engine.onTicker(tick(80_010.0, 2), listOf(r), 10).isNotEmpty()
        )
    }

    @Test
    fun `回撤超过零点一五后再次上穿要重新报`() {
        val r = rule()
        engine.onTicker(tick(80_050.0, 0), listOf(r), 10)
        engine.onTicker(tick(79_800.0, 1), listOf(r), 10)          // 回撤 0.25% > 0.15%
        assertTrue(
            "真回撤之后的再次突破应当重新提醒",
            engine.onTicker(tick(80_010.0, 2), listOf(r), 10).isNotEmpty()
        )
    }

    @Test
    fun `回撤恰好卡在门槛上不装填`() {
        val r = rule()
        engine.onTicker(tick(80_050.0, 0), listOf(r), 10)
        // 门槛 = 80000 × 0.0015 = 120 → 临界价 79880，等于它仍在里侧边界，不装填
        engine.onTicker(tick(79_880.0, 1), listOf(r), 10)
        assertFalse(engine.onTicker(tick(80_010.0, 2), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `下穿规则同样要求回撤`() {
        val r = rule(dir = -1)
        assertTrue(engine.onTicker(tick(79_950.0, 0), listOf(r), 10).isNotEmpty())   // 下穿触发
        engine.onTicker(tick(80_005.0, 1), listOf(r), 10)                            // 反弹 0.006%，不够
        assertFalse(
            "向上抖回一点点不该重新装填",
            engine.onTicker(tick(79_990.0, 2), listOf(r), 10).isNotEmpty()
        )

        engine.onTicker(tick(80_200.0, 3), listOf(r), 10)                             // 反弹 0.25%
        assertTrue(
            "真反弹之后的再次下穿应当重新提醒",
            engine.onTicker(tick(79_990.0, 4), listOf(r), 10).isNotEmpty()
        )
    }

    @Test
    fun `低价格标的的门槛按比例缩放`() {
        // 0.5 × 0.0015 = 0.00075 —— 不能用固定金额，否则低价币永远装填不上
        val r = rule(threshold = 0.5)
        engine.onTicker(tick(0.505, 0), listOf(r), 10)
        engine.onTicker(tick(0.4999, 1), listOf(r), 10)      // 回撤 0.02%，不够
        assertFalse(engine.onTicker(tick(0.501, 2), listOf(r), 10).isNotEmpty())

        engine.onTicker(tick(0.498, 3), listOf(r), 10)        // 回撤 0.4%，够
        assertTrue(engine.onTicker(tick(0.501, 4), listOf(r), 10).isNotEmpty())
    }
}
