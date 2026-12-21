package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 背离雷达的解析口径固定测试。
 *
 * 这里钉住三件容易悄悄坏掉的事：
 *  1. 六类键必须齐全（服务端少给一个桶，界面就少一组，但不该崩）
 *  2. 阈值字段要真的读到（界面拿它显示"极端 ≥ x"，读成 0 会显示成"≥ 0"）
 *  3. NaN 必须被 sanitize 成 0 —— 服务端某个除法除零会输出 "NaN"，
 *     而 `NaN >= 0` 是 false，颜色判断会全线走错分支，还直接显示 "NaN%"
 */
class DivergenceApiParseTest {

    private fun body(buckets: String, head: String = ""): String =
        """{"ok":true,"ts":1793600000000,"period":"5m","window":"5m×2",
            "minOi":0.1,"minDiv":0.5,"minExt":1.5,
            "sample":150,"valid":108,"ms":2799$head,"buckets":{$buckets}}"""

    @Test
    fun `正常返回解析出窗口与阈值`() {
        val (r, err) = DivergenceApi.parse(
            body(
                """"planter":[{"sym":"IDOL","oi":2.31,"px":-6.25,"div":8.56,"vol":123456}],
                   "pullback":[],"resonance":[],"breakout":[],"panic":[],"extreme":[]"""
            )
        )
        assertNull(err)
        assertNotNull(r)
        r!!
        assertEquals("5m", r.period)
        assertEquals("5m×2", r.window)
        assertEquals(0.1, r.minOi, 1e-9)
        assertEquals(0.5, r.minDiv, 1e-9)
        assertEquals(1.5, r.minExt, 1e-9)
        assertEquals(150, r.sample)
        assertEquals(108, r.valid)
        assertEquals(2799L, r.ms)
        assertEquals(1, r.groups["planter"]!!.size)
        val s = r.groups["planter"]!![0]
        assertEquals("IDOL", s.sym)
        assertEquals(2.31, s.oi, 1e-9)
        assertEquals(-6.25, s.px, 1e-9)
        assertEquals(8.56, s.div, 1e-9)
        assertEquals(123456L, s.vol)
    }

    @Test
    fun `六类键齐全且顺序与展示顺序一致`() {
        val (r, _) = DivergenceApi.parse(
            body(""" "planter":[],"pullback":[],"resonance":[],"breakout":[],"panic":[],"extreme":[] """)
        )
        r!!
        assertEquals(DivergenceApi.GROUPS.keys.toList(), r.groups.keys.toList())
        assertEquals(6, r.groups.size)
    }

    @Test
    fun `NaN 被清洗成 0 而不是漏进界面`() {
        val (r, _) = DivergenceApi.parse(
            body(
                """"planter":[{"sym":"BAD","oi":"NaN","px":"Infinity","div":"NaN","vol":1}],
                   "pullback":[],"resonance":[],"breakout":[],"panic":[],"extreme":[]"""
            )
        )
        r!!
        val s = r.groups["planter"]!![0]
        assertEquals(0.0, s.oi, 1e-9)
        assertEquals(0.0, s.px, 1e-9)
        assertEquals(0.0, s.div, 1e-9)
        // 0.0 走"上涨"配色，但至少是个确定值，不会因为 NaN 的比较全 false 而随机上色
        assertTrue(s.div >= 0)
    }

    @Test
    fun `服务端报错时把错误文案透传出来`() {
        val (r, err) = DivergenceApi.parse("""{"ok":false,"error":"upstream 502"}""")
        assertNull(r)
        assertEquals("upstream 502", err)
    }

    @Test
    fun `缺少 buckets 时不崩，给出可读原因`() {
        val (r, err) = DivergenceApi.parse("""{"ok":true,"period":"5m"}""")
        assertNull(r)
        assertEquals("缺少 buckets", err)
    }

    @Test
    fun `阈值NaN被清洗且空sym被跳过`() {
        val json = """{"ok":true,"ts":1,"period":"5m","window":"5m×2",
            "minOi":"NaN","minDiv":"NaN","minExt":"NaN",
            "sample":2,"valid":2,"ms":1,"buckets":{
              "planter":[{"sym":"","oi":1,"px":1,"div":1,"vol":1},
                         {"sym":"OK","oi":1,"px":1,"div":1,"vol":1}],
              "pullback":[],"resonance":[],"breakout":[],"panic":[],"extreme":[]}}"""
        val (r, err) = DivergenceApi.parse(json)
        assertNull(err)
        assertNotNull(r)
        r!!
        assertEquals(0.0, r.minOi, 1e-9)
        assertEquals(0.0, r.minDiv, 1e-9)
        assertEquals(0.0, r.minExt, 1e-9)
        assertEquals(1, r.groups["planter"]!!.size)
        assertEquals("OK", r.groups["planter"]!![0].sym)
    }

    @Test
    fun `老服务端不返回窗口字段时 period 回落为 5m`() {
        val (r, _) = DivergenceApi.parse(
            """{"ok":true,"ts":1,"sample":1,"valid":1,"ms":1,"buckets":{"planter":[]}}"""
        )
        r!!
        assertEquals("5m", r.period)
        assertEquals("", r.window)
        assertEquals(0.0, r.minExt, 1e-9)
    }

    // ---------- 服务端地址来源 ----------
    //
    // 这组钉住一件事：背离雷达必须跟着「合约数据中转」走。
    // 旧实现把地址写死成常量，用户把中继改到自己服务器后，行情、深度、K 线、
    // 聚合全都切过去了，只有雷达还在打旧地址，界面上完全看不出来。

    @Test
    fun `配了中继时雷达用同一地址，且保留路径前缀`() {
        assertEquals(
            "https://example.com/tok123",
            DivergenceApi.resolveBase("example.com/tok123/")
        )
        assertEquals(
            "https://example.com/tok123",
            DivergenceApi.resolveBase("https://example.com/tok123")
        )
    }

    @Test
    fun `没配中继时回落到构建时默认值`() {
        assertEquals(com.coinsentinel.oss.data.RelayConfig.builtinBase, DivergenceApi.resolveBase(""))
        assertEquals(com.coinsentinel.oss.data.RelayConfig.builtinBase, DivergenceApi.resolveBase("   "))
    }

    @Test
    fun `带 query 的地址不可用，回落构建时默认值`() {
        assertEquals(com.coinsentinel.oss.data.RelayConfig.builtinBase, DivergenceApi.resolveBase("https://example.com?token=x"))
    }

    @Test
    fun `非 http 协议回落构建时默认值`() {
        assertEquals(com.coinsentinel.oss.data.RelayConfig.builtinBase, DivergenceApi.resolveBase("ftp://example.com"))
        assertEquals(com.coinsentinel.oss.data.RelayConfig.builtinBase, DivergenceApi.resolveBase("https://"))
    }
}
