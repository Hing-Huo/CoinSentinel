package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 凭证保真守护的测试。
 *
 * 背景：Keystore 密钥在换机恢复 / ROM 重置后会失效，此时解密失败。
 * 旧实现里 `CryptoBox.decrypt` 失败返回空串，
 * 而 `Store.saveConfig` 紧接着就把空串写回磁盘——
 * 用户的 Telegram Token 就此**永久丢失**，且没有任何提示。
 */
class SecretGuardTest {

    /** 模拟一个「密钥失效」的解密器：enc1: 前缀一律解不开 */
    private val brokenDecrypt: (String) -> String? = { s ->
        if (s.startsWith("enc1:")) null else s
    }

    /** 模拟正常解密：enc1:abc → abc */
    private val okDecrypt: (String) -> String? = { s ->
        if (s.startsWith("enc1:")) s.removePrefix("enc1:") else s
    }

    private val okEncrypt: (String) -> String? = { "enc1:" + it }

    @Test
    fun `正常读取与写出`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:12345", okDecrypt)
        assertEquals("12345", g.value("tgToken"))
        assertFalse(g.isBroken("tgToken"))

        g.syncFrom("tgToken", "12345")
        assertEquals("enc1:12345", g.persist("tgToken", okEncrypt))
    }

    @Test
    fun `解密失败时写回原密文而不是空串`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:ORIGINAL", brokenDecrypt)

        // 解不开 → 明文为空
        assertEquals("", g.value("tgToken"))
        assertTrue("应标记为失效", g.isBroken("tgToken"))
        assertEquals(setOf("tgToken"), g.brokenFields())

        // 保存时必须写回原密文，不能写空串
        val out = g.persist("tgToken", okEncrypt)
        assertEquals("原密文必须被保住", "enc1:ORIGINAL", out)
    }

    @Test
    fun `解密失败后用户重新输入则正常覆盖`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:ORIGINAL", brokenDecrypt)
        assertEquals("enc1:ORIGINAL", g.persist("tgToken", okEncrypt))

        // 用户在界面上填了新 Token
        g.syncFrom("tgToken", "NEWTOKEN")
        assertEquals("enc1:NEWTOKEN", g.persist("tgToken", okEncrypt))
        assertFalse("重新输入后不再是失效状态", g.isBroken("tgToken"))
    }

    @Test
    fun `加密失败时不落新明文且保留旧密文`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:OLD", okDecrypt)
        g.syncFrom("tgToken", "NEWTOKEN")

        val failEncrypt: (String) -> String? = { null }
        val out = g.persist("tgToken", failEncrypt)
        assertEquals("加密失败必须写回旧密文，不能丢字段或写新明文", "enc1:OLD", out)
    }

    @Test
    fun `加密失败时保留磁盘旧值`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:OLD", okDecrypt)
        g.syncFrom("tgToken", "NEWTOKEN")

        val failEncrypt: (String) -> String? = { null }
        // Store.saveConfig 是整份 JSON 覆盖，persist 必须返回旧密文而不是 null
        assertEquals("enc1:OLD", g.persist("tgToken", failEncrypt))
    }

    @Test
    fun `首次加密失败且没有旧值时不写新明文`() {
        val g = SecretGuard()
        g.load("tgToken", "", okDecrypt)
        g.syncFrom("tgToken", "NEWTOKEN")
        assertEquals("", g.persist("tgToken") { null })
    }

    @Test
    fun `加密失败且有原密文兜底时写回原密文`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:ORIGINAL", brokenDecrypt)
        val failEncrypt: (String) -> String? = { null }
        assertEquals("enc1:ORIGINAL", g.persist("tgToken", failEncrypt))
    }

    @Test
    fun `明文没变时复用缓存密文不再重复加密`() {
        var encryptCalls = 0
        val counting: (String) -> String? = { s ->
            encryptCalls++
            "enc1:" + s
        }
        val g = SecretGuard()
        g.load("tgToken", "enc1:OLD", okDecrypt)
        g.syncFrom("tgToken", "OLD")

        g.persist("tgToken", counting)
        val afterFirst = encryptCalls
        // 明文没变 → 不该再走 Keystore
        g.persist("tgToken", counting)
        g.persist("tgToken", counting)
        assertEquals("明文未变时不应重复加密", afterFirst, encryptCalls)
    }

    @Test
    fun `用户主动清空才允许写空`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:ORIGINAL", brokenDecrypt)
        // 用户手动清空输入框
        g.clear("tgToken")
        assertEquals("", g.persist("tgToken", okEncrypt))
    }

    @Test
    fun `旧版明文直接原样读出`() {
        val g = SecretGuard()
        g.load("tgToken", "PLAINTOKEN", okDecrypt)
        assertEquals("PLAINTOKEN", g.value("tgToken"))
        assertFalse(g.isBroken("tgToken"))
    }

    @Test
    fun `旧版明文被标记后下一次保存会重新加密`() {
        val g = SecretGuard()
        g.load("tgToken", "PLAINTOKEN", okDecrypt)
        g.markNeedsReencrypt("tgToken")
        assertEquals("enc1:PLAINTOKEN", g.persist("tgToken", okEncrypt))
        assertEquals("enc1:PLAINTOKEN", g.persist("tgToken", okEncrypt))
        g.load("ppToken", "", okDecrypt)
        g.markNeedsReencrypt("ppToken")
        assertEquals("", g.persist("ppToken") { null })
    }

    @Test
    fun `空串读入不视为失效`() {
        val g = SecretGuard()
        g.load("tgToken", "", brokenDecrypt)
        assertEquals("", g.value("tgToken"))
        assertFalse("空串不是失效", g.isBroken("tgToken"))
    }

    @Test
    fun `多字段互不干扰`() {
        val g = SecretGuard()
        g.load("tgToken", "enc1:A", brokenDecrypt)
        g.load("ppToken", "enc1:B", okDecrypt)

        assertTrue(g.isBroken("tgToken"))
        assertFalse(g.isBroken("ppToken"))
        assertEquals("enc1:A", g.persist("tgToken", okEncrypt))
        assertEquals("enc1:B", g.persist("ppToken", okEncrypt))
    }
}
