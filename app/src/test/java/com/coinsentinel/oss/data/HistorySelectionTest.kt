package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 勾选导出：同值记录不能一起亮，导出顺序必须和界面一致 */
class HistorySelectionTest {

    private fun rec(at: Long = 1_700_000_000_000L, title: String = "价格向上突破") =
        AlertHistory.Rec(at, "BTCUSDT", title, 80000.0, AlertHistory.Kind.RULE)

    @Test
    fun `默认没勾任何东西`() {
        val s = HistorySelection()
        assertTrue(s.isEmpty())
        assertEquals(0, s.size())
    }

    @Test
    fun `勾一下选中_再勾一下取消`() {
        val s = HistorySelection()
        val r = rec()

        assertTrue(s.toggle(r))
        assertTrue(s.contains(r))
        assertEquals(1, s.size())

        assertFalse(s.toggle(r))
        assertTrue(s.isEmpty())
    }

    @Test
    fun `同一秒同币种同标题的两条互不影响`() {
        // 放量行情里同一秒触发两条同样的告警并不罕见。
        // Rec 是 data class，用 == 存集合会把这两条当成同一条：
        // 勾一条两条一起打勾，导出还只出一条。
        val a = rec()
        val b = rec()
        assertEquals("前提：两条按值相等", a, b)
        assertFalse("前提：但它们是不同对象", a === b)

        val s = HistorySelection()
        s.toggle(a)

        assertTrue(s.contains(a))
        assertFalse("另一条不该被连带勾上", s.contains(b))
        assertEquals(1, s.size())
    }

    @Test
    fun `开始新一轮会清掉上一次的勾选`() {
        val s = HistorySelection()
        val a = rec(title = "A")
        val b = rec(title = "B")

        s.toggle(a)
        s.begin(b)

        assertEquals(1, s.size())
        assertFalse(s.contains(a))
        assertTrue(s.contains(b))
    }

    @Test
    fun `不带初始值时开始是空的`() {
        val s = HistorySelection()
        s.toggle(rec())
        s.begin(null)
        assertTrue(s.isEmpty())
    }

    @Test
    fun `全选只加不减_保留已勾的其它筛选结果`() {
        // 先在大单里勾一条，切到规则再全选 —— 那条大单不该被清掉
        val wall = rec(title = "大单")
        val r1 = rec(title = "规则1")
        val r2 = rec(title = "规则2")

        val s = HistorySelection()
        s.toggle(wall)
        s.addAll(listOf(r1, r2))

        assertEquals(3, s.size())
        assertTrue(s.contains(wall))
    }

    @Test
    fun `导出顺序跟列表一致而不是跟勾选先后`() {
        val newer = rec(at = 3_000L, title = "新")
        val older = rec(at = 1_000L, title = "旧")
        val items = listOf(newer, older)

        val s = HistorySelection()
        s.toggle(older)   // 先勾旧的
        s.toggle(newer)   // 再勾新的

        // 返回顺序 = 界面顺序（新在前），不是勾选顺序
        assertEquals(listOf(newer, older), s.ordered(items))
    }

    @Test
    fun `被筛掉的不进导出`() {
        // 勾了一条大单，之后切到「只看规则」再导出：
        // 界面上看不见它，导出的文件里也不该突然多出来
        val wall = rec(title = "大单")
        val rule = rec(title = "规则")
        val s = HistorySelection()
        s.toggle(wall)
        s.toggle(rule)

        assertEquals(listOf(rule), s.ordered(listOf(rule)))
    }
}
