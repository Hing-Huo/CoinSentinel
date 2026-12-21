package com.coinsentinel.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TranslateApi 纯函数回归。
 *
 * 不碰网络与磁盘（init/translate 需要 Android 环境），只锁定三件事：
 *  1. 英文判定——决定列表里哪些标题要翻，判错了中文快讯会白打请求；
 *  2. 缓存 key——同一原文必须得到同一 key，否则磁盘缓存永远命中不了；
 *  3. gtx 响应解析——单 q / 多 q / 元数据尾巴三种形态都要正确截断。
 */
class TranslateApiTest {

    // ---------------- isLikelyEnglish ----------------

    @Test
    fun `纯英文标题判定为英文`() {
        assertTrue(TranslateApi.isLikelyEnglish("Binance Will Support the Velodrome (VELODROME) Token Merge"))
        assertTrue(TranslateApi.isLikelyEnglish("Here’s what happened in crypto today"))
    }

    @Test
    fun `含数字与符号的英文仍判定为英文`() {
        assertTrue(TranslateApi.isLikelyEnglish("Updates on Tick Size for USDⓈ-M Perpetual Futures (2026-11-20)"))
        assertTrue(TranslateApi.isLikelyEnglish("Lighter pauses withdrawals after reported $10M account theft"))
    }

    @Test
    fun `纯中文标题不判定为英文`() {
        assertFalse(TranslateApi.isLikelyEnglish("新上线：ARTYSTOCKUSDT 将于2026年11月19日上线永续合约"))
        assertFalse(TranslateApi.isLikelyEnglish("币安已完成代币合并"))
    }

    @Test
    fun `中英混合不判定为英文`() {
        // 标题里已经有一个汉字：再翻一遍只会得到更乱的混合文本
        assertFalse(TranslateApi.isLikelyEnglish("新上线 Launchpool：Beam (BEAM)"))
    }

    @Test
    fun `字母太少不判定为英文`() {
        // 纯符号/短代码没有翻译价值，也不值得为此发请求
        assertFalse(TranslateApi.isLikelyEnglish("BTC/USDT"))
        assertFalse(TranslateApi.isLikelyEnglish("+5.2%"))
        assertFalse(TranslateApi.isLikelyEnglish(""))
    }

    // ---------------- keyOf ----------------

    @Test
    fun `同一原文得到同一缓存 key`() {
        assertEquals(TranslateApi.keyOf("Hello World"), TranslateApi.keyOf("Hello World"))
        // 首尾空白不参与 key：缓存命中不该被排版空格破坏
        assertEquals(TranslateApi.keyOf("  Hello World  "), TranslateApi.keyOf("Hello World"))
    }

    @Test
    fun `不同原文得到不同缓存 key 且为 40 位十六进制`() {
        val a = TranslateApi.keyOf("Hello")
        val b = TranslateApi.keyOf("World")
        assertNotEquals(a, b)
        assertEquals(40, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // ---------------- parseResponse（服务端 /translate 契约） ----------------

    @Test
    fun `正常响应解析出译文列表`() {
        val body = """{"ok":true,"translations":["你好世界","再见"]}"""
        val out = TranslateApi.parseResponse(body)
        assertEquals(listOf("你好世界", "再见"), out)
    }

    @Test
    fun `单段失败的位置为 null 而不是整批丢弃`() {
        // 服务端对部分段落翻译失败时会给 null：客户端必须原样透传，
        // 不能把 null 挤掉导致「译文与原文错位」
        val body = """{"ok":true,"translations":["你好",null,"谢谢"]}"""
        val out = TranslateApi.parseResponse(body)
        assertEquals(3, out.size)
        assertEquals("你好", out[0])
        assertEquals(null, out[1])
        assertEquals("谢谢", out[2])
    }

    @Test
    fun `ok 为 false 时返回空列表`() {
        assertEquals(emptyList<String?>(), TranslateApi.parseResponse("""{"ok":false,"error":"bad json"}"""))
    }

    @Test
    fun `坏响应返回空列表而不是抛异常`() {
        assertEquals(emptyList<String?>(), TranslateApi.parseResponse(""))
        assertEquals(emptyList<String?>(), TranslateApi.parseResponse("not json"))
        assertEquals(emptyList<String>(), TranslateApi.parseResponse("<html>502</html>"))
    }
}