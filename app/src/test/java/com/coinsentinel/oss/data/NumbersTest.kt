package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 用户输入数字的防线。
 *
 * 这一组用例钉的是一个真实故障链：粘贴 "NaN" → 校验放行 → 写进配置 →
 * `JSONObject.put` 抛异常 → 界面闪退。以及三个「不崩但静默失效」的分支。
 *
 * 所以断言的重点不是「正常数字能解析」，而是**非法值一律变成 null**，
 * 让调用方的 `?: return` 自然生效。
 */
class NumbersTest {

    // ---- parse：非法值 ----

    @Test
    fun `NaN 不能当数字用`() {
        // toDoubleOrNull 对 "NaN" 返回的是合法 Double.NaN，不是 null。
        // 这一条是整个故障链的起点：调用方拿到的 v 不为 null，
        // 于是 `if (v <= 0.0)` 这种校验被 NaN 绕过（NaN 与任何值比较都是 false）。
        assertNull(Numbers.parse("NaN"))
        assertNull(Numbers.parse("nan"))
    }

    @Test
    fun `正负无穷不能当数字用`() {
        assertNull(Numbers.parse("Infinity"))
        assertNull(Numbers.parse("-Infinity"))
    }

    @Test
    fun `空串与纯空白返回 null`() {
        assertNull(Numbers.parse(""))
        assertNull(Numbers.parse("   "))
        assertNull(Numbers.parse(null))
    }

    @Test
    fun `非数字文本返回 null`() {
        assertNull(Numbers.parse("abc"))
        assertNull(Numbers.parse("1.2.3"))
        assertNull(Numbers.parse("100万"))
    }

    // ---- parse：合法值 ----

    @Test
    fun `整数与小数原样返回`() {
        assertEquals(100.0, Numbers.parse("100")!!, 1e-9)
        assertEquals(0.5, Numbers.parse("0.5")!!, 1e-9)
        assertEquals(-3.25, Numbers.parse("-3.25")!!, 1e-9)
    }

    @Test
    fun `前后空格被容忍`() {
        assertEquals(5.0, Numbers.parse("  5.0  ")!!, 1e-9)
    }

    @Test
    fun `零是合法输入`() {
        // 0 在多个字段上有真实语义：大单距离填 0 = 不限距离。
        // 所以「非法值退回默认值」时不能拿 0 当哨兵，这里也要确认 parse 不吞掉它。
        assertEquals(0.0, Numbers.parse("0")!!, 1e-9)
    }

    // ---- sanitize：落盘兜底 ----

    @Test
    fun `sanitize 把非法值换成默认值`() {
        assertEquals(5.0, Numbers.sanitize(Double.NaN, 5.0), 1e-9)
        assertEquals(5.0, Numbers.sanitize(Double.POSITIVE_INFINITY, 5.0), 1e-9)
        assertEquals(5.0, Numbers.sanitize(Double.NEGATIVE_INFINITY, 5.0), 1e-9)
    }

    @Test
    fun `sanitize 不动合法值`() {
        assertEquals(0.0, Numbers.sanitize(0.0, 5.0), 1e-9)
        assertEquals(1_000_000.0, Numbers.sanitize(1_000_000.0, 5.0), 1e-9)
        assertEquals(-2.5, Numbers.sanitize(-2.5, 5.0), 1e-9)
    }
}
