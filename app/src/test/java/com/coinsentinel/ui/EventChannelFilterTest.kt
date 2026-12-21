package com.coinsentinel.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 事件页频道分桶口径（plan 3.1 T5 行为规定 8，**唯一口径**）。
 *
 * 这层映射是事件页与服务端频道名之间唯一的翻译：
 *  - 事件页只取一次 `EventStore.query(null, null, LIMIT)`，其后全靠 [EventsPage.bucketOf]
 *    在内存里过滤；本地窗口里没有目标频道时，按频道向服务端补拉一次（见 EventsPage.channelsFor）；
 *  - 六个 chip（全部 / 上新 / 下架 / 新闻 / 快讯 / 韩国）直接对应这里的六个返回值，
 *    映射改错时用户看到的是「上新里混进快讯」「新闻页全空」这类静默错误，
 *    不会崩溃也不会报错，所以必须逐分支锁住；
 *  - 列表第二行的中文名走 [EventsPage.channelLabel]，按原始 channel 展开
 *    （bucket 会把 tier2/pricechange 压成「快讯」，不能拿来做展示文案）。
 */
class EventChannelFilterTest {

    private val allBuckets = setOf("listing", "delisting", "news", "flash", "korea", "other")

    @Test
    fun `listing 频道独立成桶`() {
        assertEquals("listing", EventsPage.bucketOf("listing", 0))
        assertEquals("listing", EventsPage.bucketOf("listing", 1))
        assertEquals("listing", EventsPage.bucketOf("listing", 9))
    }

    @Test
    fun `delisting 频道独立成桶`() {
        assertEquals("delisting", EventsPage.bucketOf("delisting", 0))
        assertEquals("delisting", EventsPage.bucketOf("delisting", 7))
    }

    @Test
    fun `binance 频道按重要度拆成上新与快讯`() {
        // importance >= 1 才是上新（方程式普通快讯同样走 binance 频道）
        assertEquals("listing", EventsPage.bucketOf("binance", 1))
        assertEquals("listing", EventsPage.bucketOf("binance", 2))
        assertEquals("listing", EventsPage.bucketOf("binance", 100))
        // importance 边界：0 与负数一律是快讯
        assertEquals("flash", EventsPage.bucketOf("binance", 0))
        assertEquals("flash", EventsPage.bucketOf("binance", -1))
        assertEquals("flash", EventsPage.bucketOf("binance", Int.MIN_VALUE))
    }

    @Test
    fun `korea 频道独立成桶`() {
        assertEquals("korea", EventsPage.bucketOf("korea", 0))
        assertEquals("korea", EventsPage.bucketOf("korea", 5))
    }

    @Test
    fun `快讯类频道全部归到 flash`() {
        for (ch in listOf("tier2", "tier3", "alpha", "pricechange", "main")) {
            assertEquals("频道 $ch 应归 flash", "flash", EventsPage.bucketOf(ch, 0))
            // importance 不影响非 binance 频道
            assertEquals("频道 $ch 应归 flash", "flash", EventsPage.bucketOf(ch, 9))
        }
    }

    @Test
    fun `新闻类频道全部归到 news`() {
        for (ch in listOf("news", "maintenance", "api", "activity", "airdrop")) {
            assertEquals("频道 $ch 应归 news", "news", EventsPage.bucketOf(ch, 0))
            assertEquals("频道 $ch 应归 news", "news", EventsPage.bucketOf(ch, 9))
        }
    }

    @Test
    fun `未知或空频道归到 other`() {
        assertEquals("other", EventsPage.bucketOf("", 0))
        assertEquals("other", EventsPage.bucketOf("   ", 3))
        assertEquals("other", EventsPage.bucketOf("listing_v2", 1))
        assertEquals("other", EventsPage.bucketOf("unknown", 0))
    }

    @Test
    fun `大小写与首尾空白不影响分桶`() {
        assertEquals("listing", EventsPage.bucketOf(" LISTING ", 0))
        assertEquals("listing", EventsPage.bucketOf("Binance", 1))
        assertEquals("delisting", EventsPage.bucketOf("DELISTING", 0))
        assertEquals("korea", EventsPage.bucketOf("Korea", 0))
        assertEquals("flash", EventsPage.bucketOf(" Main ", 0))
        assertEquals("news", EventsPage.bucketOf("Airdrop", 0))
    }

    @Test
    fun `importance 极值不会越界成新桶`() {
        assertEquals("listing", EventsPage.bucketOf("binance", Int.MAX_VALUE))
        assertEquals("flash", EventsPage.bucketOf("binance", Int.MIN_VALUE))
        assertEquals("flash", EventsPage.bucketOf("tier2", Int.MAX_VALUE))
        assertEquals("news", EventsPage.bucketOf("news", Int.MIN_VALUE))
    }

    @Test
    fun `返回值只在六个桶内（chip 直接拿它做等值比较）`() {
        val inputs = listOf(
            "listing", "delisting", "binance", "korea", "tier2", "tier3", "alpha",
            "pricechange", "main", "news", "maintenance", "api", "activity", "airdrop",
            "", "other", "???"
        )
        for (ch in inputs) {
            for (imp in intArrayOf(Int.MIN_VALUE, -1, 0, 1, Int.MAX_VALUE)) {
                val b = EventsPage.bucketOf(ch, imp)
                assertTrue("channel=$ch importance=$imp 返回了桶外的值 $b", b in allBuckets)
            }
        }
    }

    // ---------------- 列表第二行的频道中文名（channelLabel） ----------------

    /**
     * 这组断言锁的是「显示层」而不是筛选层：bucket 会把 tier2/pricechange/main
     * 都压成「快讯」，于是方程式条目在第二行几乎全显示「快讯」，用户分不清
     * 一条到底是上新、异动还是新闻。channelLabel 必须按**原始 channel** 展开。
     */
    @Test
    fun `channelLabel 按原始 channel 展开为具体中文名`() {
        assertEquals("上新", EventsPage.channelLabel("listing"))
        assertEquals("下架", EventsPage.channelLabel("delisting"))
        assertEquals("新闻", EventsPage.channelLabel("news"))
        assertEquals("维护", EventsPage.channelLabel("maintenance"))
        assertEquals("API", EventsPage.channelLabel("api"))
        assertEquals("活动", EventsPage.channelLabel("activity"))
        assertEquals("空投", EventsPage.channelLabel("airdrop"))
        assertEquals("币安公告", EventsPage.channelLabel("binance"))
        assertEquals("韩所", EventsPage.channelLabel("korea"))
        // 方程式这几个频道同时承载上新与下架：只看 channel 一律写「上新」
        // 曾把「下架 CADUSDT」标成「上新」。现在按标题区分，无标题时给中性「公告」。
        assertEquals("公告", EventsPage.channelLabel("tier2"))
        assertEquals("公告", EventsPage.channelLabel("tier3"))
        assertEquals("公告", EventsPage.channelLabel("alpha"))
        assertEquals("上新", EventsPage.channelLabel("tier3", "Binance Will List XYZ on Spot"))
        assertEquals("下架", EventsPage.channelLabel("tier3", "下架 CADUSDT 永续合约交易对"))
        assertEquals("上新", EventsPage.channelLabel("alpha", "Gate完成迁移并上线 CLEAR"))
        assertEquals("异动", EventsPage.channelLabel("pricechange"))
        assertEquals("异动", EventsPage.channelLabel("oi"))
        assertEquals("异动", EventsPage.channelLabel("major"))
        assertEquals("快讯", EventsPage.channelLabel("main"))
    }

    @Test
    fun `channelLabel 未知与空串兜底快讯`() {
        // 第三方 RSS 的主频道就是快讯类，未知值按快讯处理比「其它」更贴实际
        assertEquals("快讯", EventsPage.channelLabel(""))
        assertEquals("快讯", EventsPage.channelLabel("   "))
        assertEquals("快讯", EventsPage.channelLabel("brand_new_channel"))
    }

    @Test
    fun `channelLabel 大小写与首尾空白不影响映射`() {
        assertEquals("上新", EventsPage.channelLabel(" LISTING "))
        assertEquals("币安公告", EventsPage.channelLabel("Binance"))
        assertEquals("韩所", EventsPage.channelLabel("Korea"))
        assertEquals("异动", EventsPage.channelLabel(" PriceChange "))
        assertEquals("快讯", EventsPage.channelLabel("MAIN"))
    }

    @Test
    fun `bucketLabel 与 chip 文案一致`() {
        assertEquals("全部", EventsPage.bucketLabel("all"))
        assertEquals("上新", EventsPage.bucketLabel("listing"))
        assertEquals("下架", EventsPage.bucketLabel("delisting"))
        assertEquals("新闻", EventsPage.bucketLabel("news"))
        assertEquals("快讯", EventsPage.bucketLabel("flash"))
        assertEquals("韩国", EventsPage.bucketLabel("korea"))
        assertEquals("其它", EventsPage.bucketLabel("other"))
    }
}