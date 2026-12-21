package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.LinkCond
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.service.TickerBus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 规则引擎新增能力：重复提醒、生效时段、联动条件，以及报警上下文用到的
 * 动量/量能读数。
 */
class RuleEngineExtrasTest {

    private val engine = RuleEngine()
    private var ts = 1_700_000_000_000L

    @Before
    fun setUp() {
        TickerBus.prices.clear()
        ts = 1_700_000_000_000L
    }

    @After
    fun tearDown() {
        TickerBus.prices.clear()
    }

    private fun tick(
        price: Double,
        symbol: String = "BTCUSDT",
        change: Double = 0.0,
        high: Double = 0.0,
        low: Double = 0.0,
        qv: Double = 0.0,
        at: Long = ts
    ) = Ticker(symbol, price, change, high, low, qv, at)

    private fun rule(
        type: RuleType = RuleType.CROSS,
        threshold: Double = 100.0,
        repeatMin: Int = 0,
        from: Int = 0,
        to: Int = 0,
        linkSymbol: String = "",
        linkCond: LinkCond = LinkCond.NONE,
        linkValue: Double = 0.0
    ) = AlertRule(
        id = "r1", symbol = "BTCUSDT", type = type, threshold = threshold,
        repeatMin = repeatMin, activeFromHour = from, activeToHour = to,
        linkSymbol = linkSymbol, linkCond = linkCond, linkValue = linkValue
    )

    @Test
    fun `默认只在穿越时提醒一次`() {
        val r = rule()
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
        // 还在阈值上方，且没有设置重复
        assertTrue(engine.onTicker(tick(102.0, at = ts + 1_000), listOf(r), 10).isEmpty())
    }

    @Test
    fun `冷却期内价格回退仍会重新装填`() {
        // 回归用例：旧实现在冷却期直接 continue，跳过了 armed 的重新装填，
        // 导致「冷却期内回退、冷却结束后再上穿」被永久吞掉。
        val r = rule()
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())   // 触发，armed=false
        assertTrue(engine.onTicker(tick(99.0, at = ts + 1_000), listOf(r), 10).isEmpty())
        // 冷却期（180s）内价格回退到阈值下方，应当重新装填
        assertTrue("价格回退后应重新装填", r.armed)
        // 冷却期结束后再次上穿，必须能报出来
        r.lastFireAt = System.currentTimeMillis() - 200_000L
        assertTrue(engine.onTicker(tick(101.0, at = ts + 2_000), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `冷却期内重新上穿不会立刻重复触发`() {
        val r = rule()
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
        assertTrue(engine.onTicker(tick(99.0, at = ts + 1_000), listOf(r), 10).isEmpty())
        // 刚触发过，冷却没结束，即使重新装填了也不能马上再报
        assertTrue(engine.onTicker(tick(101.0, at = ts + 2_000), listOf(r), 10).isEmpty())
    }

    @Test
    fun `时钟回拨不会让规则永久哑火`() {
        val r = rule()
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
        // 模拟系统时间被往回拨了 10 分钟：lastFireAt 落在"未来"
        r.lastFireAt = System.currentTimeMillis() + 600_000L
        assertTrue(engine.onTicker(tick(99.0, at = ts + 1_000), listOf(r), 10).isEmpty())
        assertTrue(engine.onTicker(tick(101.0, at = ts + 2_000), listOf(r), 10).isNotEmpty())
    }


    @Test
    fun `设置了重复提醒后价格不回落也会再报`() {
        val r = rule(repeatMin = 1)
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
        // 30 秒后仍在上方，未到 1 分钟间隔
        assertTrue(engine.onTicker(tick(102.0, at = ts + 30_000), listOf(r), 10).isEmpty())
        // 手动把上次触发时间往前挪 61 秒，模拟到点
        r.lastFireAt = System.currentTimeMillis() - 61_000L
        assertTrue(engine.onTicker(tick(102.0, at = ts + 61_000), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `不在生效时段内不触发`() {
        val r = rule(from = 9, to = 18)
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 3).isEmpty())
        // 也不应该消耗 armed
        assertTrue(r.armed)
        assertTrue(engine.onTicker(tick(101.0, at = ts + 1_000), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `联动币满足条件才触发`() {
        val r = rule(
            linkSymbol = "ETHUSDT", linkCond = LinkCond.CHANGE_UP, linkValue = 2.0
        )

        // 联动币的 ticker 必须是"新鲜的"，否则会被新鲜度检查当成无数据而放行
        val now = System.currentTimeMillis()
        TickerBus.prices["ETHUSDT"] = tick(2000.0, symbol = "ETHUSDT", change = 1.0, at = now)
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isEmpty())

        TickerBus.prices["ETHUSDT"] = tick(2000.0, symbol = "ETHUSDT", change = 3.0, at = now)
        assertTrue(engine.onTicker(tick(101.0, at = ts + 1_000), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `联动币行情太旧时放行而不是拦死`() {
        val r = rule(linkSymbol = "ETHUSDT", linkCond = LinkCond.CHANGE_UP, linkValue = 99.0)
        // 10 分钟前的旧行情：条件显然不满足，但数据已过期，不能拿它拦住主报警
        TickerBus.prices["ETHUSDT"] = tick(2000.0, symbol = "ETHUSDT", change = 0.0,
            at = System.currentTimeMillis() - 10 * 60_000L)
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `联动币没有行情时放行`() {
        val r = rule(linkSymbol = "SOLUSDT", linkCond = LinkCond.PRICE_ABOVE, linkValue = 999.0)
        // 没收到 SOL 的行情 → 不拦报警（漏报比多报更糟）
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `价格类联动条件`() {
        val r = rule(linkSymbol = "ETHUSDT", linkCond = LinkCond.PRICE_BELOW, linkValue = 2000.0)
        TickerBus.prices["ETHUSDT"] = tick(2100.0, symbol = "ETHUSDT", at = System.currentTimeMillis())
        assertTrue(engine.onTicker(tick(101.0), listOf(r), 10).isEmpty())

        TickerBus.prices["ETHUSDT"] = tick(1950.0, symbol = "ETHUSDT", at = System.currentTimeMillis())
        assertTrue(engine.onTicker(tick(101.0, at = ts + 1_000), listOf(r), 10).isNotEmpty())
    }

    @Test
    fun `量能倍数按区间成交额差分计算`() {
        val symbol = "BTCUSDT"
        val start = 1_700_000_000_000L
        // 前 25 分钟匀速：每分钟 60；最后 5 分钟翻倍：每分钟 120
        var qv = 0.0
        engine.onTicker(tick(100.0, qv = qv, at = start), emptyList(), 10)
        for (i in 1..30) {
            val t = start + i * 60_000L
            qv = if (i <= 25) i * 60.0 else 1500.0 + (i - 25) * 120.0
            engine.onTicker(tick(100.0, qv = qv, at = t), emptyList(), 10)
        }
        val ratio = engine.volumeRatio(symbol, windowSec = 300, baseSec = 1800)
        // 前 25 分钟共 1500，均摊到每 5 分钟 = 300；最后 5 分钟 600 → 2 倍
        assertEquals(2.0, ratio, 0.02)
    }

    @Test
    fun `历史不足时量能返回 0 而不是假数据`() {
        engine.onTicker(tick(100.0, qv = 10.0), emptyList(), 10)
        engine.onTicker(tick(100.0, qv = 20.0, at = ts + 1_000), emptyList(), 10)
        assertEquals(0.0, engine.volumeRatio("BTCUSDT"), 1e-9)
    }

    @Test
    fun `窗口涨跌幅的可直接用于报警上下文`() {
        val start = 1_700_000_000_000L
        engine.onTicker(tick(100.0, at = start), emptyList(), 10)
        engine.onTicker(tick(105.0, at = start + 300_000L), emptyList(), 10)
        // 查询时刻 +400s，窗口 300s → 只看 +100s 之后的数据，最早一条是 105
        val pct = engine.changePctOver("BTCUSDT", 300, 110.0, start + 400_000L)
        assertEquals((110.0 - 105.0) / 105.0 * 100.0, pct, 1e-9)
    }

    @Test
    fun `窗口涨跌幅历史不足返回 NaN`() {
        engine.onTicker(tick(100.0), emptyList(), 10)
        assertTrue(engine.changePctOver("BTCUSDT", 300, 101.0, ts).isNaN())
    }
}
