package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 中继流量估算。
 *
 * 这些数字直接决定设置页上那句「约 1.06 GB / 2 GB」，用户会拿它当决策依据，
 * 所以断言全部写成**手算出来的绝对数值**，而不是复用实现里的公式——
 * 否则常量改错了测试照样绿。
 *
 * 标定基准（中继 v4 实测，2026-10-23）：
 *   4 币 fmt=2 单次 body 278 B + 头 300 B；6 个值/币（比 v3 多 24h 高低价）；
 *   2 秒一轮时 12 币约 1.35 GB/月。
 */
class TrafficEstimateTest {

    @Test
    fun `分批次数按 20 个币一组`() {
        assertEquals(0, TrafficEstimate.callsPerRound(0))
        assertEquals(1, TrafficEstimate.callsPerRound(1))
        assertEquals(1, TrafficEstimate.callsPerRound(20))
        assertEquals(2, TrafficEstimate.callsPerRound(21))
        assertEquals(2, TrafficEstimate.callsPerRound(40))
        assertEquals(3, TrafficEstimate.callsPerRound(41))
    }

    @Test
    fun `一轮字节数等于头加每币正文`() {
        // 4 币：300 + 68×4 = 572（body 278 B + 头 300 B，中继 v4 实测）
        assertEquals(572L, TrafficEstimate.bytesPerRound(4))
        assertEquals(0L, TrafficEstimate.bytesPerRound(0))
        assertEquals(300L + 68L, TrafficEstimate.bytesPerRound(1))
        // 21 币要拆两批，响应头要付两次：(300+68×20) + (300+68×1)
        assertEquals(1660L + 368L, TrafficEstimate.bytesPerRound(21))
    }

    @Test
    fun `间隔只夹到 1 至 10 秒，不再额外加 2 秒下限`() {
        // 合约链路完全按用户选择跑，估算必须一致
        assertEquals(1, TrafficEstimate.effectiveIntervalSec(0))
        assertEquals(1, TrafficEstimate.effectiveIntervalSec(1))
        assertEquals(2, TrafficEstimate.effectiveIntervalSec(2))
        assertEquals(5, TrafficEstimate.effectiveIntervalSec(5))
        assertEquals(10, TrafficEstimate.effectiveIntervalSec(10))
        // 脏配置落在 99 时实际按 10 秒跑，不夹上限会把流量低估十倍
        assertEquals(10, TrafficEstimate.effectiveIntervalSec(99))
        assertEquals(1, TrafficEstimate.effectiveIntervalSec(-3))
    }

    @Test
    fun `1 秒的流量正好是 2 秒的两倍`() {
        val one = TrafficEstimate.priceMonthlyMb(12, 1, viaRelay = true)
        val two = TrafficEstimate.priceMonthlyMb(12, 2, viaRelay = true)
        assertEquals(two * 2, one, 0.01)
        // 12 币 1 秒约 2.7 GB，已经越过 2 GB 免费额度
        assertTrue("1 秒应超过免费额度，实际 $one", one > TrafficEstimate.FREE_QUOTA_MB)
    }

    @Test
    fun `4 币 2 秒一轮约 707 MB`() {
        // 30×86400/2 = 1,296,000 轮 × 572 B = 741,312,000 B ÷ 1,048,576 = 706.96 MB
        val mb = TrafficEstimate.priceMonthlyMb(4, 2, viaRelay = true)
        assertEquals(706.96, mb, 0.05)
        assertEquals("707 MB", TrafficEstimate.format(mb))
    }

    @Test
    fun `12 币 2 秒一轮约 1_35 GB`() {
        // 1,296,000 轮 × 1116 B = 1,446,336,000 B ÷ 1,048,576 = 1379.3 MB
        val mb = TrafficEstimate.priceMonthlyMb(12, 2, viaRelay = true)
        assertEquals(1379.3, mb, 0.2)
        assertEquals("1.35 GB", TrafficEstimate.format(mb))
    }

    @Test
    fun `币种数越多流量线性增长`() {
        val four = TrafficEstimate.priceMonthlyMb(4, 2, viaRelay = true)
        val eight = TrafficEstimate.priceMonthlyMb(8, 2, viaRelay = true)
        // 8 币每轮 300+544=844 B，4 币 572 B，比值 1.475（不是 2：响应头被摊薄了）
        assertEquals(eight / four, 844.0 / 572.0, 0.001)
    }

    @Test
    fun `间隔翻倍流量减半`() {
        val two = TrafficEstimate.priceMonthlyMb(12, 2, viaRelay = true)
        val four = TrafficEstimate.priceMonthlyMb(12, 4, viaRelay = true)
        assertEquals(two / 2.0, four, 0.01)
    }

    @Test
    fun `价格不走中继时为 0`() {
        assertEquals(0.0, TrafficEstimate.priceMonthlyMb(12, 2, viaRelay = false), 0.0)
        assertEquals(0.0, TrafficEstimate.priceMonthlyMb(0, 2, viaRelay = true), 0.0)
    }

    @Test
    fun `指标流量按 15 分钟缓存计`() {
        // 2,592,000/900 = 2880 次/币 × 4 币 × (300+220) B = 5,990,400 B ÷ 1,048,576 = 5.713 MB
        val mb = TrafficEstimate.metaMonthlyMb(4, viaRelay = true)
        assertEquals(5.713, mb, 0.01)
        assertEquals("5.7 MB", TrafficEstimate.format(mb))
        assertTrue("费率/持仓量应远小于价格链路", mb < 10.0)
        assertEquals(0.0, TrafficEstimate.metaMonthlyMb(4, viaRelay = false), 0.0)
    }

    @Test
    fun `流量格式`() {
        assertEquals("0", TrafficEstimate.format(0.0))
        assertEquals("0.50 MB", TrafficEstimate.format(0.5))
        assertEquals("5.7 MB", TrafficEstimate.format(5.71))
        assertEquals("860 MB", TrafficEstimate.format(860.0))
        assertEquals("1.06 GB", TrafficEstimate.format(1082.7))
    }

    @Test
    fun `额度占比`() {
        assertEquals(0, TrafficEstimate.quotaPercent(0.0))
        assertEquals(50, TrafficEstimate.quotaPercent(1024.0))
        assertEquals(100, TrafficEstimate.quotaPercent(2048.0))
        assertEquals(999, TrafficEstimate.quotaPercent(1_000_000.0))
    }

    @Test
    fun `全走中继时展示价格与指标两行`() {
        val text = TrafficEstimate.describe(12, 2, priceViaRelay = true, metaViaRelay = true)
        assertTrue(text, text.contains("合约取价 1.35 GB/月"))
        assertTrue(text, text.contains("12 币 · 2 秒/轮"))
        assertTrue(text, text.contains("费率/持仓量 17.1 MB/月"))
        assertTrue(text, text.contains("免费额度"))
    }

    @Test
    fun `价格切到 Gate 后不再计入价格流量`() {
        val text = TrafficEstimate.describe(12, 1, priceViaRelay = false, metaViaRelay = true)
        assertTrue(text, text.contains("不占用中继额度"))
        assertTrue(text, !text.contains("合约取价 0."))
        assertTrue(text, !text.contains("GB/月"))
    }

    @Test
    fun `没有币种时给明确文案而不是说走 Gate`() {
        val text = TrafficEstimate.describe(0, 1, priceViaRelay = false, metaViaRelay = false)
        assertTrue(text, text.contains("暂无监控币种"))
        assertTrue(text, !text.contains("Gate"))
    }

    @Test
    fun `超过 20 币种时标题里标出拆几批`() {
        val text = TrafficEstimate.describe(25, 2, priceViaRelay = true, metaViaRelay = true)
        assertTrue(text, text.contains("25 币 · 2 秒/轮 · 2 批"))
        assertTrue(text, text.contains("每批最多 20 个币种"))
        assertTrue(text, text.contains("响应头"))
    }

    @Test
    fun `20 币以内不出现拆批提示`() {
        val text = TrafficEstimate.describe(20, 2, priceViaRelay = true, metaViaRelay = true)
        assertTrue(text, !text.contains("批"))
        assertTrue(text, !text.contains("拆"))
    }

    @Test
    fun `全都直连时合计为 0`() {
        val text = TrafficEstimate.describe(8, 1, priceViaRelay = false, metaViaRelay = false)
        assertTrue(text, text.contains("合计 0"))
    }

    @Test
    fun `远超额度时给出超出百分比`() {
        // 60 币 × 1 秒档（实际 2 秒）：每轮 3×(300+68×20) = 4,980 B
        val text = TrafficEstimate.describe(60, 1, priceViaRelay = true, metaViaRelay = false)
        assertTrue(text, text.contains("已超出 2 GB 免费额度"))
    }
}
