package com.coinsentinel.oss.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 规则的非法数值防护。
 *
 * 对应的两个真实故障：
 *
 *  1. **写**：`JSONObject.put(name, NaN)` 会抛 `JSONException("Forbidden numeric value")`。
 *     `saveRules()` 被 5 个 UI 回调直接调用，一条带 NaN 的规则能让**整份规则列表**
 *     存不进去，异常还会逃到主线程闪退。
 *  2. **读**：配置文件里被写成 `"NaN"` 字符串时，`optDouble` 会原样返回 NaN
 *     （`Double.parseDouble("NaN")` 是合法的），而 `price >= NaN` 恒 false ——
 *     规则永久静默，列表上却和正常规则长得一模一样。
 */
class AlertRuleNanTest {

    private fun rule(threshold: Double, extraValue: Double = 0.0, linkValue: Double = 0.0) =
        AlertRule(
            id = "r1",
            symbol = "BTCUSDT",
            type = RuleType.CROSS,
            threshold = threshold,
            extraValue = extraValue,
            linkValue = linkValue
        )

    @Test
    fun `带 NaN 的规则能落盘，不会抛异常`() {
        // 不加 sanitize 的话这一行抛 JSONException
        val o = rule(Double.NaN, Double.NaN, Double.NaN).toJson()
        assertEquals(0.0, o.getDouble("threshold"), 1e-9)
        assertEquals(0.0, o.getDouble("extraValue"), 1e-9)
        assertEquals(0.0, o.getDouble("linkValue"), 1e-9)
    }

    @Test
    fun `带 Infinity 的规则能落盘`() {
        val o = rule(Double.POSITIVE_INFINITY).toJson()
        assertEquals(0.0, o.getDouble("threshold"), 1e-9)
    }

    @Test
    fun `合法阈值原样落盘`() {
        val o = rule(74000.0).toJson()
        assertEquals(74000.0, o.getDouble("threshold"), 1e-9)
    }

    @Test
    fun `读回 NaN 阈值时规则置为已暂停`() {
        // 不能假装能用：NaN 会让 price >= threshold 恒 false，
        // 规则从此一条都不响，而卡片上没有任何异常。
        // 置为「已暂停」是唯一能让用户看见的状态。
        val o = JSONObject().put("type", "CROSS").put("symbol", "BTCUSDT")
            .put("threshold", "NaN")
        val r = AlertRule.fromJson(o)
        assertFalse(r.enabled)
        assertEquals(0.0, r.threshold, 1e-9)
    }

    @Test
    fun `读回 Infinity 阈值时同样置为已暂停`() {
        val o = JSONObject().put("type", "CROSS").put("symbol", "BTCUSDT")
            .put("threshold", "Infinity")
        assertFalse(AlertRule.fromJson(o).enabled)
    }

    @Test
    fun `读回合法阈值时保持启用`() {
        val o = JSONObject().put("type", "CROSS").put("symbol", "BTCUSDT")
            .put("threshold", 74000.0)
        val r = AlertRule.fromJson(o)
        assertEquals(true, r.enabled)
        assertEquals(74000.0, r.threshold, 1e-9)
    }

    @Test
    fun `附加条件阈值非法时退回零而不是拦住主规则`() {
        // 附加/联动是「再加一层限制」。退回最宽松至多多报一次；
        // 退回最严格（比如 -1）会把主规则永久拦死，且用户无从发现。
        val o = JSONObject().put("type", "CROSS").put("symbol", "BTCUSDT")
            .put("threshold", 74000.0)
            .put("extra", "PRICE_ABOVE")
            .put("extraValue", "NaN")
            .put("linkCond", "PRICE_ABOVE")
            .put("linkValue", "NaN")
        val r = AlertRule.fromJson(o)
        assertEquals(0.0, r.extraValue, 1e-9)
        assertEquals(0.0, r.linkValue, 1e-9)
    }
}
