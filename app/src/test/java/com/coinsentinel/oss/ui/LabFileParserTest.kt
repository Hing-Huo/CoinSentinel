package com.coinsentinel.oss.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 模型测试页的测试数据解析（`LabFileParser`） */
class LabFileParserTest {

    @Test
    fun jsonl_解析标题摘要与标注() {
        val text = """
            {"title":"Binance Will Delist ABC","summary":"2026-11-30 生效","label":"high"}
            {"title":"ETF inflows record","summary":"","importance_label":"低"}
        """.trimIndent()
        val p = LabFileParser.parse(text, "blind.jsonl")
        assertEquals("jsonl", p.format)
        assertEquals(2, p.rows.size)
        assertEquals("Binance Will Delist ABC", p.rows[0].title)
        assertEquals("high", p.rows[0].label)
        // importance_label 是服务端的字段名，导入自家盲测集时要认
        assertEquals("low", p.rows[1].label)
    }

    @Test
    fun jsonl_坏行计入skipped不影响好行() {
        val text = "{\"title\":\"ok\"}\n这不是JSON\n{\"title\":\"ok2\"}"
        val p = LabFileParser.parse(text)
        assertEquals(2, p.rows.size)
        assertEquals(1, p.skipped)
    }

    @Test
    fun csv_带表头与引号内逗号() {
        val text = """
            title,summary,label
            "Binance lists ABC, DEF","两条提醒合并","medium"
            "Only title","",high
        """.trimIndent()
        val p = LabFileParser.parse(text, "set.csv")
        assertEquals("csv", p.format)
        assertEquals(2, p.rows.size)
        assertEquals("Binance lists ABC, DEF", p.rows[0].title)
        assertEquals("medium", p.rows[0].label)
        assertEquals("high", p.rows[1].label)
        assertEquals("", p.rows[1].summary)
    }

    @Test
    fun txt_每行一条且无标注() {
        val p = LabFileParser.parse("第一条新闻\n\n第二条新闻\n", "list.txt")
        assertEquals("text", p.format)
        assertEquals(2, p.rows.size)
        assertNull(p.rows[0].label)
        assertEquals("第二条新闻", p.rows[1].title)
    }

    @Test
    fun 超过上限截断并标记() {
        val text = (1..LabFileParser.MAX_ROWS + 5).joinToString("\n") { "news $it" }
        val p = LabFileParser.parse(text)
        assertEquals(LabFileParser.MAX_ROWS, p.rows.size)
        assertTrue(p.truncated)
    }

    @Test
    fun 空文件返回empty() {
        val p = LabFileParser.parse("  \n\n ")
        assertTrue(p.rows.isEmpty())
        assertEquals("empty", p.format)
    }

    @Test
    fun csv_双引号转义() {
        val cells = LabFileParser.splitCsv("\"a\"\"b\",c")
        assertEquals(listOf("a\"b", "c"), cells)
    }
}
