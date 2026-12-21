package com.coinsentinel.oss.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 走势线数据装配（[SparkData.bucketize]）：
 * 每一个点都必须落在它真实所属的时间桶里，同一桶保留桶末值，窗口外一律丢弃。
 */
class SparkDataTest {

    private val m1 = 60_000L

    @Test
    fun `K 线按开盘时间对齐到分钟桶`() {
        val nowBucket = 1000L
        // 时间戳都是 60s 的整数倍（币安 1m 开盘时间）
        val rows = listOf(
            (nowBucket - 2) * m1 to 10.0,
            (nowBucket - 1) * m1 to 11.0,
            nowBucket * m1 to 12.0
        )
        val m = SparkData.bucketize(rows, m1, nowBucket, 48)
        assertEquals(3, m.size)
        assertEquals(10f, m[nowBucket - 2]!!, 0f)
        assertEquals(12f, m[nowBucket]!!, 0f)
    }

    @Test
    fun `同一桶多根 K 线取最后一根收盘价_与输入顺序无关`() {
        val nowBucket = 1000L
        // 15 分钟桶里塞进 3 根 5m 收盘，故意乱序给出
        val base = nowBucket * m1
        val rows = listOf(
            base + 10_000L to 13.0,
            base + 0L to 11.0,
            base + 5_000L to 12.0
        )
        val m = SparkData.bucketize(rows, m1, nowBucket, 48)
        assertEquals(1, m.size)
        assertEquals("必须取时间最晚那根的 13.0", 13f, m[nowBucket]!!, 0f)
    }

    @Test
    fun `秒级采样按分钟聚桶_桶内保留最后一条`() {
        val nowBucket = 1000L
        val base = nowBucket * m1
        val rows = listOf(
            base + 1_000 to 100.0,
            base + 30_000 to 101.0,
            base + 59_000 to 102.0
        )
        val m = SparkData.bucketize(rows, m1, nowBucket, 48)
        assertEquals(102f, m[nowBucket]!!, 0f)
    }

    @Test
    fun `窗口外的旧数据被丢弃_只保留最近 48 个桶`() {
        val nowBucket = 1000L
        val rows = listOf(
            (nowBucket - 48) * m1 to 9.0,   // 比最左槽还早一桶
            (nowBucket - 47) * m1 to 10.0,  // 恰好最左槽
            (nowBucket + 1) * m1 to 20.0    // 未来桶
        )
        val m = SparkData.bucketize(rows, m1, nowBucket, 48)
        assertFalse(m.containsKey(nowBucket - 48))
        assertFalse("未来桶不能画出来", m.containsKey(nowBucket + 1))
        assertEquals(10f, m[nowBucket - 47]!!, 0f)
    }

    @Test
    fun `非法价格与非法时间戳被丢弃`() {
        val nowBucket = 1000L
        val rows = listOf(
            0L to 10.0,
            -1L to 10.0,
            nowBucket * m1 to Double.NaN,
            (nowBucket - 1) * m1 to 0.0,
            (nowBucket - 2) * m1 to -5.0,
            (nowBucket - 3) * m1 to Double.POSITIVE_INFINITY,
            (nowBucket - 4) * m1 to 12.0
        )
        val m = SparkData.bucketize(rows, m1, nowBucket, 48)
        assertEquals(1, m.size)
        assertEquals(12f, m[nowBucket - 4]!!, 0f)
    }

    @Test
    fun `非法间隔或点数返回空表_不抛异常`() {
        assertTrue(SparkData.bucketize(listOf(1000L to 1.0), 0L, 10L, 48).isEmpty())
        assertTrue(SparkData.bucketize(listOf(1000L to 1.0), -5L, 10L, 48).isEmpty())
        assertTrue(SparkData.bucketize(listOf(1000L to 1.0), m1, 10L, 0).isEmpty())
    }

    @Test
    fun `2 小时周期按 7200 秒对齐`() {
        val m2h = 7_200_000L
        val nowBucket = 300L
        // 2h K 线开盘时间都是 7200s 的整数倍
        val rows = listOf(
            (nowBucket - 1) * m2h to 50.0,
            nowBucket * m2h to 51.0
        )
        val m = SparkData.bucketize(rows, m2h, nowBucket, 48)
        assertEquals(2, m.size)
        assertEquals(50f, m[nowBucket - 1]!!, 0f)
        assertEquals(51f, m[nowBucket]!!, 0f)
    }
}
