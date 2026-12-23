package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 中继地址归一化：用户漏填 scheme 时不能直接抛 IllegalArgumentException */
class RelayUrlTest {

    @Test
    fun `补全缺少的 scheme`() {
        assertEquals("https://relay.example.test", RelayUrl.normalize("relay.example.test"))
    }

    @Test
    fun `保留已有 https 并去掉尾部斜杠`() {
        assertEquals("https://relay.example.test", RelayUrl.normalize("https://relay.example.test/"))
    }

    @Test
    fun `拒绝明文 http 中继`() {
        assertEquals("", RelayUrl.normalize("http://192.168.1.2:8000/"))
        assertEquals("", RelayUrl.normalize("http://relay.example.test/"))
    }

    @Test
    fun `空值返回空`() {
        assertEquals("", RelayUrl.normalize("   "))
        assertEquals("", RelayUrl.normalize(""))
    }

    @Test
    fun `盘口地址留空时回退到合约中继`() {
        assertEquals(
            "https://a.example.test",
            RelayUrl.depthEndpoint("https://a.example.test", "")
        )
        assertEquals(
            "https://a.example.test",
            RelayUrl.depthEndpoint("https://a.example.test", "  ")
        )
    }

    @Test
    fun `盘口配了独立地址就用独立的`() {
        // 典型用法：事件函数 + Web 函数各一个，盘口走后者腾出出流量额度
        assertEquals(
            "https://b.example.test",
            RelayUrl.depthEndpoint("https://a.example.test", "https://b.example.test")
        )
    }

    @Test
    fun `盘口地址同样要归一化，只填域名也能用`() {
        assertEquals(
            "https://b.example.test",
            RelayUrl.depthEndpoint("", "b.example.test/")
        )
    }

    @Test
    fun `盘口地址写错时不会顶掉可用的合约中继`() {
        // 独立地址非法 → normalize 返回空 → 回退到主函数地址，
        // 而不是让整条盘口链路去撞一个用不了的串
        assertEquals(
            "https://a.example.test",
            RelayUrl.depthEndpoint("https://a.example.test", "https://")
        )
        assertEquals(
            "https://a.example.test",
            RelayUrl.depthEndpoint("https://a.example.test", "ftp://x.com")
        )
    }
}
