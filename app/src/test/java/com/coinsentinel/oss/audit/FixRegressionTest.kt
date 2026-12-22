package com.coinsentinel.oss.audit

import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.RulesFile
import com.coinsentinel.oss.engine.Backtest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Reader

/**
 * 本轮修复的回归测试。
 *
 * 每条都刻意钉住「改之前会怎样」，而不是只断言「改之后是这样」——
 * 前者才能防止有人把逻辑改回去。
 */
class FixRegressionTest {

    // ---------------------------------------------------------------- B1

    /**
     * B1：大单没超配额时，trim 只该按 FIFO 从最旧的删。
     *
     * 旧实现：394 条记录、181 条大单 → 删掉 94 条**大单**、规则一条没动。
     * 正确行为：删掉最旧的 94 条（不区分类型）。
     */
    @Test
    fun `大单未超配额时按FIFO删最旧，不专门删大单`() {
        val list = ArrayList<AlertHistory.Rec>()
        // 交替放：偶数是大单，奇数是规则，共 394 条（队头最新）
        repeat(394) { i ->
            val k = if (i % 2 == 0) AlertHistory.Kind.WALL else AlertHistory.Kind.RULE
            list.add(AlertHistory.Rec(at = (393 - i).toLong(), symbol = "S", title = "t", price = 1.0, kind = k))
        }
        val wallsBefore = list.count { it.kind == AlertHistory.Kind.WALL }
        assertEquals("前置条件：大单数应低于配额", true, wallsBefore <= AlertHistory.MAX_WALL)

        AlertHistory.trim(list)

        // 只留最旧的 94 条被削掉 ⇒ 剩下的是前 300 条
        assertEquals(AlertHistory.MAX, list.size)
        for (i in list.indices) {
            assertEquals("第 $i 位不该被删", (393 - i).toLong(), list[i].at)
        }
        val wallsAfter = list.count { it.kind == AlertHistory.Kind.WALL }
        // 旧实现这里会是 87（把大单删穿了配额）。按 FIFO 删，剩多少取决于位置分布。
        assertTrue("大单被过度删除：$wallsBefore → $wallsAfter", wallsAfter >= wallsBefore - 94)
    }

    /** 大单超配额时：只削到 200，且削的是最旧的那些大单。 */
    @Test
    fun `大单超配额时只削到配额`() {
        val list = ArrayList<AlertHistory.Rec>()
        repeat(310) { i ->
            val k = if (i < 250) AlertHistory.Kind.WALL else AlertHistory.Kind.RULE
            list.add(AlertHistory.Rec(at = (309 - i).toLong(), symbol = "S", title = "t", price = 1.0, kind = k))
        }
        AlertHistory.trim(list)
        assertEquals("大单应削到配额", AlertHistory.MAX_WALL, list.count { it.kind == AlertHistory.Kind.WALL })
        // 250 大单 + 60 规则 → 削掉 50 条最旧的大单，剩 260
        assertEquals(260, list.size)
        assertTrue("规则不该被删", list.count { it.kind == AlertHistory.Kind.RULE } == 60)
    }

    // ---------------------------------------------------------------- G1

    private fun bars(closes: List<Double>): List<Backtest.Candle> =
        closes.mapIndexed { i, c ->
            Backtest.Candle(t = i * 7_200_000L, close = c, high = c * 1.002, low = c * 0.998, qv = 1_000_000.0)
        }

    /**
     * G1：回测的 CROSS 回退门槛必须和线上一致（阈值里侧 0.15%）。
     *
     * 场景：价格在 99.90 / 100.10 之间来回，阈值 100。
     * 回退需要跌破 100 - 0.15 = 99.85，而 99.90 没到 ⇒ 只该响 1 次。
     * 旧实现只要 close < 100 就重新装填 ⇒ 每次上穿都响。
     */
    @Test
    fun `回测穿越回退门槛与线上一致`() {
        val closes = ArrayList<Double>()
        // 前两根必须都在阈值下方，否则引擎会判定「起点本来就在上方、不算穿越」，
        // 那是有意为之的初值处理（见 Backtest 里 armed 的初始化）。
        closes.add(99.90)
        closes.add(99.90)
        repeat(20) {
            closes.add(100.10)   // 上穿
            closes.add(99.90)    // 回落到门槛里侧，但没到 99.85
        }
        val rule = AlertRule(
            id = "g1", symbol = "S", type = RuleType.CROSS,
            threshold = 100.0, dir = 1, cooldownSec = 30
        )
        val hits = Backtest.run(rule, bars(closes), horizonBars = 2, barSec = 7200).hits
        assertEquals("阈值附近抖动不该反复命中", 1, hits)
    }

    /** 真正回撤到门槛里侧时，仍然要能重新装填（别为了防抖把功能修没了）。 */
    @Test
    fun `回测回撤够深时仍能重新装填`() {
        val closes = ArrayList<Double>()
        repeat(20) {
            closes.add(99.0)     // 低于 99.85，足够重新装填
            closes.add(100.5)
        }
        val rule = AlertRule(
            id = "g1b", symbol = "S", type = RuleType.CROSS,
            threshold = 100.0, dir = 1, cooldownSec = 30
        )
        val hits = Backtest.run(rule, bars(closes), horizonBars = 2, barSec = 7200).hits
        assertTrue("回撤够深却不再触发，说明门槛改过头了：$hits", hits > 5)
    }

    // ---------------------------------------------------------------- N1

    /** 每次只吐 1 个字符的 Reader，模拟 content:// 输入流的分段读取。 */
    private class DripReader(private val s: String) : Reader() {
        private var i = 0
        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (i >= s.length) return -1
            cbuf[off] = s[i++]
            return 1
        }
        override fun close() {}
    }

    /**
     * N1：导入规则时旧代码只 `read(char[])` 一次，分段流会被截断，
     * 结果报「这不是行情哨兵的规则备份」——错误信息完全指错方向。
     */
    @Test
    fun `分段读取不会截断规则文件`() {
        val json = RulesFile.export(
            (1..40).map { AlertRule("id$it", "BTCUSDT", RuleType.CROSS, 60_000.0 + it) }
        )
        val text = RulesFile.readAllLimited(DripReader(json))
        assertNotNull("分段流不该被判定为读取失败", text)
        assertEquals("读到的内容必须和原文件等长", json.length, text!!.length)
        val parsed = RulesFile.parse(text)
        assertNotNull("读全之后必须能解析", parsed)
        assertEquals(40, parsed!!.size)
    }

    @Test
    fun `超过上限仍然拒绝`() {
        val big = "x".repeat(3 * 1024 * 1024)
        assertNull(RulesFile.readAllLimited(java.io.StringReader(big)))
    }
}
