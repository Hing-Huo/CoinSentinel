package com.coinsentinel.ui

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地存档页的纯格式函数（`ArchivePage.companion`）。
 *
 * 这些文案是用户判断「存档里有什么、占多大」的唯一入口：
 *  - 条数与 KB 用千分位，`12345` 写成 `12,345`，否则一眼看不出量级；
 *  - 占用 <1 MB 时按整数 KB 显示（1023 B → `1 KB`），避免「0 KB 但其实有数据」；
 *  - `warn` 只是提示，不代表页面会删数据 —— 文案必须能自证这一点。
 */
class ArchiveFormatTest {

    private fun at(year: Int, month: Int, day: Int, hour: Int = 10): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, 0, 0)
        }.timeInMillis

    @Test
    fun `fmtCount 用千分位`() {
        assertEquals("0", ArchivePage.fmtCount(0))
        assertEquals("999", ArchivePage.fmtCount(999))
        assertEquals("1,234", ArchivePage.fmtCount(1234))
        assertEquals("12,345", ArchivePage.fmtCount(12_345))
        assertEquals("100,000", ArchivePage.fmtCount(100_000))
    }

    @Test
    fun `fmtKb 小体积按整数 KB 显示`() {
        assertEquals("0 KB", ArchivePage.fmtKb(0L))
        assertEquals("0 KB", ArchivePage.fmtKb(-1L))
        // 1023 B 四舍五入到 1 KB：显示「0 KB」会被读成"没有数据"
        assertEquals("1 KB", ArchivePage.fmtKb(1023L))
        assertEquals("1 KB", ArchivePage.fmtKb(1024L))
        // 1 MB 以下也带千分位，与条数同一口径
        assertEquals("1,023 KB", ArchivePage.fmtKb(1023L * 1024))
    }

    @Test
    fun `fmtKb 超过 1MB 用一位小数`() {
        assertEquals("1.0 MB", ArchivePage.fmtKb(1024L * 1024))
        assertEquals("1.5 MB", ArchivePage.fmtKb(1536L * 1024))
        // 4,182 KB ≈ 4.08 MB：进入 MB 档后不再回退成 KB（唯一换算口径）
        assertEquals("4.1 MB", ArchivePage.fmtKb(4182L * 1024))
        assertEquals("150.0 MB", ArchivePage.fmtKb(150L * 1024 * 1024))
    }

    @Test
    fun `fmtMd 输出月日`() {
        assertEquals("09-02", ArchivePage.fmtMd(at(2026, 9, 2)))
        assertEquals("12-31", ArchivePage.fmtMd(at(2026, 12, 31)))
        // 无数据（0）时不显示 `00-00`
        assertEquals("--", ArchivePage.fmtMd(0L))
    }

    @Test
    fun `statusText 正常态含条数最早与占用`() {
        val text = ArchivePage.statusText(
            count = 12_345,
            oldest = at(2026, 9, 2),
            bytes = 1023L * 1024,
            warn = false
        )
        assertEquals("本地存档 12,345 条 · 最早 09-02 · 占用 1,023 KB", text)
        assertFalse(text.contains("占用偏大"))
    }

    @Test
    fun `statusText 占用偏大时追加提示但不提删除`() {
        val text = ArchivePage.statusText(
            count = 100_000,
            oldest = at(2026, 9, 2),
            bytes = 150L * 1024 * 1024,
            warn = true
        )
        assertTrue(text.contains("本地存档 100,000 条"))
        assertTrue(text.contains("占用 150.0 MB（占用偏大）"))
        // warn 只是提示：文案里不能出现「将删除/已删除」这类会吓到用户的措辞
        assertFalse(text.contains("删除"))
    }

    @Test
    fun `statusText 空存档给可执行提示`() {
        val text = ArchivePage.statusText(0, 0L, 0L, false)
        assertEquals("还没有存档 · 点「归档现在」把过期事件搬进来", text)
    }
}