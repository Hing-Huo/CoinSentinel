package com.coinsentinel.oss.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AppConfig 的 toString 是日志/异常/调试面板的最后一道防线：
 * data class 自动生成的版本会把推送凭证和中继路径 token 原样打出来。
 */
class AppConfigToStringTest {

    @Test
    fun hidesTokensAndRelayPath() {
        val c = AppConfig(
            tgToken = "123456:ABC-SECRET",
            tgChatId = "987654321",
            pushplusToken = "pp-secret-token",
            relayBase = "https://relay.example.test/path-token-secret",
            enableTg = true,
            refreshSec = 3
        )

        val s = c.toString()

        // 凭证与路径 token 一律不出现
        assertFalse("tgToken 泄露: $s", s.contains("ABC-SECRET"))
        assertFalse("tgChatId 泄露: $s", s.contains("987654321"))
        assertFalse("pushplusToken 泄露: $s", s.contains("pp-secret-token"))
        assertFalse("中继路径 token 泄露: $s", s.contains("path-token-secret"))
        assertFalse("中继路径泄露: $s", s.contains("/path-token-secret"))

        // 排查需要的非敏感信息仍然保留
        assertTrue("应保留中继主机: $s", s.contains("https://relay.example.test"))
        assertTrue("应保留开关: $s", s.contains("enableTg=true"))
        assertTrue("应保留刷新间隔: $s", s.contains("refreshSec=3"))
    }

    @Test
    fun emptySecretsStayEmpty() {
        val s = AppConfig().toString()
        assertFalse("空配置也不应出现明文占位: $s", s.contains("***"))
    }
}