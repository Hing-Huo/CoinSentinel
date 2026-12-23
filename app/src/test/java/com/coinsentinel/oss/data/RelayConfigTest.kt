package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayConfigTest {

    @Test
    fun `未配置中继时为空`() {
        assertEquals("", RelayConfig.effectiveBase(""))
        assertEquals("", RelayConfig.effectiveBase("   "))
        assertEquals(RelayConfig.Source.NONE, RelayConfig.source(""))
    }

    @Test
    fun `用户自定义地址归一化并保留路径前缀`() {
        assertEquals(
            "https://relay.example.test/token",
            RelayConfig.effectiveBase("relay.example.test/token/")
        )
        assertEquals(
            "https://relay.example.test/token",
            RelayConfig.effectiveBase("https://relay.example.test/token")
        )
        assertEquals(RelayConfig.Source.CUSTOM, RelayConfig.source("relay.example.test/token"))
    }

    @Test
    fun `非法或不安全地址按未配置处理`() {
        assertEquals("", RelayConfig.effectiveBase("http://relay.example.test/"))
        assertEquals("", RelayConfig.effectiveBase("https://relay.example.test/?token=x"))
        assertEquals("", RelayConfig.effectiveBase("ftp://relay.example.test"))
        assertEquals(RelayConfig.Source.NONE, RelayConfig.source("https://relay.example.test/?token=x"))
    }

    @Test
    fun `自定义中继展示只保留主机`() {
        val name = RelayConfig.displayName("relay.example.test/secret-token")
        assertEquals("自定义中继 · https://relay.example.test", name)
        assertFalse(name.contains("secret-token"))
        assertEquals("https://relay.example.test", RelayConfig.redacted("relay.example.test/secret-token"))
        assertEquals("未配置（核心功能直连）", RelayConfig.displayName(""))
        assertFalse(RelayConfig.displayName("").contains("http"))
    }

    @Test
    fun `redact 只保留主机`() {
        val s = RelayUrl.redact("https://relay.example.test/secret-token")
        assertEquals("https://relay.example.test", s)
        assertFalse(s.contains("secret-token"))
        assertTrue(RelayUrl.redact("").isEmpty())
    }

    @Test
    fun `sanitize 原样返回`() {
        assertEquals("", RelayConfig.sanitize(""))
        assertEquals("连接超时", RelayConfig.sanitize("连接超时"))
    }
}
