package com.coinsentinel.oss.net

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** 全进程 HttpClient 的响应体硬上限（含分块/未知长度响应，不只是 Content-Length 预检）。 */
class HttpResponseLimitTest {

    @Test
    fun `响应正好等于上限可读完`() {
        val raw = ByteArray(32) { 'a'.code.toByte() }.toResponseBody()
        val capped = Http.CappedResponseBody(raw, 32)
        assertEquals("a".repeat(32), capped.use { it.string() })
    }

    @Test
    fun `响应超过上限时流式读取抛 IOException`() {
        val raw = ByteArray(33) { 'a'.code.toByte() }.toResponseBody()
        val capped = Http.CappedResponseBody(raw, 32)
        assertThrows(IOException::class.java) { capped.use { it.string() } }
    }

    @Test
    fun `未知长度的响应也受同一上限约束`() {
        val raw = "x".repeat(Http.MAX_RESPONSE_BYTES.toInt() + 1).toResponseBody()
        val capped = Http.CappedResponseBody(raw, Http.MAX_RESPONSE_BYTES)
        assertThrows(IOException::class.java) { capped.use { it.string() } }
    }
}
