package com.coinsentinel.oss.engine

import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 手动探针：打印内置 3 小时数据上的逐笔成交，供 `tools/bt1s/test_parity.py` 做跨实现对比。
 *
 * 默认 @Ignore：它只负责打印、不做断言，放进攻防性单测没有意义；
 * 改了 SecondBacktest 的撮合逻辑后，手动跑一次再把输出喂给 Python 侧比对即可。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecondParityProbeTest {

    @Ignore("手动运行的跨实现对比探针")
    @Test
    fun `打印逐笔成交`() {
        val text = RuntimeEnvironment.getApplication().assets
            .open("second_btc_1s.json").bufferedReader().use { it.readText() }
        val s = SecondData.parse(text, "BTCUSDT", "内置")
        val p = SecondBacktest.Params(
            windowSec = 60, triggerPct = 0.005, mode = SecondBacktest.Mode.REVERSAL,
            exitMode = SecondBacktest.ExitMode.FIXED
        )
        val r = SecondBacktest.run(s.bars, p)
        println("TRADE header entryTs,exitTs,side,entryPx,exitPx,pnl,reason")
        for (t in r.trades) {
            println("TRADE ${t.entryTs},${t.exitTs},${t.side},${t.entryPx},${t.exitPx},${t.pnl},${t.reason}")
        }
        val st = r.stats
        println("STATS trades=${st.trades} net=${st.netPnl} signals=${st.signals} blocked=${st.blocked} mdd=${st.maxDrawdownPct}")
    }
}