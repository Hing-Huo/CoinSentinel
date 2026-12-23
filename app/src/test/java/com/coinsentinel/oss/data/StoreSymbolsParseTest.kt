package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自选币种串的解析规则。
 *
 * 核心钉住一条：**合法的空数组必须保持为空**。
 * 旧实现在解析结果为空时补回默认 4 个币——用户删光币种是明确意图，
 * 重启后「删掉的币自己回来了」，看起来就是数据坏了。
 */
class StoreSymbolsParseTest {

    @Test
    fun `从未保存过时给默认自选`() {
        assertEquals(Store.DEFAULT_SYMBOLS, Store.parseSymbols(null))
    }

    @Test
    fun `合法的空数组保持为空`() {
        assertTrue(Store.parseSymbols("[]").isEmpty())
    }

    @Test
    fun `正常数组按内容解析`() {
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), Store.parseSymbols("""["BTCUSDT","ETHUSDT"]"""))
    }

    @Test
    fun `数组里的空条目被跳过`() {
        assertEquals(
            listOf("BTCUSDT", "ETHUSDT"),
            Store.parseSymbols("""["BTCUSDT","","ETHUSDT"]""")
        )
    }

    @Test
    fun `损坏的串恢复默认而不是空启动`() {
        // 写坏 / 截断的存档：至少给默认自选，保证有行情可看
        assertEquals(Store.DEFAULT_SYMBOLS, Store.parseSymbols("""["BTCUSDT"""))
    }

    @Test
    fun `空串视同损坏恢复默认`() {
        assertEquals(Store.DEFAULT_SYMBOLS, Store.parseSymbols(""))
    }
}