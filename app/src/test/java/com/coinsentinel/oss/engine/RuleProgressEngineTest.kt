package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「距触发」读数必须与判定同源。
 *
 * 纯格式化在 [RuleProgressTest] 里钉；这里验的是引擎这一层：
 * 窗口取值、历史不足的判定、量能基线，都要和真正判定时用的那套函数一致。
 */
class RuleProgressEngineTest {

    private val t0 = 1_700_000_000_000L

    private fun tick(price: Double, ts: Long, qv: Double = 0.0, change: Double = 0.0) =
        Ticker("BTCUSDT", price, change, 0.0, 0.0, qv, ts)

    private fun rule(
        type: RuleType,
        threshold: Double,
        windowSec: Int = 60,
        dir: Int = 1
    ) = AlertRule(
        id = "p1",
        symbol = "BTCUSDT",
        type = type,
        threshold = threshold,
        windowSec = windowSec,
        dir = dir
    )

    @Test
    fun `穿越的读数用当前价与阈值`() {
        val engine = RuleEngine()
        val r = rule(RuleType.CROSS, 76_000.0)
        engine.onTicker(tick(75_000.0, t0), listOf(r))
        val p = engine.progress(r, tick(75_000.0, t0))!!
        assertEquals("差 1.33%", p.text)
    }

    @Test
    fun `涨跌窗口历史不足时不显示读数`() {
        // 只有一个点，算不出 60 秒涨跌。这里必须返回 null，
        // 不能拿 0% 去和阈值比——那会显示「差 2.00%」，看起来像快到了
        val engine = RuleEngine()
        val r = rule(RuleType.CHANGE, 2.0, windowSec = 60)
        engine.onTicker(tick(100.0, t0), listOf(r))
        assertNull(engine.progress(r, tick(100.0, t0)))
    }

    @Test
    fun `涨跌读数与判定窗口同源`() {
        val engine = RuleEngine()
        val r = rule(RuleType.CHANGE, 2.0, windowSec = 60)
        engine.onTicker(tick(100.0, t0), listOf(r))
        engine.onTicker(tick(101.0, t0 + 60_000L), listOf(r))
        val p = engine.progress(r, tick(101.0, t0 + 60_000L))!!
        assertEquals("差 1.00%", p.text)
    }

    @Test
    fun `放量读数复用同一套基线倍数`() {
        val engine = RuleEngine()
        val r = rule(RuleType.VOLUME_SURGE, 3.0, windowSec = 10)
        // 前 100 秒每秒 100 USDT；最后 10 秒每秒 1000 USDT（10 倍）
        for (i in 0..110) {
            val qv = if (i <= 100) i * 100.0 else 10_000.0 + (i - 100) * 1_000.0
            engine.onTicker(tick(100.0, t0 + i * 1_000L, qv = qv), listOf(r))
        }
        val p = engine.progress(r, tick(100.0, t0 + 110_000L))!!
        assertEquals("已 10.0×", p.text)
    }

    @Test
    fun `停用的规则不产生读数`() {
        val engine = RuleEngine()
        val r = rule(RuleType.CROSS, 76_000.0).apply { enabled = false }
        engine.onTicker(tick(75_000.0, t0), listOf(r))
        assertNull(engine.progress(r, tick(75_000.0, t0)))
    }
}
