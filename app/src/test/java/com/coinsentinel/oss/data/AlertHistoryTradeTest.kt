package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 成交大单（[AlertHistory.Kind.TRADE]）在告警历史里的配额、标签与序列化（v2.12.0）。
 *
 * 成交大单比挂单更容易刷屏，必须有独立配额，否则一次行情爆发就能把规则记录挤光。
 */
class AlertHistoryTradeTest {

    private var seq = 0L

    private fun rec(kind: AlertHistory.Kind) = AlertHistory.Rec(
        at = 1_700_000_000_000L + seq++,
        symbol = "BTCUSDT",
        title = "${kind.label}$seq",
        price = 65_000.0,
        kind = kind
    )

    @Test
    fun `大单成交标签与挂单分开命名`() {
        assertEquals("挂单", AlertHistory.Kind.WALL.label)
        assertEquals("大单成交", AlertHistory.Kind.TRADE.label)
        assertNotEquals(AlertHistory.Kind.WALL.label, AlertHistory.Kind.TRADE.label)
    }

    @Test
    fun `大单成交刷屏受独立配额约束_规则记录留存`() {
        val list = ArrayList<AlertHistory.Rec>()
        // 200 条规则（较旧）+ 100 条成交大单（较新）
        repeat(200) { list.add(rec(AlertHistory.Kind.RULE)) }
        repeat(100) { list.add(0, rec(AlertHistory.Kind.TRADE)) }

        AlertHistory.trim(list)

        val rules = list.count { it.kind == AlertHistory.Kind.RULE }
        val trades = list.count { it.kind == AlertHistory.Kind.TRADE }
        assertEquals("规则记录不该被成交大单挤掉", 200, rules)
        assertEquals("成交大单裁到独立配额", AlertHistory.MAX_TRADE, trades)
        assertTrue(list.size <= AlertHistory.MAX)
    }

    @Test
    fun `纯成交大单刷屏只削到自己的配额`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(250) { list.add(0, rec(AlertHistory.Kind.TRADE)) }
        AlertHistory.trim(list)
        assertEquals(AlertHistory.MAX_TRADE, list.size)
        // 保留的是较新的那些（队头 at 更大）
        assertTrue(list.first().at > list.last().at)
    }

    @Test
    fun `挂单与成交大单同时超配时各自削到配额`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(50) { list.add(rec(AlertHistory.Kind.RULE)) }
        repeat(230) { list.add(0, rec(AlertHistory.Kind.WALL)) }
        repeat(120) { list.add(0, rec(AlertHistory.Kind.TRADE)) }

        AlertHistory.trim(list)

        assertEquals(AlertHistory.MAX_WALL, list.count { it.kind == AlertHistory.Kind.WALL })
        assertEquals(AlertHistory.MAX_TRADE, list.count { it.kind == AlertHistory.Kind.TRADE })
        // 两类都削够后总量 330 > 300，第二轮才从最旧的其他记录里继续削
        assertTrue(list.size <= AlertHistory.MAX)
        assertTrue("规则记录应尽量保留", list.count { it.kind == AlertHistory.Kind.RULE } >= 50 - 30)
    }

    @Test
    fun `成交大单记录序列化往返保留类型与上下文`() {
        val r = AlertHistory.Rec(
            at = 1_800_000_000_000L,
            symbol = "BTCUSDT",
            title = "BTCUSDT · 合约 · 单笔主动买 130.0 万 USDT",
            price = 65_000.0,
            kind = AlertHistory.Kind.TRADE,
            detail = "主动买 130.0 万 USDT @ 65,000",
            note = "成交额 1,300,000 USDT（主动买）",
            refPrice = 65_000.0,
            verifyMeta = "{\"type\":\"BIGTRADE\",\"side\":\"B\"}"
        )
        val back = AlertHistory.Rec.fromJson(r.toJson())
        assertEquals(AlertHistory.Kind.TRADE, back.kind)
        assertEquals(r.title, back.title)
        assertEquals(r.detail, back.detail)
        assertEquals(r.note, back.note)
        assertEquals(r.verifyMeta, back.verifyMeta)
        assertEquals(65_000.0, back.refPrice, 0.0)
        // 成交大单不是挂单：不应显示挂单状态行
        assertEquals("", back.wallStateText())
        // 回看基准：成交价本身就是当时市场价
        assertEquals(65_000.0, back.backtestBase(), 0.0)
    }
}
