package com.coinsentinel.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 情感标签的纯函数口径（[EventsPage.sentimentLabel] / [EventsPage.sentimentColor]）。
 *
 * 事件页与存档页共用这两个函数，所以这里钉住的既是显示格式，也是「两页一致」的前提：
 *  - 格式：`利好 +2` / `利空 -3` / `中性`（验收口径）；
 *  - 颜色：利好 #34C759 / 利空 #FF3B30 / 中性 #8E8E93（纯 Int，单测可直接断言）；
 *  - 主标的：`sentiment_targets` 含 BTC / BNB 时前缀 `BTC·` / `BNB·` / `BTC·BNB·`；
 *  - chip：情感键 ↔ 情感取值的双向映射，筛不到 / 点不亮都靠它。
 */
class EventSentimentLabelTest {

    // ---------------- 标签格式 ----------------

    @Test
    fun `利好与利空带符号分且取绝对值`() {
        assertEquals("利好 +2", EventsPage.sentimentLabel("bullish", 2, emptyList()))
        assertEquals("利空 -3", EventsPage.sentimentLabel("bearish", -3, emptyList()))
        // 服务端脏数据（情感与分数符号不一致）以情感为准，符号跟随情感
        assertEquals("利好 +2", EventsPage.sentimentLabel("bullish", -2, emptyList()))
        assertEquals("利空 -2", EventsPage.sentimentLabel("bearish", 2, emptyList()))
        // 0 分不显示分数：`利好 +0` 既难看又没有信息
        assertEquals("利好", EventsPage.sentimentLabel("bullish", 0, emptyList()))
        assertEquals("利空", EventsPage.sentimentLabel("bearish", 0, emptyList()))
    }

    @Test
    fun `中性永远不带分数`() {
        assertEquals("中性", EventsPage.sentimentLabel("neutral", 0, emptyList()))
        assertEquals("中性", EventsPage.sentimentLabel("neutral", 3, emptyList()))
        assertEquals("中性", EventsPage.sentimentLabel("neutral", -3, emptyList()))
        // 非法情感按中性渲染
        assertEquals("中性", EventsPage.sentimentLabel("STRONG_BUY", 3, emptyList()))
        assertEquals("中性", EventsPage.sentimentLabel("", 0, emptyList()))
    }

    @Test
    fun `评分越界被收敛到正负三`() {
        assertEquals("利好 +3", EventsPage.sentimentLabel("bullish", 99, emptyList()))
        assertEquals("利空 -3", EventsPage.sentimentLabel("bearish", -99, emptyList()))
    }

    // ---------------- 主标的前缀 ----------------

    @Test
    fun `BTC 与 BNB 生成固定顺序的前缀`() {
        assertEquals("", EventsPage.sentimentTargetPrefix(emptyList()))
        assertEquals("", EventsPage.sentimentTargetPrefix(listOf("ETH", "SOL")))
        assertEquals("BTC·", EventsPage.sentimentTargetPrefix(listOf("BTC")))
        assertEquals("BNB·", EventsPage.sentimentTargetPrefix(listOf("BNB")))
        // 两者都有：固定 BTC 在前，与 targets 原始顺序无关（避免前缀随采集顺序抖动）
        assertEquals("BTC·BNB·", EventsPage.sentimentTargetPrefix(listOf("BTC", "BNB")))
        assertEquals("BTC·BNB·", EventsPage.sentimentTargetPrefix(listOf("BNB", "BTC")))
        // 大小写与空白不影响
        assertEquals("BTC·BNB·", EventsPage.sentimentTargetPrefix(listOf(" btc ", "Bnb")))
    }

    @Test
    fun `主标的与情感组合后的完整标签`() {
        assertEquals("BTC·利空 -3", EventsPage.sentimentLabel("bearish", -3, listOf("BTC")))
        assertEquals("BNB·利好 +1", EventsPage.sentimentLabel("bullish", 1, listOf("BNB")))
        assertEquals(
            "BTC·BNB·利好 +2",
            EventsPage.sentimentLabel("bullish", 2, listOf("BTC", "BNB"))
        )
        // 非主流标的只影响前缀（不会加前缀）
        assertEquals("利好 +2", EventsPage.sentimentLabel("bullish", 2, listOf("ETH")))
        assertEquals("中性", EventsPage.sentimentLabel("neutral", 0, listOf("ETH")))
    }

    @Test
    fun `只有 BTC 与 BNB 会被金色加粗`() {
        val targets = listOf("BTC", "BNB")
        assertTrue(EventsPage.isPrimaryTarget("BTC", targets))
        assertTrue(EventsPage.isPrimaryTarget("BNB", targets))
        assertTrue(EventsPage.isPrimaryTarget(" btc ", targets))
        // 山寨币即使出现在 targets 里也不特殊处理
        assertFalse(EventsPage.isPrimaryTarget("ETH", listOf("ETH")))
        assertFalse(EventsPage.isPrimaryTarget("SOL", targets))
        // 不在 targets 里的 BTC 不加粗：加粗代表「服务端把这条归到 BTC」
        assertFalse(EventsPage.isPrimaryTarget("BTC", listOf("BNB")))
        assertFalse(EventsPage.isPrimaryTarget("BTC", emptyList()))
        // WBTC 不是 BTC（前缀匹配会误伤）
        assertFalse(EventsPage.isPrimaryTarget("WBTC", targets))
    }

    // ---------------- 颜色 ----------------

    @Test
    fun `三种情感的颜色值固定`() {
        assertEquals(0xFF34C759.toInt(), EventsPage.sentimentColor("bullish"))
        assertEquals(0xFFFF3B30.toInt(), EventsPage.sentimentColor("bearish"))
        assertEquals(0xFF8E8E93.toInt(), EventsPage.sentimentColor("neutral"))
        // 非法值走中性灰，不能返回 0（透明 → 第二行直接看不见）
        assertEquals(0xFF8E8E93.toInt(), EventsPage.sentimentColor("STRONG_BUY"))
        assertEquals(0xFF8E8E93.toInt(), EventsPage.sentimentColor(""))
    }

    // ---------------- chip 键映射 ----------------

    @Test
    fun `情感 chip 键与取值双向映射`() {
        assertEquals("bullish", EventsPage.sentimentOfKey(EventsPage.FILTER_SENT_BULL))
        assertEquals("bearish", EventsPage.sentimentOfKey(EventsPage.FILTER_SENT_BEAR))
        assertNull(EventsPage.sentimentOfKey("news"))
        assertNull(EventsPage.sentimentOfKey(EventsPage.FILTER_ALL))

        assertEquals(EventsPage.FILTER_SENT_BULL, EventsPage.sentimentKey("bullish"))
        assertEquals(EventsPage.FILTER_SENT_BEAR, EventsPage.sentimentKey("BEARISH"))
        // 中性 / null 不点亮任何情感 chip
        assertEquals("", EventsPage.sentimentKey("neutral"))
        assertEquals("", EventsPage.sentimentKey(null))
        assertEquals("", EventsPage.sentimentKey(""))

        assertTrue(EventsPage.isSentimentKey(EventsPage.FILTER_SENT_BULL))
        assertTrue(EventsPage.isSentimentKey(EventsPage.FILTER_SENT_BEAR))
        assertFalse(EventsPage.isSentimentKey("news"))
        assertFalse(EventsPage.isSentimentKey(EventsPage.FILTER_ALL))

        // 状态行文案
        assertEquals("利好", EventsPage.sentimentBucketLabel("bullish"))
        assertEquals("利空", EventsPage.sentimentBucketLabel("bearish"))
        assertEquals("中性", EventsPage.sentimentBucketLabel("neutral"))
    }

    @Test
    fun `情感筛选键与频道桶键不冲突`() {
        val buckets = setOf(
            EventsPage.FILTER_ALL, "listing", "delisting", "news", "flash", "korea", "other"
        )
        assertFalse(buckets.contains(EventsPage.FILTER_SENT_BULL))
        assertFalse(buckets.contains(EventsPage.FILTER_SENT_BEAR))
        // 反向：channelLabel / bucketOf 的返回值也不能被误判成情感键
        assertFalse(EventsPage.isSentimentKey(EventsPage.bucketOf("listing", 1)))
        assertFalse(EventsPage.isSentimentKey(EventsPage.bucketOf("main", 0)))
    }
}