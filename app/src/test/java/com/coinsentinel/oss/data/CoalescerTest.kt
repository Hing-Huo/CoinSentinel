package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 合并队列的「入队 + 只排一次刷新」语义。
 *
 * 关键回归：`add` 返回 false 时，调用方**不会**再排刷新，
 * 所以此时队列必须真的已经排过一轮——否则这批数据要等下一条（可能几小时后）才被带走。
 */
class CoalescerTest {

    @Test
    fun `同一轮的后续入队不重复排程`() {
        val c = Coalescer<String, Int>()
        assertTrue(c.add("BTC", 1))
        assertFalse(c.add("BTC", 2))
        assertFalse(c.add("ETH", 3))
        assertTrue("说不排程就必须真的已排程", c.isArmed())
        assertEquals(3, c.size())
    }

    @Test
    fun `取走后重新允许排程`() {
        // 旧实现的问题就在这一步：取空与复位标志分成两步，
        // 中间到达的元素会看到「已排程」而永远等不到分发
        val c = Coalescer<String, Int>()
        assertTrue(c.add("BTC", 1))
        val b = c.drain()
        assertEquals(1, b.size)
        assertEquals(listOf(1), b[0].second)
        assertFalse(c.isArmed())
        assertEquals(0, c.size())
        assertTrue("取空之后必须能重新排", c.add("BTC", 2))
    }

    @Test
    fun `合并规则由调用方决定`() {
        // 大单的规则是「同价同向只留最新数量」，容量 4 的 list 里不该出现重复档位
        val c = Coalescer<String, Pair<Double, Int>>(
            merge = { list, v ->
                val idx = list.indexOfFirst { it.first == v.first }
                if (idx >= 0) list[idx] = v else list.add(v)
            }
        )
        c.add("BTC", 100.0 to 1)
        c.add("BTC", 100.0 to 2)
        c.add("BTC", 101.0 to 3)
        val out = c.drain()
        assertEquals(1, out.size)
        assertEquals(listOf(100.0 to 2, 101.0 to 3), out[0].second)
    }

    @Test
    fun `清空后条数与排程状态归零`() {
        val c = Coalescer<String, Int>()
        c.add("BTC", 1)
        c.add("ETH", 2)
        c.clear()
        assertEquals(0, c.size())
        assertFalse(c.isArmed())
        assertTrue(c.drain().isEmpty())
    }

    @Test
    fun `并发入队一条都不丢`() {
        val c = Coalescer<String, Int>()
        val threads = 4
        val per = 500
        val ts = (0 until threads).map { t ->
            Thread {
                repeat(per) { i -> c.add("k" + (i % 7), t * per + i) }
            }
        }
        ts.forEach { it.start() }
        ts.forEach { it.join() }

        var got = 0
        while (true) {
            val batch = c.drain()
            if (batch.isEmpty()) break
            got += batch.sumOf { it.second.size }
        }
        assertEquals("4 线程各 500 条，drain 合计必须正好 2000", threads * per, got)
        assertFalse(c.isArmed())
    }
}
