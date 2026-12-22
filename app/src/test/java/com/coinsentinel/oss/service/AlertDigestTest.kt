package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 远程推送聚合：单条原样、多条合并、同标题计数、超长截断、429 退避解析 */
class AlertDigestTest {

    private fun item(t: String, b: String = "现价 100") = AlertDigest.Item(t, b)

    @Test
    fun `空列表返回 null`() {
        assertNull(AlertDigest.merge(emptyList()))
    }

    @Test
    fun `只有一条时文案完全不变`() {
        val one = item("BTCUSDT 价格向上突破", "价格 ≥ 65000\n现价 65100")
        val merged = AlertDigest.merge(listOf(one))!!
        assertEquals(one.title, merged.first)
        assertEquals(one.body, merged.second)
    }

    @Test
    fun `多条合并成一条并带计数`() {
        val merged = AlertDigest.merge(
            listOf(
                item("BTCUSDT 突破"),
                item("ETHUSDT 跌破"),
                item("BTCUSDT 突破"),
                item("SOLUSDT 急涨")
            )
        )!!
        assertEquals("行情哨兵 · 4 条告警", merged.first)
        val body = merged.second
        assertTrue(body, body.contains("· BTCUSDT 突破（×2）"))
        assertTrue(body, body.contains("· ETHUSDT 跌破"))
        assertTrue(body, body.contains("· SOLUSDT 急涨"))
        // 同一标题只占一行
        assertEquals(1, Regex("BTCUSDT 突破").findAll(body).count())
    }

    @Test
    fun `超过上限时截断并提示剩余条数`() {
        val items = (1..12).map { item("SYM${it}USDT 触发") }
        val merged = AlertDigest.merge(items)!!
        val body = merged.second
        assertEquals("行情哨兵 · 12 条告警", merged.first)
        assertTrue(body, body.contains("…另有 4 条"))
        // 只列前 8 条
        assertTrue(body, body.contains("· SYM8USDT 触发"))
        assertTrue(body, !body.contains("· SYM9USDT 触发"))
    }

    @Test
    fun `正文带上最新一条的摘要`() {
        val merged = AlertDigest.merge(
            listOf(item("A 触发", "旧摘要"), item("B 触发", "现价 81,600"))
        )!!
        assertTrue(merged.second, merged.second.contains("最新：现价 81,600"))
    }

    @Test
    fun `没有摘要时不追加最新行`() {
        val merged = AlertDigest.merge(listOf(item("A", ""), item("B", "")))!!
        assertTrue(merged.second, !merged.second.contains("最新："))
    }

    @Test
    fun `解析 telegram 的 retry_after`() {
        val body = """{"ok":false,"error_code":429,"parameters":{"retry_after":12}}"""
        assertEquals(12L, AlertDigest.retryAfterSec(body))
    }

    @Test
    fun `retry_after 缺失或非法时按最小值`() {
        assertEquals(1L, AlertDigest.retryAfterSec(null))
        assertEquals(1L, AlertDigest.retryAfterSec(""))
        assertEquals(1L, AlertDigest.retryAfterSec("not json"))
        assertEquals(1L, AlertDigest.retryAfterSec("""{"ok":false}"""))
        assertEquals(1L, AlertDigest.retryAfterSec("""{"parameters":{"retry_after":0}}"""))
    }

    @Test
    fun `retry_after 超出上限时被夹紧`() {
        assertEquals(60L, AlertDigest.retryAfterSec("""{"parameters":{"retry_after":9999}}"""))
        assertEquals(1L, AlertDigest.retryAfterSec("""{"parameters":{"retry_after":-5}}"""))
    }
}
