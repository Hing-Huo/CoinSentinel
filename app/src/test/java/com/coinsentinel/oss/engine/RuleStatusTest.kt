package com.coinsentinel.oss.engine

import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则列表的状态文案。
 *
 * 这几句字是用户判断「规则还活着吗」的唯一依据，所以单独测：
 * 相对时间算错会让人误判规则失效，而「不在生效时段」漏提示
 * 会让一条正常规则看起来像坏了。
 */
class RuleStatusTest {

    private val now = 1_700_000_000_000L

    private fun rule(
        enabled: Boolean = true,
        lastFireAt: Long = 0L,
        from: Int = 0,
        to: Int = 0
    ) = AlertRule(
        id = "r1",
        symbol = "BTCUSDT",
        type = RuleType.CROSS,
        threshold = 80_000.0,
        enabled = enabled,
        lastFireAt = lastFireAt,
        activeFromHour = from,
        activeToHour = to
    )

    @Test
    fun `关掉的规则直接说已暂停`() {
        val i = RuleStatus.of(rule(enabled = false), now, hour = 12)
        assertEquals(RuleStatus.State.DISABLED, i.state)
        assertEquals("已暂停", i.text)
    }

    @Test
    fun `不在生效时段时必须明说，而不是只说尚未触发`() {
        // 20 点到次日 8 点生效，中午 12 点看：这段时间不可能触发
        val i = RuleStatus.of(rule(from = 20, to = 8), now, hour = 12)
        assertEquals(RuleStatus.State.OUT_OF_WINDOW, i.state)
        assertTrue(i.text.contains("不在生效时段"))
        assertTrue(i.text.contains("20–8"))
    }

    @Test
    fun `跨零点的生效时段在窗口内不报错`() {
        val inWindow = RuleStatus.of(rule(from = 20, to = 8), now, hour = 2)
        assertEquals(RuleStatus.State.NEVER, inWindow.state)
        val boundary = RuleStatus.of(rule(from = 20, to = 8), now, hour = 7)
        assertEquals(RuleStatus.State.NEVER, boundary.state)
    }

    @Test
    fun `全天生效的规则不会因为时段检查被拦住`() {
        // 起止相同 = 全天
        for (h in listOf(0, 6, 12, 23)) {
            assertEquals(
                "hour=$h 不该被判成不在时段",
                RuleStatus.State.NEVER,
                RuleStatus.of(rule(from = 0, to = 0), now, hour = h).state
            )
        }
    }

    @Test
    fun `从未触发和触发过的区分`() {
        val never = RuleStatus.of(rule(), now, hour = 12)
        assertEquals(RuleStatus.State.NEVER, never.state)
        assertEquals("尚未触发", never.text)

        val fired = RuleStatus.of(rule(lastFireAt = now - 3 * 60_000L), now, hour = 12)
        assertEquals(RuleStatus.State.FIRED, fired.state)
        assertEquals("上次触发 3 分钟前", fired.text)
    }

    @Test
    fun `触发后未重新装填显示待回落而不是坏了`() {
        // 穿越类规则触发后 armed=false，价格再次穿过阈值也不响。
        // 用户最常见的误判就是「规则坏了」——这里必须明确写「待回落」。
        val waiting = RuleStatus.of(
            AlertRule("r1", "BTCUSDT", RuleType.CROSS, 80_000.0).apply {
                lastFireAt = now - 3 * 60_000L
                armed = false
            },
            now, hour = 12
        )
        assertEquals(RuleStatus.State.WAITING_REARM, waiting.state)
        assertTrue(waiting.text.contains("待回落"))
    }

    @Test
    fun `放量类型没有待回落状态`() {
        // 放量/插针不靠 armed，靠冷却；armed=false 不意味着「等回落」。
        val fired = RuleStatus.of(
            AlertRule("r1", "BTCUSDT", RuleType.VOLUME_SURGE, 3.0).apply {
                lastFireAt = now - 3 * 60_000L
                armed = false
            },
            now, hour = 12
        )
        assertEquals(RuleStatus.State.FIRED, fired.state)
    }

    @Test
    fun `相对时间按量级切换单位`() {
        assertEquals("刚刚", RuleStatus.ago(0))
        assertEquals("刚刚", RuleStatus.ago(59_999))
        assertEquals("3 分钟前", RuleStatus.ago(3 * 60_000L))
        assertEquals("59 分钟前", RuleStatus.ago(59 * 60_000L))
        assertEquals("2 小时前", RuleStatus.ago(2 * 3_600_000L))
        assertEquals("3 天前", RuleStatus.ago(3 * 86_400_000L))
        assertEquals("很久以前", RuleStatus.ago(40L * 86_400_000L))
    }

    @Test
    fun `时钟回拨时不会出现负数分钟`() {
        // 系统时间被往回改，lastFireAt 落在「未来」，差值为负
        assertEquals("刚刚", RuleStatus.ago(-5 * 60_000L))
        val i = RuleStatus.of(rule(lastFireAt = now + 60_000L), now, hour = 12)
        assertEquals("上次触发 刚刚", i.text)
    }

    @Test
    fun `冷却期要显示还剩多久`() {
        // 3 分钟前触发、冷却 5 分钟：还剩 2 分钟，界面必须说清楚，
        // 否则用户会以为「价格都回来了怎么还不响」
        val r = rule(lastFireAt = now - 3 * 60_000L).apply { cooldownSec = 300 }
        assertEquals("冷却 2:00", RuleStatus.coolingText(r, now))
    }

    @Test
    fun `冷却剩余不足一秒时向上取整`() {
        // 剩 0.4 秒还显示 0:00 会让人以为已经结束
        val r = rule(lastFireAt = now - 299_600L).apply { cooldownSec = 300 }
        assertEquals("冷却 0:01", RuleStatus.coolingText(r, now))
    }

    @Test
    fun `冷却已经结束时不再显示`() {
        val r = rule(lastFireAt = now - 6 * 60_000L).apply { cooldownSec = 300 }
        assertEquals("", RuleStatus.coolingText(r, now))
    }

    @Test
    fun `重复提醒用 repeatMin 算冷却`() {
        // 开了重复提醒时引擎改用 repeatMin，界面不能还按 cooldownSec 算
        val r = rule(lastFireAt = now - 10_000L).apply {
            cooldownSec = 300
            repeatMin = 1
        }
        assertEquals("冷却 0:50", RuleStatus.coolingText(r, now))
    }

    @Test
    fun `时钟回拨时不显示未来冷却`() {
        val r = rule(lastFireAt = now + 60_000L).apply { cooldownSec = 300 }
        assertEquals("", RuleStatus.coolingText(r, now))
    }

    @Test
    fun `关掉的规则不显示冷却`() {
        val r = rule(enabled = false, lastFireAt = now - 10_000L).apply { cooldownSec = 300 }
        assertEquals("", RuleStatus.coolingText(r, now))
    }
}
