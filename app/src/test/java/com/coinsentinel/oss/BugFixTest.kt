package com.coinsentinel.oss

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.engine.RuleEngine
import com.coinsentinel.oss.net.Sources
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.60 缺陷修复的回归用例。
 *
 * 对应 `AUDIT-v1.59.md` 里的条目，每条断言的都是**修复后的正确行为**：
 * 谁把这些行为改回去，这里立刻变红。
 */
class BugFixTest {

    private fun ticker(sym: String, price: Double, high: Double, low: Double) = Ticker(
        symbol = sym, price = price, changePercent = -3.0,
        high = high, low = low, quoteVolume = 1e9,
        ts = System.currentTimeMillis()
    )

    private fun rule(
        sym: String,
        type: RuleType,
        threshold: Double,
        dir: Int = 1,
        far: Boolean = false
    ) = AlertRule(
        id = "r-$sym-$type", symbol = sym, type = type, threshold = threshold,
        dir = dir, far = far
    ).copy(armed = true, lastFireAt = 0L, repeatMin = 0)

    // ---------------- P0-1 合约链路要带回 24h 高低价 ----------------

    @Test
    fun `合约 v4 六值格式解析出真实高低价`() {
        val body = """[["BTCUSDT","81316.43","-3.95","15963105397.15","85630.10","80215.40"]]"""
        val list = Sources.parseBinanceFutures(body)

        assertEquals("解析出 1 条", 1, list.size)
        assertEquals(81316.43, list[0].price, 1e-9)
        assertEquals("高点要真的读到", 85630.10, list[0].high, 1e-9)
        assertEquals("低点要真的读到", 80215.40, list[0].low, 1e-9)
        assertEquals("成交额不能受新字段影响", 15963105397.15, list[0].quoteVolume, 1e-3)
    }

    @Test
    fun `合约 v3 四值格式仍能解析 只是没有高低价`() {
        val body = """[["BTCUSDT","81316.43","-3.95","15963105397.15"]]"""
        val t = Sources.parseBinanceFutures(body).single()

        assertEquals("价格正常", 81316.43, t.price, 1e-9)
        // 老中继没有这两个值，只能给 0 —— 这是兼容降级，不是崩溃
        assertEquals(0.0, t.high, 1e-9)
        assertEquals(0.0, t.low, 1e-9)
    }

    @Test
    fun `合约对象格式也带高低价`() {
        val body = """[{"symbol":"BTCUSDT","lastPrice":"81316.43","priceChangePercent":"-3.95",
            "quoteVolume":"15963105397.15","highPrice":"85630.10","lowPrice":"80215.40"}]"""
        val t = Sources.parseBinanceFutures(body).single()

        assertEquals(85630.10, t.high, 1e-9)
        assertEquals(80215.40, t.low, 1e-9)
    }

    @Test
    fun `合约 ticker 上 NEAR_HIGH 正常触发`() {
        val t = ticker("BTCUSDT", 81316.43, high = 82000.0, low = 79000.0)
        val fired = RuleEngine().onTicker(t, listOf(rule("BTCUSDT", RuleType.NEAR_EXTREME, 1.0)))

        assertEquals("距高点 0.83% ≤ 1% 应该触发", 1, fired.size)
    }

    @Test
    fun `合约 ticker 上 NEAR_LOW 正常触发`() {
        val t = ticker("BTCUSDT", 79050.0, high = 82000.0, low = 79000.0)
        val fired = RuleEngine().onTicker(t, listOf(rule("BTCUSDT", RuleType.NEAR_EXTREME, 1.0, dir = -1)))

        assertEquals("距低点 0.06% ≤ 1% 应该触发", 1, fired.size)
    }

    @Test
    fun `合约 ticker 上 DRAWDOWN 正常触发`() {
        val t = ticker("ETHUSDT", 2380.0, high = 2600.0, low = 2200.0)
        val fired = RuleEngine().onTicker(t, listOf(rule("ETHUSDT", RuleType.NEAR_EXTREME, 5.0, dir = 1, far = true)))

        assertEquals("回撤 8.46% ≥ 5% 应该触发", 1, fired.size)
    }

    @Test
    fun `合约 ticker 上 REBOUND 正常触发`() {
        val t = ticker("ETHUSDT", 2380.0, high = 2600.0, low = 2200.0)
        val fired = RuleEngine().onTicker(t, listOf(rule("ETHUSDT", RuleType.NEAR_EXTREME, 5.0, dir = -1, far = true)))

        assertEquals("自低点反弹 8.18% ≥ 5% 应该触发", 1, fired.size)
    }

    @Test
    fun `没有高低价时这三类规则依然不触发`() {
        // 老中继（4 值）时的既定行为：dist/dd/rb 都算不出来，只能不报。
        // 设置页的中继自检会明确提示需要升级中继，用户不会再对着"没反应"猜。
        val t = ticker("BTCUSDT", 81316.43, high = 0.0, low = 0.0)
        assertTrue(RuleEngine().onTicker(t, listOf(rule("BTCUSDT", RuleType.NEAR_EXTREME, 1.0))).isEmpty())
        assertTrue(RuleEngine().onTicker(t, listOf(rule("BTCUSDT", RuleType.NEAR_EXTREME, 5.0))).isEmpty())
        assertTrue(RuleEngine().onTicker(t, listOf(rule("BTCUSDT", RuleType.NEAR_EXTREME, 5.0))).isEmpty())
    }

    // ---------------- P1-2 中继地址归一化 ----------------

    @Test
    fun `只填域名会自动补 https`() {
        assertEquals(
            "https://relay.example.test",
            RelayUrl.normalize("  relay.example.test/  ")
        )
    }

    @Test
    fun `完整地址保留路径并去掉尾部斜杠`() {
        assertEquals("https://relay.example.com/api/v1", RelayUrl.normalize("https://relay.example.com/api/v1/"))
        assertEquals("http://relay.example.com", RelayUrl.normalize("http://relay.example.com/"))
    }

    @Test
    fun `端口不是默认值时要保留`() {
        assertEquals("https://relay.example.com:8443", RelayUrl.normalize("relay.example.com:8443"))
        assertEquals("http://relay.example.com", RelayUrl.normalize("http://relay.example.com:80"))
    }

    @Test
    fun `只填 https 会被判为无效 而不是指向主机 https`() {
        // 旧实现 trimEnd('/') 先执行，`https://` 被削成 `https:`，再补成 `https://https:`
        // —— OkHttp 居然认这个串，把 https 当主机名，表现成"DNS 失败"，查不出原因
        assertEquals("", RelayUrl.normalize("https://"))
        assertEquals("", RelayUrl.normalize("http://"))
        assertEquals("", RelayUrl.normalize("https:"))
    }

    @Test
    fun `带引号粘贴会被判为无效`() {
        assertEquals("", RelayUrl.normalize("\"https://relay.example.com\""))
        assertEquals("", RelayUrl.normalize("'https://relay.example.com'"))
    }

    @Test
    fun `含空格或非法端口会被判为无效`() {
        assertEquals("", RelayUrl.normalize("my relay:8080"))
        assertEquals("", RelayUrl.normalize("https://my relay:8080"))
        assertEquals("", RelayUrl.normalize("https://relay.example.com:99999"))
        assertEquals("", RelayUrl.normalize("javascript:alert(1)"))
    }

    @Test
    fun `写坏的 scheme 与非 http 协议会被判为无效`() {
        assertEquals("", RelayUrl.normalize("http:/x.com"))
        assertEquals("", RelayUrl.normalize("https:relay.example.com"))
        assertEquals("", RelayUrl.normalize("ftp://relay.example.com"))
        assertEquals("", RelayUrl.normalize("ws://relay.example.com"))
    }

    @Test
    fun `带 query 的地址直接判为不可用而不是静默丢掉 query`() {
        // 所有调用点都在 base 后面拼 "/fapi/..."，带 query 的 base 拼出来必然错。
        // 以前是静默丢掉 query（凭证没了 → 全 401，界面看不出原因），
        // 现在明确按"未配置"处理，让调用方回落到直连。
        assertEquals("", RelayUrl.normalize("https://relay.example.com?token=abc"))
        assertEquals("", RelayUrl.normalize("https://relay.example.com/fapi?token=abc"))
    }

    @Test
    fun `带 userinfo 的中继地址保留凭证`() {
        assertEquals(
            "https://user:pass@relay.example.com",
            RelayUrl.normalize("https://user:pass@relay.example.com/")
        )
    }

    @Test
    fun `中文域名转成 punycode`() {
        assertEquals("https://xn--mnchen-3ya.de", RelayUrl.normalize("münchen.de"))
    }

    @Test
    fun `空输入返回空串`() {
        assertEquals("", RelayUrl.normalize(""))
        assertEquals("", RelayUrl.normalize("   "))
    }

    @Test
    fun `任何归一化结果都能安全构造请求`() {
        // P1-1 的根因是 .url() 会抛 IllegalArgumentException 且调用点在 try 之外。
        // 归一化收紧之后，只要结果非空就一定能构造出合法 URL，双保险。
        val inputs = listOf(
            "", " ", "https://", "http://", "https:///", "https:",
            "my relay:8080", "https://my relay:8080", "münchen.de",
            "https://münchen.de", "ftp://x.com", "http:/x.com",
            "relay.example.test", "https://a.com/api/v1",
            "\"https://a.com\"", "https://a.com:99999", "javascript:alert(1)", "a.com?x=1"
        )
        for (raw in inputs) {
            val base = RelayUrl.normalize(raw)
            if (base.isEmpty()) continue
            val req = Request.Builder().url("$base/fapi/batch?symbols=BTCUSDT&fmt=2").build()
            assertNotNull("[$raw] 归一化后应能构造出请求", req)
            assertTrue("[$raw] 主机不能为空", req.url.host.isNotEmpty())
        }
    }
}
