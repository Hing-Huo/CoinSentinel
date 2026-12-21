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
    fun `redact 只保留主机`() {
        val s = RelayUrl.redact("https://relay.example.test/secret-token")
        assertEquals("https://relay.example.test", s)
        assertFalse(s.contains("secret-token"))
        assertTrue(RelayUrl.redact("").isEmpty())
    }
}
