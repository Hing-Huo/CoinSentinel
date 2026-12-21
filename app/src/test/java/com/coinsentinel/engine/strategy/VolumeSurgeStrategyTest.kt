package com.coinsentinel.engine.strategy

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.RuleType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 放量规则的方向门槛（2026-11-05 新增）。
 *
 * 为什么必须钉住：只放量、价格没动的「横盘换手」不该报。
 * 删掉这层过滤后，每币每周的触发次数会从 3~9 次涨到 9~18 次，而且大部分没有方向——
 * 用户收到的通知从「有事发生」退化成「有人在倒手」，这就是它之前「没有作用」的原因。
 *
 * 四个边界都要覆盖：够量+有方向（报）、够量没方向（不报）、
 * 不够量（不报）、涨跌幅算不出来（不拦，宁多勿漏）。
 */
class VolumeSurgeStrategyTest {

    private fun view(ratio: Double, chg: Double) = object : MarketView {
        override val price = 100.0
        override val ts = 0L
        override val changePercent = 0.0
        override val high24h = 0.0
        override val low24h = 0.0
        override val takerBuyRatio = 0.5
        override fun changePct(windowSec: Int) = chg
        override fun amplitudePct(windowSec: Int) = 0.0
        override fun volumeSurgeRatio(windowSec: Int) = ratio
        override fun barsClosed(count: Int) = null
    }

    private fun rule(threshold: Double) = AlertRule(
        id = "t",
        symbol = "BTCUSDT",
        type = RuleType.VOLUME_SURGE,
        threshold = threshold,
        windowSec = 600
    )

    @Test
    fun `放量够且有方向才报`() {
        // 2026-11-05 当晚实测：10 分钟 2.45 倍、跌 1.21%。
        // 2.45 < 2.5 不报，2.6 才报——阈值精度就是这么点差别
        assertFalse(VolumeSurgeStrategy.evaluate(view(2.45, -1.21), rule(2.5)).hit)
        assertTrue(VolumeSurgeStrategy.evaluate(view(2.6, -1.21), rule(2.5)).hit)
        assertTrue(VolumeSurgeStrategy.evaluate(view(3.0, 1.5), rule(2.5)).hit)
    }

    @Test
    fun `放量够但价格没动不报`() {
        // 横盘换手：量放大 5 倍，价格只动 0.3%
        assertFalse(VolumeSurgeStrategy.evaluate(view(5.0, 0.3), rule(2.5)).hit)
        assertFalse(VolumeSurgeStrategy.evaluate(view(5.0, -0.4), rule(2.5)).hit)
        // 恰好卡在 1.0% 边界上应放行（>= 判定）
        assertTrue(VolumeSurgeStrategy.evaluate(view(5.0, -1.0), rule(2.5)).hit)
    }

    @Test
    fun `量不够时方向再大也不报`() {
        assertFalse(VolumeSurgeStrategy.evaluate(view(2.0, -3.0), rule(2.5)).hit)
    }

    @Test
    fun `历史不足时不拦`() {
        // changePct 返回 0 表示「算不出来」，此时宁可多响一次也别漏
        assertTrue(VolumeSurgeStrategy.evaluate(view(3.0, 0.0), rule(2.5)).hit)
    }

    @Test
    fun `ratio 为 0 表示无从判断，不报`() {
        assertFalse(VolumeSurgeStrategy.evaluate(view(0.0, -2.0), rule(2.5)).hit)
    }
}
