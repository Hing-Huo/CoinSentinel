package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * IP 健康档案的行为测试。
 *
 * 背景：vision 域名间歇性丢包，但解析出的多个 IP 里总有能用的。
 * 坏 IP 必须沉底，否则 OkHttp 先连坏 IP，白等一个超时。
 */
class DohResolverIpHealthTest {

    /** 单例跨用例共享，必须先清干净，否则前一个用例的失败记录会污染后一个 */
    @Before
    fun setUp() = DohResolver.resetHealthForTest()

    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun `无失败记录时保持原顺序`() {
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"), ip("3.3.3.3"))
        val sorted = DohResolver.sortByHealth(list)
        assertEquals(list, sorted)
    }

    @Test
    fun `刚失败的IP沉底`() {
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"), ip("3.3.3.3"))
        DohResolver.onIpFail("1.1.1.1")
        val sorted = DohResolver.sortByHealth(list)
        // 坏 IP 排最后，好 IP 提前
        assertEquals("2.2.2.2", sorted[0].hostAddress)
        assertEquals("3.3.3.3", sorted[1].hostAddress)
        assertEquals("1.1.1.1", sorted[2].hostAddress)
    }

    @Test
    fun `成功一次立刻恢复正常排序`() {
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"))
        DohResolver.onIpFail("1.1.1.1")
        assertEquals("2.2.2.2", DohResolver.sortByHealth(list)[0].hostAddress)

        DohResolver.onIpSuccess("1.1.1.1")
        assertEquals("1.1.1.1", DohResolver.sortByHealth(list)[0].hostAddress)
    }

    @Test
    fun `失败记录过期后自动失效`() {
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"))
        DohResolver.onIpFail("1.1.1.1")
        // 120 秒窗口之后，视为恢复
        val later = System.currentTimeMillis() + 121_000L
        assertEquals("1.1.1.1", DohResolver.sortByHealth(list, later)[0].hostAddress)
    }

    @Test
    fun `失败越久的IP排在失败的IP里越靠前`() {
        val now = System.currentTimeMillis()
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"), ip("3.3.3.3"))
        // 1.1.1.1 刚失败，2.2.2.2 早就失败了
        DohResolver.onIpFail("2.2.2.2")
        Thread.sleep(10)
        DohResolver.onIpFail("1.1.1.1")

        val sorted = DohResolver.sortByHealth(list, now + 60_000)
        // 好 IP 永远第一
        assertEquals("3.3.3.3", sorted[0].hostAddress)
        // 坏 IP 之间，失败更久的排前面（给它翻身机会，避免永久冷宫）
        assertEquals("2.2.2.2", sorted[1].hostAddress)
        assertEquals("1.1.1.1", sorted[2].hostAddress)
    }

    @Test
    fun `null和空IP不会崩溃也不记录`() {
        DohResolver.onIpFail(null)
        DohResolver.onIpFail("")
        DohResolver.onIpSuccess(null)
        val list = listOf(ip("9.9.9.9"))
        assertEquals(1, DohResolver.sortByHealth(list).size)
    }

    @Test
    fun `不在列表里的IP失败不影响排序`() {
        DohResolver.onIpFail("8.8.8.8")
        val list = listOf(ip("1.1.1.1"), ip("2.2.2.2"))
        assertEquals(list, DohResolver.sortByHealth(list))
        assertTrue(DohResolver.sortByHealth(list).size == 2)
    }
}
