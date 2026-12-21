package com.coinsentinel.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原文阅读器的域名白名单（`ArticleViewerPage.allowed`）。
 *
 * 这是「哪些页面可以在 App 内打开」的唯一判据：
 *  - 宽一点（例如 `endsWith("binance.com")`）会把 `evil-binance.com` 放进来，
 *    等于给任意站点一个应用内 WebView；
 *  - 严一点（只允许完全相等）会让 `www.binance.com` 掉到浏览器，用户每点一次就离开 App。
 * 所以按「域名相等 或 以 `.域名` 结尾」判定，并且对大小写、端口、末尾斜杠、
 * FQDN 末尾点做归一化 —— 这些都在这里逐条钉住。
 */
class ArticleUrlPolicyTest {

    @Test
    fun `白名单域名在应用内加载`() {
        assertTrue(ArticleViewerPage.allowed("binance.com"))
        assertTrue(ArticleViewerPage.allowed("binance.bh"))
        assertTrue(ArticleViewerPage.allowed("eqn.news"))
        assertTrue(ArticleViewerPage.allowed("cointelegraph.com"))
    }

    @Test
    fun `子域同样在应用内加载`() {
        assertTrue(ArticleViewerPage.allowed("www.binance.com"))
        assertTrue(ArticleViewerPage.allowed("api.binance.com"))
        assertTrue(ArticleViewerPage.allowed("www.eqn.news"))
        assertTrue(ArticleViewerPage.allowed("cointelegraph.com".let { "www.$it" }))
    }

    @Test
    fun `大小写与首尾空白不影响判定`() {
        assertTrue(ArticleViewerPage.allowed("BINANCE.COM"))
        assertTrue(ArticleViewerPage.allowed("Www.Binance.Com"))
        assertTrue(ArticleViewerPage.allowed("  binance.com  "))
        assertTrue(ArticleViewerPage.allowed("Cointelegraph.Com"))
    }

    @Test
    fun `完整 URL 端口与末尾斜杠都能识别`() {
        assertTrue(ArticleViewerPage.allowed("binance.com/"))
        assertTrue(ArticleViewerPage.allowed("binance.com/en/support/announcement"))
        assertTrue(ArticleViewerPage.allowed("https://www.binance.com/zh-CN/support/announcement"))
        assertTrue(ArticleViewerPage.allowed("binance.com:443"))
        assertTrue(ArticleViewerPage.allowed("https://eqn.news/article/123?a=1#top"))
        // FQDN 末尾点
        assertTrue(ArticleViewerPage.allowed("binance.com."))
    }

    @Test
    fun `非白名单域名交给浏览器`() {
        assertFalse(ArticleViewerPage.allowed("example.com"))
        assertFalse(ArticleViewerPage.allowed("google.com"))
        assertFalse(ArticleViewerPage.allowed("cointelegraph.com.cn"))
    }

    @Test
    fun `伪域名必须为 false`() {
        // endsWith("binance.com") 会误放这些域名进来，所以必须按「后缀 + 点」判定
        assertFalse(ArticleViewerPage.allowed("evil-binance.com"))
        assertFalse(ArticleViewerPage.allowed("binance.com.evil.com"))
        assertFalse(ArticleViewerPage.allowed("notbinance.com"))
        assertFalse(ArticleViewerPage.allowed("binance.co"))
        assertFalse(ArticleViewerPage.allowed("binance.com.cn"))
        assertFalse(ArticleViewerPage.allowed("eqn.newsevil.com"))
    }

    @Test
    fun `null 与空 host 一律 false`() {
        assertFalse(ArticleViewerPage.allowed(null))
        assertFalse(ArticleViewerPage.allowed(""))
        assertFalse(ArticleViewerPage.allowed("   "))
        assertFalse(ArticleViewerPage.allowed("."))
    }
}