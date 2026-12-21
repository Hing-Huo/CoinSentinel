package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * D4 回归：合约 WS 的**直连回落**路径必须带 `/market` 前缀。
 *
 * 这个 bug 不会报错也不会崩溃，只是「连上了但永远没行情」，黑盒测试极难发现：
 * 币安握手照回 101，之后零字节。所以把路由常量本身钉住，改回去就红。
 *
 * 走中继时不经过 FUTURES_HOSTS（服务端按流名分流），现货没有路由拆分，
 * 两条都要断言，防止「顺手把现货也加上前缀」这种对称误改。
 */
class BinanceSocketRouteTest {

    /** companion 里的 private val 可能落在外部类（static）或 Companion 实例上，两处都找。 */
    private fun hosts(name: String): List<String> {
        for (c in listOf(BinanceSocket::class.java, BinanceSocket.Companion::class.java)) {
            for (f in c.declaredFields) {
                if (f.name != name) continue
                f.isAccessible = true
                val target = if (Modifier.isStatic(f.modifiers)) null else BinanceSocket.Companion
                @Suppress("UNCHECKED_CAST")
                return f.get(target) as List<String>
            }
        }
        throw AssertionError("未找到字段 $name；若源码结构已变，请同步更新本测试")
    }

    @Test
    fun `合约直连三条线路都必须走 market 前缀`() {
        val hs = hosts("FUTURES_HOSTS")
        assertEquals(3, hs.size)
        hs.forEach {
            assertTrue("合约直连缺 /market：$it", it.contains("/market/stream?streams="))
            assertTrue("合约直连必须仍是 fstream：$it", it.startsWith("wss://fstream.binance.com"))
        }
    }

    @Test
    fun `路由前缀只定义一处且直连与回落共用`() {
        assertEquals("/market/stream?streams=", RelayRouter.FUTURES_WS_ROUTE)
        hosts("FUTURES_HOSTS").forEach {
            assertTrue("合约 host 未复用统一常量：$it",
                it.endsWith(RelayRouter.FUTURES_WS_ROUTE))
        }
    }

    @Test
    fun `现货直连不能被误加 market 前缀`() {
        val hs = hosts("SPOT_HOSTS")
        assertEquals(3, hs.size)
        hs.forEach {
            assertTrue("现货不该有 /market：$it", !it.contains("/market/"))
        }
    }
}
