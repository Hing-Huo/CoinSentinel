package com.coinsentinel.oss.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 告警历史的序列化与筛选。
 *
 * 筛选逻辑是纯函数，不碰 SharedPreferences，所以可以在单测里直接验证。
 * 序列化部分重点防两件事：类型标签丢失（老数据兼容）和字段错位。
 */
class AlertHistoryTest {

    private fun rec(
        at: Long,
        symbol: String,
        title: String = "测试",
        price: Double = 100.0,
        kind: AlertHistory.Kind = AlertHistory.Kind.RULE
    ) = AlertHistory.Rec(at, symbol, title, price, kind)

    // ---------- 序列化 ----------

    @Test
    fun `序列化往返不丢字段`() {
        val src = rec(1_700_000_000_000L, "BTCUSDT", "价格向上突破 · 价格 ≥ 65000.00", 65_120.5, AlertHistory.Kind.WALL)
        val back = AlertHistory.Rec.fromJson(src.toJson())
        assertEquals(src, back)
    }

    @Test
    fun `老版本记录没有 kind 字段时按规则处理`() {
        val old = JSONObject().apply {
            put("at", 1_700_000_000_000L)
            put("symbol", "ETHUSDT")
            put("title", "24h 涨幅超过")
            put("price", 3200.0)
        }
        val r = AlertHistory.Rec.fromJson(old)
        assertEquals(AlertHistory.Kind.RULE, r.kind)
        assertEquals("ETHUSDT", r.symbol)
        assertEquals(3200.0, r.price, 1e-9)
    }

    @Test
    fun `未知的类型名降级为规则而不是崩溃`() {
        val o = JSONObject().put("kind", "SOMETHING_NEW").put("symbol", "BTCUSDT")
        assertEquals(AlertHistory.Kind.RULE, AlertHistory.Rec.fromJson(o).kind)
    }

    /**
     * 通知正文必须能持久化。
     *
     * 原来历史只存标题，用户翻回告警详情时看不到当时的 24h 涨跌 / 动量 / 量能 /
     * 持仓变化 / 距高低点 —— 「从历史里查看，看不了完整信息」就是这么来的。
     * 这里锁住多行正文的往返，换行不能丢。
     */
    @Test
    fun `正文往返保留换行与全部内容`() {
        val body = "价格向上突破 · 价格 ≥ 65000.00\n" +
            "现价 65,120.5  ·  24h +3.42%\n" +
            "5 分钟 +0.82% · 量能 2.3× · 持仓 +1.9% · 距高点 0.40%"
        val src = AlertHistory.Rec(
            at = 1_700_000_000_000L,
            symbol = "BTCUSDT",
            title = "价格向上突破 · 价格 ≥ 65000.00",
            price = 65_120.5,
            kind = AlertHistory.Kind.RULE,
            note = body
        )
        val back = AlertHistory.Rec.fromJson(src.toJson())
        assertEquals(body, back.note)
        assertEquals(3, back.note.lines().size)
        assertEquals(src, back)
    }

    @Test
    fun `旧记录没有正文字段时为空串而不是崩溃`() {
        val old = JSONObject().apply {
            put("at", 1_700_000_000_000L)
            put("symbol", "BTCUSDT")
            put("title", "持仓量激增")
            put("price", 80_000.0)
            put("kind", "OI")
        }
        assertEquals("", AlertHistory.Rec.fromJson(old).note)
    }

    @Test
    fun `正文为空时不写入JSON以免撑大存档`() {
        val r = rec(1_700_000_000_000L, "BTCUSDT")
        assertTrue(!r.toJson().has("note"))
    }

    // ---------- 筛选 ----------

    private val sample = listOf(
        rec(3000, "BTCUSDT", kind = AlertHistory.Kind.RULE),
        rec(2000, "ETHUSDT", kind = AlertHistory.Kind.WALL),
        rec(1500, "BTCUSDT", kind = AlertHistory.Kind.WALL),
        rec(1000, "SOLUSDT", kind = AlertHistory.Kind.OI)
    )

    @Test
    fun `不传条件时原样返回`() {
        assertEquals(sample, AlertHistory.filter(sample, null, null))
    }

    @Test
    fun `按类型筛选`() {
        val walls = AlertHistory.filter(sample, AlertHistory.Kind.WALL, null)
        assertEquals(2, walls.size)
        assertTrue(walls.all { it.kind == AlertHistory.Kind.WALL })
    }

    @Test
    fun `按币种筛选`() {
        val btc = AlertHistory.filter(sample, null, "BTCUSDT")
        assertEquals(2, btc.size)
        assertTrue(btc.all { it.symbol == "BTCUSDT" })
    }

    @Test
    fun `类型与币种同时筛选_取交集`() {
        val r = AlertHistory.filter(sample, AlertHistory.Kind.WALL, "BTCUSDT")
        assertEquals(1, r.size)
        assertEquals(1500L, r[0].at)
    }

    @Test
    fun `筛选结果为空时返回空列表`() {
        assertTrue(AlertHistory.filter(sample, AlertHistory.Kind.SYSTEM, null).isEmpty())
        assertTrue(AlertHistory.filter(sample, null, "DOGEUSDT").isEmpty())
    }

    // ---------- 辅助 ----------

    @Test
    fun `币种列表去重且保持最近出现顺序`() {
        assertEquals(listOf("BTCUSDT", "ETHUSDT", "SOLUSDT"), AlertHistory.symbolsOf(sample))
    }

    @Test
    fun `币种列表跳过空字符串`() {
        val withEmpty = listOf(rec(1, ""), rec(2, "BTCUSDT"), rec(3, ""))
        assertEquals(listOf("BTCUSDT"), AlertHistory.symbolsOf(withEmpty))
    }

    @Test
    fun `按类型计数`() {
        assertEquals(1, AlertHistory.countOf(sample, AlertHistory.Kind.RULE))
        assertEquals(2, AlertHistory.countOf(sample, AlertHistory.Kind.WALL))
        assertEquals(0, AlertHistory.countOf(sample, AlertHistory.Kind.SYSTEM))
    }

    // ---------- 大单状态回写 ----------

    private fun wall(
        at: Long,
        wallKey: String,
        kind: AlertHistory.Kind = AlertHistory.Kind.WALL
    ) = AlertHistory.Rec(at, "BTCUSDT", "大额买单 80,000", 80_000.0, kind, "250 BTC ≈ 20,000,000 USDT", wallKey)

    @org.junit.Before
    fun resetHistory() {
        AlertHistory.clear()
    }

    @org.junit.After
    fun clearHistory() {
        AlertHistory.clear()
    }

    @Test
    fun `状态文案_四种大单状态`() {
        val k = "BTCUSDT|B|80000|1700000000000"
        assertEquals("仍在挂单", wall(1, k).wallStateText())
        assertEquals("已撤销", wall(1, k).copy(state = AlertHistory.WALL_CANCELLED).wallStateText())
        assertEquals("已成交", wall(1, k).copy(state = AlertHistory.WALL_FILLED).wallStateText())
        assertEquals("已消失", wall(1, k).copy(state = AlertHistory.WALL_GONE).wallStateText())
        // 非大单不该冒出状态行
        assertEquals("", wall(1, k, AlertHistory.Kind.RULE).wallStateText())
    }

    @Test
    fun `升级前的老大单不显示状态`() {
        // 旧版本落库的记录没有 wallKey，本进程无从知道它最后怎样了。
        // 显示"仍在挂单"会让存档里几十条陈年大单齐刷刷显示"还在挂"，比不显示更误导
        assertEquals("", wall(1, "").wallStateText())
    }

    @Test
    fun `已成交是终态_同价位再挂出来也不翻回仍在挂单`() {
        val k = "BTCUSDT|B|80000|1700000000000"
        AlertHistory.add(wall(100, k))
        assertTrue(AlertHistory.updateWall(k, AlertHistory.WALL_FILLED))
        // 同一价位同金额又挂出一笔：那是新的一笔，不该把已结案的记录改回去
        assertFalse(AlertHistory.updateWall(k, AlertHistory.WALL_ALIVE, 1))
        val rec = AlertHistory.all().first { it.wallKey == k }
        assertEquals(AlertHistory.WALL_FILLED, rec.state)
    }

    @Test
    fun `未知的状态值显示未知而不是仍在挂单`() {
        val k = "BTCUSDT|B|80000|1700000000000"
        assertEquals("未知", wall(1, k).copy(state = 99).wallStateText())
    }

    @Test
    fun `同一价位先后两笔互不相干的大单键值不同`() {
        // 键里必须带首见时刻，否则后一笔的结局会把前一笔的历史状态一起改写
        val k1 = "BTCUSDT|B|80000|1700000000000"
        val k2 = "BTCUSDT|B|80000|1700003600000"
        AlertHistory.add(wall(100, k1))
        AlertHistory.add(wall(200, k2))
        assertTrue(AlertHistory.updateWall(k2, AlertHistory.WALL_CANCELLED))
        val all = AlertHistory.all()
        assertEquals(AlertHistory.WALL_CANCELLED, all.first { it.wallKey == k2 }.state)
        assertEquals(AlertHistory.WALL_ALIVE, all.first { it.wallKey == k1 }.state)
    }

    @Test
    fun `撤单回写只改同键那条大单`() {
        val k = "BTCUSDT|B|80000"
        AlertHistory.add(wall(100, k))
        AlertHistory.add(wall(200, "BTCUSDT|B|81000"))

        assertTrue(AlertHistory.updateWall(k, AlertHistory.WALL_CANCELLED))
        val all = AlertHistory.all()
        assertEquals(AlertHistory.WALL_CANCELLED, all.first { it.wallKey == k }.state)
        assertEquals(AlertHistory.WALL_ALIVE, all.first { it.wallKey == "BTCUSDT|B|81000" }.state)
    }

    @Test
    fun `同一堵墙的多条历史一起改状态`() {
        // 首报 + "已挂 3 小时"里程碑，键相同；只改一条会让用户看到自相矛盾的状态
        val k = "BTCUSDT|B|80000"
        AlertHistory.add(wall(300, k))
        AlertHistory.add(wall(100, k))

        assertTrue(AlertHistory.updateWall(k, AlertHistory.WALL_FILLED))
        val mine = AlertHistory.all().filter { it.wallKey == k }
        assertEquals(2, mine.size)
        assertTrue(mine.all { it.state == AlertHistory.WALL_FILLED })
    }

    @Test
    fun `重挂次数写进历史详情`() {
        val k = "BTCUSDT|B|80000"
        AlertHistory.add(wall(100, k))
        assertTrue(AlertHistory.updateWall(k, AlertHistory.WALL_ALIVE, 4))
        assertEquals(4, AlertHistory.all().first { it.wallKey == k }.churn)
    }

    @Test
    fun `空键或找不到的键不改动任何东西`() {
        AlertHistory.add(wall(100, "BTCUSDT|B|80000"))
        assertFalse(AlertHistory.updateWall("", AlertHistory.WALL_FILLED))
        assertFalse(AlertHistory.updateWall("BTCUSDT|B|99999", AlertHistory.WALL_FILLED))
        assertEquals(AlertHistory.WALL_ALIVE, AlertHistory.all()[0].state)
    }

    @Test
    fun `状态与重挂次数能持久化下来`() {
        val k = "BTCUSDT|B|80000"
        val r = wall(100, k).copy(state = AlertHistory.WALL_CANCELLED, churn = 3)
        val back = AlertHistory.Rec.fromJson(r.toJson())
        assertEquals(AlertHistory.WALL_CANCELLED, back.state)
        assertEquals(3, back.churn)
        assertEquals(k, back.wallKey)
    }

    @Test
    fun `字段为默认值时不写入json_保持老数据结构兼容`() {
        val o = wall(100, "").toJson()
        assertTrue(o.has("state") == false)
        assertTrue(o.has("churn") == false)
        assertTrue(o.has("wallKey") == false)
    }
}
