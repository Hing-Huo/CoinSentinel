package com.coinsentinel.oss.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行情源健康档案的行为测试。
 *
 * 覆盖的是「断网恢复后别在死源上白转」这个真实故障场景。
 */
class SourceHealthTest {

    @After
    fun tearDown() = SourceHealth.reset()

    private fun srcs(vararg names: String) = names.map { MarketSource(it, { "" }, { _, _ -> null }) }

    @Test
    fun `连续失败达到阈值才拉黑`() {
        val now = 1_000_000L
        assertFalse(SourceHealth.onFailure("OKX", now)) // 第 1 次：还不拉黑
        assertFalse(SourceHealth.isBlocked("OKX", now))
        assertTrue(SourceHealth.onFailure("OKX", now))  // 第 2 次：拉黑
        assertTrue(SourceHealth.isBlocked("OKX", now))
    }

    @Test
    fun `拉黑时长随反复失败递增且封顶`() {
        val t0 = 0L
        SourceHealth.onFailure("A", t0)
        SourceHealth.onFailure("A", t0)
        val first = SourceHealth.remainingMs("A", t0)
        assertEquals(60_000L, first)

        // 解封后再失败两次，拉黑时长翻倍
        val t1 = t0 + first + 1
        assertFalse(SourceHealth.isBlocked("A", t1))
        SourceHealth.onFailure("A", t1)
        SourceHealth.onFailure("A", t1)
        assertEquals(120_000L, SourceHealth.remainingMs("A", t1))

        // 反复失败直到封顶 15 分钟
        var t = t1
        repeat(10) {
            t += SourceHealth.remainingMs("A", t) + 1
            SourceHealth.onFailure("A", t)
            SourceHealth.onFailure("A", t)
        }
        assertEquals(900_000L, SourceHealth.remainingMs("A", t))
    }

    @Test
    fun `成功一次立刻解除拉黑`() {
        val now = 0L
        SourceHealth.onFailure("B", now)
        SourceHealth.onFailure("B", now)
        assertTrue(SourceHealth.isBlocked("B", now))

        SourceHealth.onSuccess("B")
        assertFalse(SourceHealth.isBlocked("B", now))
        assertEquals(0, SourceHealth.failCountOf("B"))
    }

    @Test
    fun `pick 跳过被拉黑的源`() {
        val s = srcs("Binance", "Gate.io", "OKX", "KuCoin", "MEXC")
        val now = 0L

        // 全都健康时，从 preferred 开始取第一个
        assertEquals(0, SourceHealth.pick(s, 0, now))
        assertEquals(2, SourceHealth.pick(s, 2, now))

        // 拉黑 OKX(2) 和 KuCoin(3) 后，从 0 开始仍是 0；从 2 开始会跳过它们落到 MEXC
        SourceHealth.onFailure("OKX", now); SourceHealth.onFailure("OKX", now)
        SourceHealth.onFailure("KuCoin", now); SourceHealth.onFailure("KuCoin", now)

        assertEquals(0, SourceHealth.pick(s, 0, now))
        assertEquals(4, SourceHealth.pick(s, 2, now))
        assertEquals(3, SourceHealth.availableCount(s, now))
    }

    @Test
    fun `全部被拉黑时返回最早解封的那个而不是停摆`() {
        val s = srcs("A", "B")
        val now = 0L
        SourceHealth.onFailure("A", now); SourceHealth.onFailure("A", now)
        // B 稍晚才失败，所以 A 更早解封
        SourceHealth.onFailure("B", now + 500); SourceHealth.onFailure("B", now + 500)

        assertEquals(0, SourceHealth.availableCount(s, now))
        // 不能返回 -1 或让轮询空转，挑最早解封的 A
        assertEquals(0, SourceHealth.pick(s, 0, now))
    }

    @Test
    fun `拉黑到期后自动恢复可用`() {
        val s = srcs("A", "B")
        val now = 0L
        SourceHealth.onFailure("A", now); SourceHealth.onFailure("A", now)
        // A 被拉黑，从 0 开始会跳到 B
        assertEquals(1, SourceHealth.pick(s, 0, now))
        assertEquals(1, SourceHealth.availableCount(s, now))

        val later = SourceHealth.remainingMs("A", now) + 1
        assertFalse(SourceHealth.isBlocked("A", later))
        // A 解封后重新成为第一优先
        assertEquals(0, SourceHealth.pick(s, 0, later))
        assertEquals(2, SourceHealth.availableCount(s, later))
    }

    @Test
    fun `空列表不崩溃`() {
        assertEquals(0, SourceHealth.pick(emptyList(), 0))
        assertEquals(0, SourceHealth.availableCount(emptyList()))
    }

    @Test
    fun `未拉黑的源剩余等待为 0`() {
        assertEquals(0L, SourceHealth.remainingMs("从未失败过的源", 12345L))
    }

    @Test
    fun `首选源拉黑时长被单独封顶`() {
        val t0 = 0L
        SourceHealth.onFailure("Binance", t0, maxMs = 60_000L)
        SourceHealth.onFailure("Binance", t0, maxMs = 60_000L)
        assertEquals(60_000L, SourceHealth.remainingMs("Binance", t0))

        // 第二次拉黑：普通源会翻倍到 120 秒，首选源必须仍封在 60 秒，
        // 否则一次抖动就要在备用源上待两分钟以上
        val t1 = t0 + 60_001L
        SourceHealth.onFailure("Binance", t1, maxMs = 60_000L)
        SourceHealth.onFailure("Binance", t1, maxMs = 60_000L)
        assertEquals(60_000L, SourceHealth.remainingMs("Binance", t1))
    }
}
