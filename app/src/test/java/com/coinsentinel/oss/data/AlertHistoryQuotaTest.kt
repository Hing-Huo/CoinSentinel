package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警历史的类型配额（v1.94）。
 *
 * 背景：上限 300 条原本是给大单扩容的（原先 50 条，大单一天就刷满）。
 * 扩容后规则告警反而被挤掉了 —— 大单一天几十上百条，规则一天可能只有几条，
 * 用户想回看「这条规则上次什么时候响的」翻不到。
 *
 * 现在大单单独限 200 条，剩下 100 条留给规则 / 持仓量 / 系统。
 */
class AlertHistoryQuotaTest {

    private var seq = 0L

    private fun rec(kind: AlertHistory.Kind) = AlertHistory.Rec(
        at = 1_700_000_000_000L + seq++,       // 时间递增，list 头是最新
        symbol = "BTCUSDT",
        title = "${kind.label}$seq",
        price = 80_000.0,
        kind = kind
    )

    @Test
    fun `纯大单刷屏也受大单配额约束`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(400) { list.add(0, rec(AlertHistory.Kind.WALL)) }
        AlertHistory.trim(list)
        // 全是同类型时，先削到配额（200），配额已经满足就不会再动总量上限
        assertEquals(AlertHistory.MAX_WALL, list.size)
    }

    @Test
    fun `大单刷屏时规则记录必须留存`() {
        val list = ArrayList<AlertHistory.Rec>()
        // 模拟：50 条规则记录（较旧）+ 300 条大单（较新）
        repeat(50) { list.add(rec(AlertHistory.Kind.RULE)) }
        repeat(300) { list.add(0, rec(AlertHistory.Kind.WALL)) }

        AlertHistory.trim(list)

        val rules = list.count { it.kind == AlertHistory.Kind.RULE }
        val walls = list.count { it.kind == AlertHistory.Kind.WALL }
        assertEquals("规则记录不该被大单挤掉", 50, rules)
        assertEquals("大单裁到配额上限", AlertHistory.MAX_WALL, walls)
        // 不需要填满 300：削够就不再多删，留着空位给后续记录
        assertTrue("总量不得超过上限", list.size <= AlertHistory.MAX)
    }

    @Test
    fun `大单超配时淘汰最旧的 新的保留`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(250) { list.add(0, rec(AlertHistory.Kind.WALL)) }
        AlertHistory.trim(list)

        assertEquals(AlertHistory.MAX_WALL, list.size)
        // 队头是最新加的（at 最大），队尾是较早的
        assertTrue(
            "队头（最新）应比队尾（最旧）更新",
            list.first().at > list.last().at
        )
    }

    @Test
    fun `大量规则记录不受大单配额影响`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(350) { list.add(0, rec(AlertHistory.Kind.RULE)) }
        AlertHistory.trim(list)
        assertEquals("没有大单时，规则可以占满全部容量", AlertHistory.MAX, list.size)
        assertTrue(list.all { it.kind == AlertHistory.Kind.RULE })
    }

    @Test
    fun `混合类型只裁大单 其他类型原样保留`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(30) { list.add(rec(AlertHistory.Kind.SYSTEM)) }
        repeat(30) { list.add(rec(AlertHistory.Kind.OI)) }
        repeat(280) { list.add(0, rec(AlertHistory.Kind.WALL)) }

        AlertHistory.trim(list)

        assertEquals(30, list.count { it.kind == AlertHistory.Kind.SYSTEM })
        assertEquals(30, list.count { it.kind == AlertHistory.Kind.OI })
        assertTrue(list.count { it.kind == AlertHistory.Kind.WALL } <= AlertHistory.MAX_WALL)
        assertTrue(list.size <= AlertHistory.MAX)
    }
}
