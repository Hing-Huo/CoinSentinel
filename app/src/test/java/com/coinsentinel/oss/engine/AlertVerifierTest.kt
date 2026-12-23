package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.net.OiHistoryApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 报警真实性验证：解析与判定都是纯函数，不依赖 Android 运行时。
 *
 * 这里锁住四类结论的边界：验证通过 / 验证失败（方向相反、未复现、自相矛盾）/
 * 无法确认（数据不足、口径不可比、类型不支持），避免以后改文案或阈值时悄悄反转结论。
 */
class AlertVerifierTest {

    private val at = 1_800_000_000_000L
    private fun min(n: Long) = n * 60_000L

    private fun rec(
        kind: AlertHistory.Kind,
        title: String,
        note: String = "",
        meta: String = ""
    ) = AlertHistory.Rec(
        at = at, symbol = "BTCUSDT", title = title, price = 60_000.0,
        kind = kind, note = note, verifyMeta = meta
    )

    private fun p(t: Long, oi: Double, px: Double) = Triple(t, oi, px)

    private fun points(vararg p: Triple<Long, Double, Double>) =
        p.map { OiHistoryApi.Point(it.first, it.second, it.third) }

    private fun oiClaim(
        pct: Double = 4.0,
        up: Boolean = true,
        window: Int = 15,
        from: Double = 100_000_000.0,
        to: Double = 104_000_000.0,
        byNotional: Boolean = true,
        sourceGate: Boolean = false,
        pricePct: Double? = 1.0
    ) = AlertVerifier.Claim(
        kind = AlertHistory.Kind.OI, symbol = "BTCUSDT", at = at, type = "OI",
        changePct = pct, up = up, windowMin = window, fromValue = from, toValue = to,
        byNotional = byNotional, pricePct = pricePct, sourceGate = sourceGate
    )

    // ---------- 解析 ----------

    @Test
    fun `持仓报警优先读取结构化事实`() {
        val meta = """{"v":1,"type":"OI","changePct":4.0,"up":true,"windowMin":15,
            "from":100000000.0,"to":104000000.0,"byNotional":true,"pricePct":1.2,"source":"AGG"}"""
        val c = AlertVerifier.parseClaim(rec(AlertHistory.Kind.OI, "随便的旧标题", meta = meta))
        assertNotNull(c)
        assertEquals("OI", c!!.type)
        assertEquals(4.0, c.changePct, 1e-9)
        assertTrue(c.up)
        assertEquals(15, c.windowMin)
        assertEquals(100_000_000.0, c.fromValue, 1e-9)
        assertEquals(false, c.sourceGate)
    }

    @Test
    fun `旧持仓报警可从标题和正文还原`() {
        val note = "OI 82.10 亿 → 85.40 亿 USDT\n" +
            "口径 USDT 名义值 · 窗口 15 分钟 · 同期价格 +1.23%\n" +
            "解读：多头增仓"
        val c = AlertVerifier.parseClaim(
            rec(AlertHistory.Kind.OI, "BTCUSDT 持仓量激增 4.0%（多头增仓）", note)
        )
        assertNotNull(c)
        assertEquals(4.0, c!!.changePct, 1e-9)
        assertEquals(15, c.windowMin)
        assertEquals(82.10e8, c.fromValue, 1.0)
        assertEquals(85.40e8, c.toValue, 1.0)
        assertEquals(1.23, c.pricePct!!, 1e-9)
        assertTrue(c.byNotional)
    }

    @Test
    fun `旧持仓报警缺窗口时明确无法确认`() {
        val c = AlertVerifier.parseClaim(
            rec(AlertHistory.Kind.OI, "BTCUSDT 持仓量骤降 5.0%", "")
        )!!
        assertEquals(0, c.windowMin)
        val r = AlertVerifier.evaluateOi(c, points())
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.detail.contains("窗口"))
    }

    @Test
    fun `旧规则标题可还原穿越阈值`() {
        val c = AlertVerifier.parseClaim(
            rec(AlertHistory.Kind.RULE, "价格穿越 · 价格 ≥ 76000")
        )!!
        assertEquals("RULE_CROSS", c.type)
        assertEquals(76_000.0, c.threshold, 1e-9)
        assertEquals(1, c.dir)
    }

    @Test
    fun `旧规则标题可还原24h涨跌幅`() {
        val c = AlertVerifier.parseClaim(
            rec(AlertHistory.Kind.RULE, "涨跌幅 · 24h 内涨 ≥ 5%")
        )!!
        assertEquals("RULE_CHANGE", c.type)
        assertEquals(86_400, c.windowSec)
        assertEquals(5.0, c.threshold, 1e-9)
    }

    // ---------- 持仓判定 ----------

    @Test
    fun `持仓复核同向同量级判为通过`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 103_800_000.0, 101.2)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(), p)
        assertEquals(AlertVerifier.Status.PASSED, r.status)
        assertTrue(r.detail.contains("+3.80%"))
    }

    @Test
    fun `持仓复核方向相反判为失败`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 98_800_000.0, 99.2)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(), p)
        assertEquals(AlertVerifier.Status.FAILED, r.status)
        assertTrue(r.headline.contains("方向相反"))
    }

    @Test
    fun `持仓复核几乎无变化判为失败`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 100_100_000.0, 100.05)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(), p)
        assertEquals(AlertVerifier.Status.FAILED, r.status)
        assertTrue(r.headline.contains("未复现"))
    }

    @Test
    fun `持仓复核反向小波动也判为未复现`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 99_900_000.0, 99.98)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(), p)
        assertEquals(AlertVerifier.Status.FAILED, r.status)
        assertTrue(r.headline.contains("未复现"))
    }

    @Test
    fun `持仓复核仅部分支持时无法确认`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 101_000_000.0, 100.8)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(), p)
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.headline.contains("部分支持"))
    }

    @Test
    fun `持仓复核缺数据时无法确认`() {
        val r = AlertVerifier.evaluateOi(oiClaim(), emptyList())
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.detail.contains("没有覆盖"))
    }

    @Test
    fun `持仓报警正文自相矛盾判为失败`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 104_000_000.0, 101.2)
        )
        // from→to 只有 +1%，标题却写 +4%
        val r = AlertVerifier.evaluateOi(oiClaim(from = 100_000_000.0, to = 101_000_000.0), p)
        assertEquals(AlertVerifier.Status.FAILED, r.status)
        assertTrue(r.headline.contains("自相矛盾"))
    }

    @Test
    fun `Gate单所报警不与币安序列横向比较`() {
        val p = points(
            p(at - min(15), 100_000_000.0, 100.0),
            p(at - min(1), 101_000_000.0, 100.2)
        )
        val r = AlertVerifier.evaluateOi(oiClaim(sourceGate = true), p)
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.headline.contains("单所"))
    }

    // ---------- 规则判定 ----------

    @Test
    fun `价格穿越复核通过`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.RULE, symbol = "BTCUSDT", at = at, type = "RULE_CROSS",
            rule = "CROSS", threshold = 76_000.0, dir = 1, windowSec = 10
        )
        val r = AlertVerifier.evaluateRule(c, points(p(at - min(1), 1.0, 76_120.0)))
        assertEquals(AlertVerifier.Status.PASSED, r.status)
    }

    @Test
    fun `价格穿越低于阈值判为失败`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.RULE, symbol = "BTCUSDT", at = at, type = "RULE_CROSS",
            rule = "CROSS", threshold = 76_000.0, dir = 1, windowSec = 10
        )
        val r = AlertVerifier.evaluateRule(c, points(p(at - min(1), 1.0, 74_980.0)))
        assertEquals(AlertVerifier.Status.FAILED, r.status)
    }

    @Test
    fun `24小时涨跌幅复核通过`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.RULE, symbol = "BTCUSDT", at = at, type = "RULE_CHANGE",
            rule = "CHANGE", threshold = 5.0, dir = 1, windowSec = 86_400
        )
        val r = AlertVerifier.evaluateRule(
            c,
            points(
                p(at - min(1440), 1.0, 100.0),
                p(at - min(1), 1.0, 105.5)
            )
        )
        assertEquals(AlertVerifier.Status.PASSED, r.status)
    }

    @Test
    fun `放量异动没有独立数据源时无法确认`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.RULE, symbol = "BTCUSDT", at = at, type = "RULE_UNSUPPORTED",
            rule = "VOLUME_SURGE", windowSec = 600
        )
        val r = AlertVerifier.evaluateRule(c, points(p(at - min(1), 1.0, 100.0)))
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.headline.contains("不支持"))
    }

    // ---------- 大单 / 系统 ----------

    @Test
    fun `普通大单没有历史盘口时无法确认`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.WALL, symbol = "BTCUSDT", at = at, type = "WALL",
            side = "B", wallPrice = 72_500.0, filled = false
        )
        val r = AlertVerifier.evaluateWallFilled(c, points())
        assertEquals(AlertVerifier.Status.UNCONFIRMED, r.status)
        assertTrue(r.detail.contains("盘口"))
    }

    @Test
    fun `被吃穿大单有价格证据且价格触及则通过`() {
        val c = AlertVerifier.Claim(
            kind = AlertHistory.Kind.WALL, symbol = "BTCUSDT", at = at, type = "WALL",
            side = "B", wallPrice = 72_500.0, filled = true, priceEvidence = true
        )
        val r = AlertVerifier.evaluateWallFilled(
            c,
            points(
                p(at - min(10), 1.0, 72_600.0),
                p(at - min(2), 1.0, 72_480.0)
            )
        )
        assertEquals(AlertVerifier.Status.PASSED, r.status)
    }

    @Test
    fun `系统提示不可验证`() {
        var out: AlertVerifier.Result? = null
        AlertVerifier.verify(rec(AlertHistory.Kind.SYSTEM, "系统提示")) { out = it }
        assertEquals(AlertVerifier.Status.UNCONFIRMED, out!!.status)
    }

    // ---------- 序列解析 ----------

    @Test
    fun `解析OI序列时跳过坏点并按时间排序`() {
        val body = """{"symbol":"BTCUSDT","points":[
            {"t":300,"oiUsd":102,"px":101},
            {"t":100,"oiUsd":100,"px":100},
            {"t":200,"oiUsd":0,"px":100},
            {"t":400,"oiUsd":"NaN","px":100}
        ]}"""
        val pts = OiHistoryApi.parse(body)
        assertNotNull(pts)
        assertEquals(2, pts!!.size)
        assertEquals(100L, pts[0].t)
        assertEquals(300L, pts[1].t)
    }

    @Test
    fun `错误响应解析为null而不是空列表`() {
        assertNull(OiHistoryApi.parse("""{"ok":false,"error":"db unavailable"}"""))
        assertNull(OiHistoryApi.parse("not json"))
    }

    @Test
    fun `验证元数据序列化往返不丢`() {
        val meta = """{"v":1,"type":"OI","changePct":4.0}"""
        val src = AlertHistory.Rec(
            at = at, symbol = "BTCUSDT", title = "t", price = 1.0,
            kind = AlertHistory.Kind.OI, verifyMeta = meta
        )
        assertEquals(meta, AlertHistory.Rec.fromJson(src.toJson()).verifyMeta)
    }
}
