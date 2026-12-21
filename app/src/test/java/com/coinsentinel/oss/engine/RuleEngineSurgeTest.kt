package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 放量异动与瞬时插针。
 *
 * 这两个条件是为 2026-10-24 22:15 那次行情补的：BTC 五分钟放量约 50 倍，
 * 价格只跌 0.75%，而当时所有规则都只看价格百分比，一条都触发不了。
 */
class RuleEngineSurgeTest {

    private val engine = RuleEngine()
    private val base = 1_700_000_000_000L

    private fun rule(
        type: RuleType,
        threshold: Double,
        windowSec: Int,
        cooldownSec: Int = 300
    ) = AlertRule(
        id = "r-" + type.name,
        symbol = "BTCUSDT",
        type = type,
        threshold = threshold,
        windowSec = windowSec,
        cooldownSec = cooldownSec,
        armed = true
    )

    private fun tick(price: Double, atSec: Int, qv: Double = 0.0) =
        Ticker("BTCUSDT", price, 0.0, 0.0, 0.0, qv, base + atSec * 1000L)

    @Test
    fun `成交额放大到平时三倍以上时触发`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        var fired = false
        var sec = 0
        // 0–300 秒每秒 1000 USDT，300 秒后每秒 5000 USDT
        // （用真实量级：1 USDT/秒 ≈ 8.6 万/天，属于"几乎没成交"，比值没有意义）
        while (sec <= 400) {
            val qv = if (sec <= 300) sec * 1000.0 else 300_000.0 + (sec - 300) * 5000.0
            val res = engine.onTicker(tick(100.0, sec, qv), listOf(r), 10)
            if (res.isNotEmpty()) fired = true
            sec += 10
        }
        assertTrue("60 秒窗口内成交额约为平时 3 倍，应触发", fired)
    }

    @Test
    fun `成交额平稳时不触发`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        var fired = false
        var sec = 0
        while (sec <= 400) {
            val res = engine.onTicker(tick(100.0, sec, sec * 1.0), listOf(r), 10)
            if (res.isNotEmpty()) fired = true
            sec += 10
        }
        assertFalse("成交额平稳，不应触发", fired)
    }

    @Test
    fun `历史不足时放量规则不误报`() {
        val r = rule(RuleType.VOLUME_SURGE, 2.0, 60)
        // 刚启动只有两个点，24h 累计成交额可能从 0 跳到真实值——这种跳变不是放量
        assertTrue(engine.onTicker(tick(100.0, 0, 0.0), listOf(r), 10).isEmpty())
        assertTrue(engine.onTicker(tick(100.0, 10, 9_999_999.0), listOf(r), 10).isEmpty())
    }

    @Test
    fun `窗口内振幅达到阈值时触发插针`() {
        val r = rule(RuleType.WICK_SPIKE, 0.5, 60)
        var fired = false
        listOf(100.0, 100.0, 99.2, 99.9, 100.0).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, i * 10), listOf(r), 10).isNotEmpty()) fired = true
        }
        assertTrue("振幅 0.8% 应触发 0.5% 的插针规则", fired)
    }

    @Test
    fun `振幅不到阈值时不触发`() {
        val r = rule(RuleType.WICK_SPIKE, 0.5, 60)
        var fired = false
        listOf(100.0, 100.1, 100.05, 100.08).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, i * 10), listOf(r), 10).isNotEmpty()) fired = true
        }
        assertFalse("振幅只有 0.1%，不应触发", fired)
    }

    /**
     * 振幅规则不分方向：向下的插针也报。
     *
     * 注意这里**不**断言「急跌规则不该报」——插针的那一瞬间价格确实跌了 0.8%，
     * 急跌规则报出来是对的。两者的真正区别是振幅不看首尾方向，
     * 所以一条振幅规则就能同时覆盖上下两个方向，不用各配一条急涨/急跌。
     */
    @Test
    fun `向下的插针按振幅报出`() {
        val r = rule(RuleType.WICK_SPIKE, 0.5, 60)
        var fired = false
        listOf(100.0, 99.2, 100.0).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, i * 10), listOf(r), 10).isNotEmpty()) fired = true
        }
        assertTrue("中间插到 99.2，振幅 0.8%，应触发", fired)
    }

    @Test
    fun `向上的插针用同一条振幅规则也能报`() {
        val r = rule(RuleType.WICK_SPIKE, 0.5, 60)
        var fired = false
        listOf(100.0, 100.8, 100.0).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, i * 10), listOf(r), 10).isNotEmpty()) fired = true
        }
        assertTrue("冲高回落同样算插针，不需要另配一条急涨规则", fired)
    }

    @Test
    fun `放量规则只统计自己的币种`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        var sec = 0
        while (sec <= 400) {
            val qv = if (sec <= 300) sec * 1.0 else 300.0 + (sec - 300) * 5.0
            // 另一个币种同样放量，但不该触发 BTCUSDT 的规则
            val t = Ticker("ETHUSDT", 100.0, 0.0, 0.0, 0.0, qv, base + sec * 1000L)
            assertTrue(engine.onTicker(t, listOf(r), 10).isEmpty())
            sec += 10
        }
    }

    /**
     * 回归用例：时间戳回退的行情不能进入历史队列。
     *
     * 队列的入队原来只判「同一时刻重复」，不判单调性。REST 与 WS 双通道并存时，
     * 晚到的数据可能带着更早的 ts 插到队尾，而 `volumeSurgeRatio` 恰恰把
     * `q.last().qv` 当作「现在」——于是一条回退的旧行情会被当成最新成交额，
     * 直接伪造出一次放量。
     */
    @Test
    fun `回退的行情不会伪造放量`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        // 成交额平缓增长：每秒 1
        var sec = 0
        while (sec <= 120) {
            engine.onTicker(tick(100.0, sec, sec * 1.0), listOf(r), 10)
            sec += 10
        }
        // 一条时间戳回退（110 < 120）、成交额离谱的行情
        engine.onTicker(tick(100.0, 110, 9_999_999.0), listOf(r), 10)
        // 再推一条正常行情：如果上一条被插进队列，q.last().qv 会变成 999 万，
        // 这一次会被判成「放量约 9 万倍」
        val res = engine.onTicker(tick(100.0, 130, 130.0), listOf(r), 10)
        assertTrue("回退的行情伪造出了放量", res.isEmpty())
    }

    /**
     * 回归：事件型规则（放量/插针）**没有 armed 语义**，只靠冷却限流。
     *
     * v2.3.21 把六种规则收进统一分发时，引擎给所有类型都加了 `r.armed` 前置条件。
     * `mark()` 会把 armed 置 false，而放量/插针没有「回落到阈值另一侧」这个概念，
     * 没有任何分支会把它置回 true —— 结果就是**触发一次之后永久哑火**。
     * 缓存里 24 条预载规则有 16 条是这两种类型，等于大部分提醒都只工作一次。
     */
    @Test
    fun `插针触发后冷却到期还能再次触发`() {
        val r = rule(RuleType.WICK_SPIKE, 0.5, 60)
        var hits = 0
        listOf(100.0, 99.2, 100.0).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, i * 10), listOf(r), 10).isNotEmpty()) hits++
        }
        assertEquals("第一根插针应触发", 1, hits)
        assertTrue("事件型规则推送后不该被置成未装填", r.armed)

        // 冷却到点（这里没有真实等待，直接把上次触发时间清零）
        r.lastFireAt = 0L
        listOf(100.0, 99.1, 100.0).forEachIndexed { i, p ->
            if (engine.onTicker(tick(p, 40 + i * 10), listOf(r), 10).isNotEmpty()) hits++
        }
        assertEquals("第二次插针必须还能报出来", 2, hits)
    }

    @Test
    fun `放量触发后 armed 保持装填状态`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        var sec = 0
        while (sec <= 400) {
            val qv = if (sec <= 300) sec * 1000.0 else 300_000.0 + (sec - 300) * 5000.0
            engine.onTicker(tick(100.0, sec, qv), listOf(r), 10)
            sec += 10
        }
        assertTrue("放量规则不参与 armed，不能停在未装填状态", r.armed)
    }

    @Test
    fun `成交额出现 NaN 时放量倍数仍是有限值`() {
        val r = rule(RuleType.VOLUME_SURGE, 3.0, 60)
        var sec = 0
        while (sec <= 120) {
            engine.onTicker(tick(100.0, sec, sec * 1000.0), listOf(r), 10)
            sec += 10
        }
        engine.onTicker(tick(100.0, 130, Double.NaN), listOf(r), 10)
        val ratio = engine.volumeSurgeRatio("BTCUSDT", 60, base + 130_000L)
        assertTrue("NaN 会让 `ratio < 阈值` 恒为 false，从而每拍都误报", ratio.isFinite())
    }

    @Test
    fun `NaN 价格不入历史，也不污染后续窗口`() {
        val r = rule(RuleType.CHANGE, 1.0, 60)
        val bad = Ticker("BTCUSDT", Double.NaN, 0.0, 0.0, 0.0, 0.0, base)
        assertTrue("非有限价格这一拍不判", engine.onTicker(bad, listOf(r), 10).isEmpty())

        engine.onTicker(tick(100.0, 10), listOf(r), 10)
        val fired = engine.onTicker(tick(102.0, 20), listOf(r), 10)
        assertTrue("NaN 若进了队列，涨跌幅会算成 NaN，这条永远不响", fired.isNotEmpty())
    }
}
