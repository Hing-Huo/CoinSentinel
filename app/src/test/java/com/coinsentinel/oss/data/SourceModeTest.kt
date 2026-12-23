package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 价格源 / 指标源拆分后的取值归一化与老配置迁移。
 *
 * 关键约束：v1.52 及更早只有一个 `futuresSource`，升级后必须两边都继承它，
 * 否则用户「切到 Gate 省流量」的选择会在升级瞬间被重置成 auto（跑回中继）。
 */
class SourceModeTest {

    @Test
    fun `只接受三个合法值其余按 auto`() {
        assertEquals("binance", SourceMode.normalize("binance"))
        assertEquals("gate", SourceMode.normalize("gate"))
        assertEquals("auto", SourceMode.normalize("auto"))
        assertEquals("auto", SourceMode.normalize(""))
        assertEquals("auto", SourceMode.normalize(null))
        assertEquals("auto", SourceMode.normalize("BINANCE"))
        assertEquals("auto", SourceMode.normalize("deno"))
    }

    @Test
    fun `老配置只有 futuresSource 时两边都继承`() {
        val (price, meta) = SourceMode.resolve(null, null, "gate")
        assertEquals("gate", price)
        assertEquals("gate", meta)
    }

    @Test
    fun `新键优先于旧键`() {
        val (price, meta) = SourceMode.resolve("binance", "gate", "auto")
        assertEquals("binance", price)
        assertEquals("gate", meta)
    }

    @Test
    fun `两个新键都缺失时才回落到旧键`() {
        val (price, meta) = SourceMode.resolve("", "", "binance")
        assertEquals("binance", price)
        assertEquals("binance", meta)
    }

    @Test
    fun `只丢一个键时不会把另一个键的值串过来`() {
        // 指标键损坏（缺失）时既不能继承价格源，也不能继承旧键：
        // 否则用户为省流量把价格切到 gate，指标会被带回中继
        val (p1, m1) = SourceMode.resolve("gate", null, "binance")
        assertEquals("gate", p1)
        assertEquals("auto", m1)

        val (p2, m2) = SourceMode.resolve("binance", "", "gate")
        assertEquals("binance", p2)
        assertEquals("auto", m2)

        val (p3, m3) = SourceMode.resolve(null, "gate", "binance")
        assertEquals("auto", p3)
        assertEquals("gate", m3)
    }

    @Test
    fun `什么都没配时用 auto`() {
        val (price, meta) = SourceMode.resolve(null, null, null)
        assertEquals("auto", price)
        assertEquals("auto", meta)
    }

    @Test
    fun `价格是否走中继由源和地址共同决定`() {
        assertTrue(SourceMode.priceViaRelay("auto", true))
        assertTrue(SourceMode.priceViaRelay("binance", true))
        // 选 gate = 不占中继额度，即使配了中继地址
        assertFalse(SourceMode.priceViaRelay("gate", true))
        // 没配地址 = 想走也走不了
        assertFalse(SourceMode.priceViaRelay("auto", false))
        assertFalse(SourceMode.priceViaRelay("binance", false))
    }

    @Test
    fun `指标源与价格源互不影响`() {
        // 典型省钱组合：价格走 Gate 直连，指标仍用币安中继
        assertFalse(SourceMode.priceViaRelay("gate", true))
        assertTrue(SourceMode.metaViaRelay("auto", true))
        assertTrue(SourceMode.metaViaRelay("binance", true))
        assertFalse(SourceMode.metaViaRelay("gate", true))
    }

    @Test
    fun `展示名`() {
        assertEquals("币安", SourceMode.label("binance"))
        assertEquals("Gate.io", SourceMode.label("gate"))
        assertEquals("自动", SourceMode.label("auto"))
        assertEquals("自动", SourceMode.label(""))
    }
}
