package com.coinsentinel.oss.data

import com.coinsentinel.oss.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayConfigTest {

    @Test
    fun `无自定义地址时使用构建时默认值`() {
        assertEquals(RelayConfig.builtinBase, RelayConfig.effectiveBase(""))
        val b = RelayConfig.builtinBase
        assertTrue("内置地址必须为空或 HTTPS", b.isEmpty() || b.startsWith("https://"))
    }

    @Test
    fun `用户自定义地址优先并归一化`() {
        assertEquals(
            "https://relay.example.test/token",
            RelayConfig.effectiveBase("relay.example.test/token/")
        )
        assertEquals(
            "https://relay.example.test/token",
            RelayConfig.effectiveBase("https://relay.example.test/token")
        )
        assertEquals(RelayConfig.builtinBase, RelayConfig.effectiveBase("https://relay.example.test/?token=x"))
    }

    @Test
    fun `自定义中继展示只保留主机`() {
        val name = RelayConfig.displayName("relay.example.test/secret-token")
        assertEquals("自定义中继 · https://relay.example.test", name)
        assertFalse(name.contains("secret-token"))
        assertEquals("https://relay.example.test", RelayConfig.redacted("relay.example.test/secret-token"))
    }

    @Test
    fun `内置地址不通过 redacted 暴露`() {
        assertEquals("", RelayConfig.redacted(""))
        assertEquals("", RelayConfig.redacted("https://relay.example.test/?token=x"))
        val name = RelayConfig.displayName("")
        assertTrue(name == "默认服务" || name == "未配置（核心功能直连）")
        assertFalse(name.contains("http"))
        val b = RelayConfig.builtinBase
        if (b.isNotEmpty()) {
            val cleaned = RelayConfig.sanitize("GET $b/fapi/v1/ping failed")
            assertFalse(cleaned.contains(b))
            assertTrue(cleaned.contains("默认服务"))
        }
    }

    @Test
    fun `redact 只保留主机`() {
        val s = RelayUrl.redact("https://relay.example.test/secret-token")
        assertEquals("https://relay.example.test", s)
        assertFalse(s.contains("secret-token"))
        assertTrue(RelayUrl.redact("").isEmpty())
    }
}
