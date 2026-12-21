package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 静默通知 ID 分配的并发安全测试。
 *
 * 背景：原来 `Notifier.showRaw` 里的 `alertSeq++` 是普通 Int 的读-改-写，
 * 而 showRaw 会从 OkHttp 行情线程和主线程并发进入。
 * 两个线程可能算出同一个 ID，`nm.notify` 同 ID 是覆盖 →
 * 同一波行情里两条告警平白丢一条（历史里有，通知栏看不到）。
 */
class AlertIdSeqTest {

    @Test
    fun `按序轮转`() {
        val seq = AlertIdSeq(2000, 6)
        assertEquals(2001, seq.next())
        assertEquals(2002, seq.next())
        assertEquals(2003, seq.next())
        assertEquals(2004, seq.next())
        assertEquals(2005, seq.next())
        // 走到末尾回到起点
        assertEquals(2000, seq.next())
        assertEquals(2001, seq.next())
    }

    @Test
    fun `单槽位`() {
        val seq = AlertIdSeq(2000, 1)
        assertEquals(2000, seq.next())
        assertEquals(2000, seq.next())
    }

    @Test
    fun `槽位数为零必须报错`() {
        var threw = false
        try {
            AlertIdSeq(2000, 0)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("count<=0 应该抛 IllegalArgumentException", threw)
    }

    /**
     * 核心回归：并发分配不能拿到重复 ID。
     *
     * 16 个线程各取 200 次，共 3200 次分配。
     * 旧实现（普通 Int 自增）在这里必然出现重复——
     * 典型的 read-modify-write 竞争，线程数越多越容易撞。
     *
     * 关键：槽位必须开得够大（这里 4096）。
     * 线上是 6 个槽位轮转，3200 次分配绕圈重复是**设计如此**，
     * 那样测不出原子性——必须让分配次数远小于槽位数，
     * 「重复」才只可能来自竞争。
     */
    @Test
    fun `并发分配不产生重复 ID`() {
        val threads = 16
        val perThread = 200
        val total = threads * perThread

        val seq = AlertIdSeq(2000, 4096)
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val seen = java.util.concurrent.ConcurrentHashMap<Int, AtomicInteger>()
        val dupCount = AtomicInteger(0)

        try {
            val futures = (0 until threads).map {
                pool.submit {
                    start.await()
                    repeat(perThread) {
                        val id = seq.next()
                        val prev = seen.putIfAbsent(id, AtomicInteger(1))
                        if (prev != null) {
                            prev.incrementAndGet()
                            dupCount.incrementAndGet()
                        }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals("并发分配出现了重复 ID", 0, dupCount.get())
        assertEquals("分配的 ID 数不对", total, seen.size)
    }

    /**
     * 6 槽位轮转下，各槽位使用次数应当大致均匀。
     *
     * 旧实现的竞态会造成分布倾斜：某些号被反复塞给同一个线程，
     * 而另一些号几乎没人拿到。这里断言每个号都被用到，
     * 且使用次数的极差在合理范围内。
     */
    @Test
    fun `并发下各槽位使用次数大致均匀`() {
        val threads = 8
        val perThread = 100
        val seq = AlertIdSeq(2000, 6)
        val pool = Executors.newFixedThreadPool(threads)
        val counts = java.util.concurrent.ConcurrentHashMap<Int, AtomicInteger>()

        try {
            val fs = (0 until threads).map {
                pool.submit {
                    repeat(perThread) {
                        val id = seq.next()
                        counts.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
                    }
                }
            }
            fs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals("6 个槽位都应被用到", 6, counts.size)
        val vals = counts.values.map { it.get() }
        val max = vals.max()
        val min = vals.min()
        // 800 次分到 6 个槽位，理想是 133/134 次。
        // 允许一定倾斜，但不能出现「一个号吃掉一大半」的情况。
        assertTrue("分布过度倾斜 max=$max min=$min", max - min < 40)
    }

    /**
     * 并发下最终游标必须仍然落在合法区间内。
     * CAS 循环如果写错（比如 base 算错），会出现越界 ID。
     */
    @Test
    fun `并发后游标仍在合法区间`() {
        val seq = AlertIdSeq(2000, 6)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val fs = (0 until 8).map {
                pool.submit { repeat(500) { seq.next() } }
            }
            fs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val cur = seq.peek()
        assertTrue("游标越界: $cur", cur in 2000..2005)
    }
}
