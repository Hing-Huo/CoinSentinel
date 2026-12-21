package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 大单报警里的价格/数量必须能对着盘口原样核对，不能四舍五入，也不能出现科学计数法。
 */
class FmtTest {

    @Test
    fun `常规价格按原值展示并加千分位`() {
        assertEquals("84,350.2", Fmt.exact(84350.2))
        assertEquals("1,234,567,890", Fmt.exact(1_234_567_890.0))
    }

    @Test
    fun `极小价格不丢精度也不变成科学计数法`() {
        assertEquals("0.000012341", Fmt.exact(0.000012341))
        assertEquals("0.000000012345", Fmt.exact(0.000000012345))
    }

    @Test
    fun `小数位原样保留`() {
        assertEquals("0.12345678", Fmt.exact(0.12345678))
        assertEquals("12,345.6789", Fmt.exact(12345.6789))
    }

    @Test
    fun `负数与零`() {
        assertEquals("-0.42", Fmt.exact(-0.42))
        assertEquals("0", Fmt.exact(0.0))
        assertEquals("--", Fmt.exact(Double.NaN))
    }

    @Test
    fun `数量级较大的委托量不会显示成科学计数法`() {
        // meme 币常见：1.23456789e12 枚
        assertEquals("1,234,567,890,000", Fmt.exact(1.23456789e12))
    }

    @Test
    fun `微盘币价格不会被抹成 0`() {
        // 旧界面用固定 4 位小数，PEPE 这类币的现价、区间上下界、大单价位
        // 全部显示成 0.0000 —— 整列数字一样，功能等于废掉
        assertEquals("0.00001234", Fmt.priceSmart(0.00001234))
        assertEquals("0.00000123", Fmt.priceSmart(0.00000123))
        assertEquals("0.012345", Fmt.priceSmart(0.012345))
    }

    @Test
    fun `常规价位保留合适精度并加千分位`() {
        assertEquals("84,841", Fmt.priceSmart(84_841.0))
        assertEquals("84,841.20", Fmt.priceSmart(84_841.2))
        assertEquals("2.4260", Fmt.priceSmart(2.426))
        assertEquals("345.678", Fmt.priceSmart(345.6784))
    }

    @Test
    fun `价格的异常输入`() {
        assertEquals("0", Fmt.priceSmart(0.0))
        assertEquals("0", Fmt.priceSmart(-1.0))
        assertEquals("--", Fmt.priceSmart(Double.NaN))
        assertEquals("--", Fmt.priceSmart(Double.POSITIVE_INFINITY))
    }

    @Test
    fun `极小挂单量不会被抹成 0`() {
        assertEquals("0.00001230", Fmt.qtySmart(0.0000123))
        assertEquals("0.000300", Fmt.qtySmart(0.0003))
        assertEquals("0.5000", Fmt.qtySmart(0.5))
        assertEquals("31.99", Fmt.qtySmart(31.9876))
        assertEquals("1,234,567", Fmt.qtySmart(1_234_567.0))
    }

    @Test
    fun `price 与 compact 的非有限值不会显示成 0 或 NaN`() {
        // 这两个函数用在主界面每个币的「高」和「量」上。
        // 以前 NaN 会落进 else 显示成 "0" / "NaN"，看起来像真的跌到零。
        assertEquals("--", Fmt.price(Double.NaN))
        assertEquals("--", Fmt.price(Double.POSITIVE_INFINITY))
        assertEquals("--", Fmt.compact(Double.NaN))
        assertEquals("--", Fmt.compact(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun `诊断时间固定用 Locale US`() {
        // 本文件开头写着「全工程锁 Locale.US」，timeFull 以前是唯一用
        // getDefault() 的例外。resourceConfigurations 只裁资源，不改 getDefault()，
        // 所以阿拉伯语系统下导出的诊断时间戳会变成非拉丁数字。
        val prev = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("ar", "EG"))
            val s = Fmt.timeFull(1_700_000_000_000L)
            org.junit.Assert.assertTrue(
                "阿拉伯语环境下时间戳变成了非拉丁数字: $s",
                s.matches(Regex("\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))
            )
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }
}
