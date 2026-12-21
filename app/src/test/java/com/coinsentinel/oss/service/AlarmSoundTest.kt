package com.coinsentinel.oss.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 铃声 URI 的归一化与显示。
 *
 * 这块逻辑看着小，但它决定「换铃声之后报警还会不会响」：
 * 只要 normalize 放进来一个播不了的地址，又没有回退，用户就再也不会被叫醒。
 */
class AlarmSoundTest {

    @Test
    fun `空值表示跟随系统默认`() {
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize(null))
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize(""))
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize("   "))
    }

    @Test
    fun `三种合法 scheme 都保留`() {
        val content = "content://settings/system/alarm_alert"
        val file = "file:///sdcard/Download/alarm.mp3"
        val res = "android.resource://com.coinsentinel.oss/2131623936"
        assertEquals(content, AlarmSound.normalize(content))
        assertEquals(file, AlarmSound.normalize(file))
        assertEquals(res, AlarmSound.normalize(res))
    }

    @Test
    fun `首尾空白会被去掉`() {
        assertEquals(
            "content://media/internal/audio/media/42",
            AlarmSound.normalize("  content://media/internal/audio/media/42 \n")
        )
    }

    @Test
    fun `scheme 大小写不敏感但内容原样保留`() {
        // 只判前缀时忽略大小写，返回的仍是用户给的原串——
        // 擅自 lowercase 整条 URI 会让路径里的大小写敏感部分失效
        assertEquals(
            "CONTENT://media/internal/audio/media/AbC",
            AlarmSound.normalize("CONTENT://media/internal/audio/media/AbC")
        )
    }

    @Test
    fun `非媒体 scheme 一律退回默认`() {
        // 手改配置或粘贴了网址时最容易出现的几种
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize("https://example.com/a.mp3"))
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize("http://example.com/a.mp3"))
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize("alarm.mp3"))
        assertEquals(AlarmSound.DEFAULT, AlarmSound.normalize("内容://中文"))
    }

    @Test
    fun `isDefault 只看归一化结果`() {
        assertTrue(AlarmSound.isDefault(""))
        assertTrue(AlarmSound.isDefault("https://example.com/a.mp3"))
        assertFalse(AlarmSound.isDefault("content://settings/system/alarm_alert"))
    }

    @Test
    fun `兜底显示名优先用末段`() {
        assertEquals("系统默认", AlarmSound.fallbackLabel(""))
        assertEquals(
            "alarm_alert",
            AlarmSound.fallbackLabel("content://settings/system/alarm_alert")
        )
        assertEquals(
            "my-alarm.mp3",
            AlarmSound.fallbackLabel("file:///sdcard/Download/my-alarm.mp3")
        )
    }

    @Test
    fun `兜底显示名去掉 query 且截断过长内容`() {
        assertEquals(
            "42.mp3",
            AlarmSound.fallbackLabel("content://media/internal/audio/media/42.mp3?title=x")
        )
        val long = "content://media/internal/audio/media/" + "a".repeat(80)
        assertEquals(28, AlarmSound.fallbackLabel(long).length)
    }

    @Test
    fun `末段为空时不返回空白`() {
        assertEquals("已自定义", AlarmSound.fallbackLabel("content://settings/system/"))
    }
}
