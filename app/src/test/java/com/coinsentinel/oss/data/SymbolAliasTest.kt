package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class SymbolAliasTest {

    @Before
    fun reset() {
        SymbolAlias.clear()
    }

    @Test
    fun `默认不加 1000 前缀`() {
        assertEquals("PEPEUSDT", SymbolAlias.futures("pepeusdt"))
        assertEquals(false, SymbolAlias.has("PEPEUSDT"))
    }

    @Test
    fun `标记后使用 1000 前缀并能还原`() {
        SymbolAlias.markNeeds1000("pepeusdt")
        assertEquals("1000PEPEUSDT", SymbolAlias.futures("PEPEUSDT"))
        assertEquals("PEPEUSDT", SymbolAlias.toUserSymbol("1000PEPEUSDT"))
    }

    @Test
    fun `原生 1000 开头的币不会被误还原`() {
        // 用户直接加的 1000SATSUSDT 是真实名字，不能剥成 SATSUSDT
        assertEquals("1000SATSUSDT", SymbolAlias.toUserSymbol("1000SATSUSDT"))
    }

    @Test
    fun `BTC 这类正常符号透传`() {
        assertEquals("BTCUSDT", SymbolAlias.futures("BTCUSDT"))
        assertEquals("BTCUSDT", SymbolAlias.toUserSymbol("BTCUSDT"))
    }

    @Test
    fun `误判可以撤销，不会把该币永久毒住`() {
        // 学习是单向的：某轮网络抖动把正常币误判成需要 1000 前缀后，
        // 会一直用不存在的符号请求，该币合约价永久为空且没有提示
        SymbolAlias.markNeeds1000("btcusdt")
        assertEquals("1000BTCUSDT", SymbolAlias.futures("BTCUSDT"))
        SymbolAlias.unmark("btcusdt")
        assertEquals("BTCUSDT", SymbolAlias.futures("BTCUSDT"))
        assertEquals(false, SymbolAlias.has("BTCUSDT"))
    }

    @Test
    fun `学习结果通过钩子落盘，重启后能恢复`() {
        var saved: Set<String> = emptySet()
        SymbolAlias.attachPersistence { saved = it }

        SymbolAlias.markNeeds1000("pepeusdt")
        SymbolAlias.markNeeds1000("pepeusdt") // 重复标记不应再触发写盘
        assertEquals(setOf("PEPEUSDT"), saved)

        SymbolAlias.unmark("PEPEUSDT")
        assertEquals(emptySet<String>(), saved)

        // 模拟重启：清空内存后按落盘内容恢复
        SymbolAlias.clear()
        SymbolAlias.markNeeds1000("PEPEUSDT")
        assertEquals("1000PEPEUSDT", SymbolAlias.futures("PEPEUSDT"))
    }

    @Test
    fun `attach 时已有的学习成果立即落盘`() {
        // 现实顺序是「先读盘恢复 → 再 attach」；反过来时（先学习后 attach）
        // 也不能等下一次变更才写，否则那批成果会丢
        SymbolAlias.markNeeds1000("bonkusdt")
        var saved: Set<String> = emptySet()
        SymbolAlias.attachPersistence { saved = it }
        assertEquals(setOf("BONKUSDT"), saved)
    }
}
