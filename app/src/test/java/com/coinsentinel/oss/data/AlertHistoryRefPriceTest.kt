package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 大单回看基准价（v1.95）。
 *
 * 背景：大单的 `price` 存的是**挂单价**，不是现价。历史详情里的「回看」原来
 * 拿挂单价当基准算「+5/+30 分钟涨跌」——一堵挂在现价 5% 外的买单会显示成
 * 「触发后已跌 5%」，完全失真。修复：大单落库时额外存 `refPrice`（出现那一刻的现价），
 * 回看基准改用它；规则类告警的 `price` 本身就是现价，不受影响。
 */
class AlertHistoryRefPriceTest {

    @Test
    fun `大单回看基准用现价，不是挂单价`() {
        val wall = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "大额买单 73000",
            price = 73_000.0,          // 挂单价
            kind = AlertHistory.Kind.WALL,
            wallKey = "BTCUSDT|B|73000|1",
            refPrice = 80_000.0        // 出现那一刻的现价
        )
        assertEquals(80_000.0, wall.backtestBase(), 1e-9)
    }

    @Test
    fun `规则回看基准仍是触发价`() {
        val rule = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "价格穿越 80000",
            price = 80_000.0,          // 触发价 = 现价
            kind = AlertHistory.Kind.RULE
        )
        assertEquals(80_000.0, rule.backtestBase(), 1e-9)
    }

    @Test
    fun `升级前的旧大单没有 refPrice，退回挂单价兜底`() {
        val old = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "大额买单 73000",
            price = 73_000.0,
            kind = AlertHistory.Kind.WALL,
            wallKey = "BTCUSDT|B|73000|1"
            // refPrice = 0（旧记录）
        )
        assertEquals(73_000.0, old.backtestBase(), 1e-9)
    }

    @Test
    fun `refPrice 序列化往返不丢`() {
        val wall = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "大额买单 73000",
            price = 73_000.0,
            kind = AlertHistory.Kind.WALL,
            wallKey = "BTCUSDT|B|73000|1",
            refPrice = 80_000.0
        )
        val back = AlertHistory.Rec.fromJson(wall.toJson())
        assertEquals(80_000.0, back.refPrice, 1e-9)
        assertEquals(AlertHistory.Kind.WALL, back.kind)
        assertEquals("BTCUSDT|B|73000|1", back.wallKey)
    }

    @Test
    fun `refPrice 为 0 时不写进 JSON，旧客户端也能读`() {
        val rule = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "价格穿越",
            price = 80_000.0,
            kind = AlertHistory.Kind.RULE
        )
        val json = rule.toJson()
        assertEquals(false, json.has("refPrice"))
        assertEquals(0.0, AlertHistory.Rec.fromJson(json).refPrice, 1e-9)
    }
}
