package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * 种子 IP 与地址过滤的行为测试。
 *
 * 背景：币安主域名在国内被 DNS 投毒（返回 Facebook 段）和 SNI 阻断，
 * 唯一能稳定连上的只有 data-api / data-stream.binance.vision。
 * 一旦这两个域名也被投毒，App 必须还有确定的 IP 可以直连。
 */
class DohResolverSeedTest {

    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun `vision 域名内置了种子 IP`() {
        val api = DohResolver.seedsOf("data-api.binance.vision")
        val stream = DohResolver.seedsOf("data-stream.binance.vision")

        assertTrue("data-api 至少要有 3 个种子", api.size >= 3)
        assertTrue("data-stream 至少要有 3 个种子", stream.size >= 3)
        // 种子必须是 IPv4 字面量，不能含域名（否则等于又走一遍 DNS）
        assertTrue(api.all { it.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) })
    }

    @Test
    fun `主站域名没有种子`() {
        // api.binance.com 是 SNI 阻断，给种子也没用，不能误导
        assertTrue(DohResolver.seedsOf("api.binance.com").isEmpty())
    }

    @Test
    fun `过滤代理 fake-ip 与内网地址`() {
        assertTrue(DohResolver.isBogus(ip("198.18.0.1")))
        assertTrue(DohResolver.isBogus(ip("198.19.3.7")))
        assertTrue(DohResolver.isBogus(ip("10.0.0.2")))
        assertTrue(DohResolver.isBogus(ip("192.168.1.1")))
        assertTrue(DohResolver.isBogus(ip("127.0.0.1")))
    }

    @Test
    fun `过滤被投毒的伪 IPv6`() {
        // 国内解析 binance.com 得到的 AAAA 全是 2001::/32 的 Teredo 地址
        assertTrue(DohResolver.isBogus(ip("2001::6ca0:aa34")))
        assertTrue(DohResolver.isBogus(ip("2001::1f0d:5709")))
    }

    @Test
    fun `正常的 AWS 出口不被误杀`() {
        assertFalse(DohResolver.isBogus(ip("35.76.160.203")))
        assertFalse(DohResolver.isBogus(ip("3.114.193.88")))
        assertFalse(DohResolver.isBogus(ip("13.197.70.198")))
    }

    @Test
    fun `竞速排序不会丢 IP`() {
        // 全部不可达时也必须原样返回，不能把候选列表清空
        val list = listOf(ip("192.0.2.1"), ip("192.0.2.2"), ip("192.0.2.3"))
        val out = DohResolver.orderByReachability(list, timeoutMs = 150)
        assertEquals(list.size, out.size)
        assertEquals(list.map { it.hostAddress }.toSet(), out.map { it.hostAddress }.toSet())
    }
}
