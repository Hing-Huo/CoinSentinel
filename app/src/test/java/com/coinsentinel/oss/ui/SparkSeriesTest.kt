package com.coinsentinel.oss.ui

import com.coinsentinel.oss.data.SparkInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 迷你走势线的槽位对齐。
 *
 * 这张图最容易出的错是「横轴没有时间含义」：只有 2 个采样点却被拉伸到整宽，
 * 3 秒的波动看起来像 48 分钟的趋势；或者中间缺了几小时，两点之间被一条直线连起来，
 * 凭空造出一段不存在的行情。槽位语义必须由单测钉住。
 */
class SparkSeriesTest {

    private fun series(
        intervalMs: Long,
        vararg pairs: Pair<Long, Float>
    ): MarketAdapter.SparkSeries = MarketAdapter.SparkSeries().apply {
        this.intervalMs = intervalMs
        for ((b, p) in pairs) points[b] = p
    }

    @Test
    fun `只有一个桶时只占最后一槽`() {
        val v = series(60_000L, 1000L to 1f).slots(1000L)
        assertEquals(MarketAdapter.SPARK_POINTS, v.size)
        assertEquals(1f, v.last(), 0f)
        // 其余槽必须是 NaN：写成 0 会被当成一个真实价格画进去，整条线瞬间掉到底
        for (i in 0 until v.size - 1) assertTrue("槽 $i 应为空", v[i].isNaN())
    }

    @Test
    fun `两个桶落在最后两槽`() {
        val v = series(60_000L, 1000L to 1f, 1001L to 2f).slots(1001L)
        assertEquals(1f, v[v.size - 2], 0f)
        assertEquals(2f, v.last(), 0f)
    }

    @Test
    fun `满窗时最左最早、最右最新`() {
        val n = MarketAdapter.SPARK_POINTS
        val s = series(60_000L)
        for (i in 0 until n) s.points[i.toLong()] = i.toFloat()
        val v = s.slots((n - 1).toLong())
        assertEquals(0f, v.first(), 0f)
        assertEquals((n - 1).toFloat(), v.last(), 0f)
        // 单调递增：方向画反、或者槽位索引算反，这里会立刻失败
        for (i in 1 until n) assertTrue("槽 $i 应大于前一槽", v[i] > v[i - 1])
    }

    @Test
    fun `超出窗口的旧桶被裁掉`() {
        val s = series(60_000L, -1L to 9f, 47L to 1f)
        s.trim(47L)
        assertFalse("窗口外的桶应被裁掉", s.points.containsKey(-1L))
        assertTrue("窗口内的桶必须保留", s.points.containsKey(47L))
    }

    @Test
    fun `中间缺桶留空而不是把两点连起来`() {
        val s = series(60_000L, 10L to 1f, 14L to 2f)
        val v = s.slots(14L)
        val first = MarketAdapter.SPARK_POINTS - 1 - (14 - 10)
        assertEquals(1f, v[first], 0f)
        assertEquals(2f, v.last(), 0f)
        for (i in first + 1 until v.size - 1) assertTrue("缺桶 $i 应为空", v[i].isNaN())
    }

    @Test
    fun `未来桶不会越界`() {
        val v = series(60_000L, 20L to 5f).slots(10L)
        assertTrue("比当前桶更晚的数据不该画出来", v.all { it.isNaN() })
    }

    // ---- 权威数据重铺 / 本地兜底（v2.12.1：走势线必须反映真实走线） ----

    @Test
    fun `replaceWith 用 K 线收盘价覆盖历史桶_只保留当前桶的实时价`() {
        // 旧实现 putIfAbsent：本地任意时刻的采样点占住桶后，K 线真实收盘价永远进不来
        val s = series(60_000L, 100L to 9f, 101L to 8f, 102L to 7f)
        s.replaceWith(mapOf(100L to 1f, 101L to 2f, 102L to 3f), nowBucket = 102L)
        assertEquals(1f, s.points[100L]!!, 0f)
        assertEquals(2f, s.points[101L]!!, 0f)
        // 当前桶已有实时价 7f，比 K 线更新 → 保留
        assertEquals(7f, s.points[102L]!!, 0f)
    }

    @Test
    fun `replaceWith 换桶后旧的实时点被真实收盘价取代`() {
        val s = series(60_000L, 100L to 9f)
        // 当前桶已滚到 101：100 桶的实时点 9f 不再享受「当前桶」豁免
        s.replaceWith(mapOf(100L to 1f, 101L to 2f), nowBucket = 101L)
        assertEquals("上一桶必须用交易所收盘价 1f，而不是当时的实时采样 9f", 1f, s.points[100L]!!, 0f)
        assertEquals(2f, s.points[101L]!!, 0f)
    }

    @Test
    fun `replaceWith 丢掉窗口外旧桶与 K 线里没有的桶`() {
        val s = series(60_000L, 47L to 5f, 48L to 6f)
        s.replaceWith(mapOf(47L to 1f, 50L to 2f), nowBucket = 95L)
        assertFalse("窗口外的旧桶要清掉", s.points.containsKey(47L))
        assertFalse("K 线没有、也不是当前桶的旧值要清掉", s.points.containsKey(48L))
        assertEquals(2f, s.points[50L]!!, 0f)
    }

    @Test
    fun `fillMissing 只补空槽_不覆盖已有权威点`() {
        val s = series(60_000L, 100L to 5f)
        s.fillMissing(mapOf(100L to 1f, 99L to 2f), nowBucket = 100L)
        assertEquals("已有桶不能被本地兜底覆盖", 5f, s.points[100L]!!, 0f)
        assertEquals("空槽用本地真实采样补上", 2f, s.points[99L]!!, 0f)
    }

    @Test
    fun `空序列 replaceWith 后槽位只落在 K 线覆盖的桶`() {
        val s = MarketAdapter.SparkSeries().apply { intervalMs = 60_000L }
        s.replaceWith(mapOf(98L to 1f, 99L to 2f), nowBucket = 100L)
        val v = s.slots(100L)
        val n = MarketAdapter.SPARK_POINTS
        assertEquals(1f, v[n - 3], 0f)
        assertEquals(2f, v[n - 2], 0f)
        assertTrue("当前桶没有实时价也没有 K 线 → 必须是空槽，不能编一个点", v[n - 1].isNaN())
    }

    // ---- 间隔白名单 ----

    @Test
    fun `合法间隔原样返回`() {
        for (v in SparkInterval.VALUES) {
            assertEquals(v, SparkInterval.normalize(v))
        }
    }

    @Test
    fun `非法间隔夹到最近的合法值`() {
        // 400 秒不是 300 的整数倍：桶边界和 5m 柱边界对不齐，会造出假空槽
        assertEquals(300, SparkInterval.normalize(400))
        assertEquals(900, SparkInterval.normalize(1000))
        assertEquals(7200, SparkInterval.normalize(999_999))
        // 0 / 负数（配置被改坏）退回默认，不能让间隔变成 0 导致除零
        assertEquals(SparkInterval.DEFAULT, SparkInterval.normalize(0))
        assertEquals(SparkInterval.DEFAULT, SparkInterval.normalize(-5))
    }

    // ---- 周期标签与切换（v2.12.0：行情卡周期 chip） ----

    @Test
    fun `标签数组与取值数组一一对应且不越界`() {
        assertEquals(SparkInterval.VALUES.size, SparkInterval.LABELS.size)
        assertEquals(SparkInterval.VALUES.size, SparkInterval.SHORT_LABELS.size)
        for (i in SparkInterval.VALUES.indices) {
            assertEquals(SparkInterval.LABELS[i], SparkInterval.label(SparkInterval.VALUES[i]))
            assertEquals(SparkInterval.SHORT_LABELS[i], SparkInterval.shortLabel(SparkInterval.VALUES[i]))
        }
    }

    @Test
    fun `紧凑标签明确写出分钟数`() {
        assertEquals("1s", SparkInterval.shortLabel(1))
        assertEquals("1m", SparkInterval.shortLabel(60))
        assertEquals("5m", SparkInterval.shortLabel(300))
        assertEquals("15m", SparkInterval.shortLabel(900))
        assertEquals("30m", SparkInterval.shortLabel(1800))
        assertEquals("2h", SparkInterval.shortLabel(7200))
        // 非法值先夹回合法档位，绝不抛越界
        assertEquals("5m", SparkInterval.shortLabel(400))
        assertEquals("1m", SparkInterval.shortLabel(0))
    }

    @Test
    fun `next 按顺序循环切到下一档`() {
        assertEquals(60, SparkInterval.next(1))
        assertEquals(300, SparkInterval.next(60))
        assertEquals(900, SparkInterval.next(300))
        assertEquals(1800, SparkInterval.next(900))
        assertEquals(7200, SparkInterval.next(1800))
        assertEquals(1, SparkInterval.next(7200))
        // 连续切一圈回到原点
        var cur = SparkInterval.DEFAULT
        repeat(SparkInterval.VALUES.size) { cur = SparkInterval.next(cur) }
        assertEquals(SparkInterval.DEFAULT, cur)
    }
}
