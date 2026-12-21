package com.coinsentinel.oss.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 内置 1 秒数据集的落地校验。
 *
 * 为什么要有这一层：`SecondDataTest` / `SecondBacktestTest` 用的是手造的小样本，
 * 只能证明「规则对」，证明不了「打包进 APK 的那份数据还对」。数据集由
 * `btc-news-annotator` 的原始币安 1 秒 K 线裁成六列紧凑格式，一旦生成脚本改了
 * 列序、时间戳单位或数值精度，手造用例全绿而线上回测直接空跑。
 *
 * 这里同时钉住三件事：行数、时间跨度无缺口、真实数据能跑出成交。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecondDataAssetTest {

    private fun asset(name: String): String =
        RuntimeEnvironment.getApplication().assets.open(name).bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }

    @Test
    fun `内置 BTC 一秒数据集完整且无缺口`() {
        val s = SecondData.parse(asset("second_btc_1s.json"), "BTCUSDT", "内置 BTC 1s")
        assertEquals(10801, s.bars.size)
        assertEquals(0, s.dropped)
        assertEquals(0, s.duplicates)
        assertEquals("BTCUSDT", s.symbol)

        // 起始 2026-11-23 13:30:00 UTC（与 btc-news-annotator 的演示区间一致）
        assertEquals(1_795_440_600_000L, s.bars.first().t)
        assertEquals(10_800, ((s.bars.last().t - s.bars.first().t) / 1000L).toInt())
        var maxGap = 0L
        for (i in 1 until s.bars.size) {
            val d = (s.bars[i].t - s.bars[i - 1].t) / 1000L
            if (d > maxGap) maxGap = d
        }
        assertEquals("1 秒数据每秒一根，不该有缺口", 1L, maxGap)

        // 价格量级：这一段是 61k→62k 的行情，不是被缩放过的数字
        assertEquals(61336.32, s.bars.first().close, 0.01)
        assertEquals(62735.07, s.bars.last().close, 0.01)
    }

    @Test
    fun `内置 ETH 一秒数据集可解析`() {
        val s = SecondData.parse(asset("second_eth_1s.json"), "ETHUSDT", "内置 ETH 1s")
        assertEquals(4200, s.bars.size)
        assertEquals(0, s.dropped)
        assertEquals(1_795_440_600_000L, s.bars.first().t)
        assertTrue(s.bars.first().close in 1700.0..1750.0)
    }

    @Test
    fun `真实数据能跑出成交且权益序列与样本等长`() {
        val s = SecondData.parse(asset("second_btc_1s.json"), "BTCUSDT", "内置 BTC 1s")
        val p = SecondBacktest.Params(
            windowSec = 60,
            triggerPct = 0.005,
            mode = SecondBacktest.Mode.REVERSAL,
            exitMode = SecondBacktest.ExitMode.FIXED,
            stopLossPct = 0.01,
            takeProfitPct = 0.02,
            maxHoldingSec = 900,
            cooldownSec = 600,
            leverage = 5.0
        )
        val r = SecondBacktest.run(s.bars, p)
        assertEquals(s.bars.size, r.equity.size)
        assertEquals(s.bars.size, r.stats.bars)
        assertTrue("3 小时数据在 0.5% 阈值下应当有成交，实际 ${r.stats.trades}", r.stats.trades >= 1)
        assertEquals(r.trades.size, r.stats.trades)
        // 每一笔都必须落在样本区间内，且平仓时间不早于开仓
        for (t in r.trades) {
            assertTrue(t.entryTs >= s.bars.first().t && t.exitTs <= s.bars.last().t)
            assertTrue(t.exitTs >= t.entryTs)
        }
        // 权益曲线的最后一点 = 初始资金 + 净盈亏（无未平仓时）
        if (!r.stats.forceClosed) {
            assertEquals(p.initialBalance + r.stats.netPnl, r.equity.last(), 1e-6)
        }
    }
}