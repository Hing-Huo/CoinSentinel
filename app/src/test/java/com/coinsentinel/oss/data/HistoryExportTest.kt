package com.coinsentinel.oss.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 告警历史导出：Excel 能直接打开、数字不被当成文本、换行不破行 */
class HistoryExportTest {

    private fun rec(
        at: Long = 1_700_000_000_000L,
        symbol: String = "BTCUSDT",
        title: String = "价格向上突破 80000",
        price: Double = 80000.0,
        kind: AlertHistory.Kind = AlertHistory.Kind.RULE,
        detail: String = "",
        state: Int = AlertHistory.WALL_ALIVE,
        churn: Int = 0,
        wallKey: String = "",
        note: String = ""
    ) = AlertHistory.Rec(at, symbol, title, price, kind, detail, wallKey, state, churn, 0.0, note)

    @Test
    fun `带 UTF-8 BOM`() {
        val s = HistoryExport.csv(listOf(rec()))
        // 没有 BOM 时 Excel 按本地 ANSI 解码，中文整列乱码
        assertEquals('\uFEFF', s.first())
    }

    @Test
    fun `表头齐全且顺序固定`() {
        val head = HistoryExport.csv(emptyList()).removePrefix("\uFEFF").substringBefore("\r\n")
        assertEquals("时间,类型,币种,价格,标题,详情,大单状态,重挂次数,正文", head)
    }

    /**
     * 正文必须进 CSV。
     *
     * 详情弹窗里能看到「24h 涨跌 / 动量 / 量能 / 持仓 / 距高低点」，
     * 但导出只写标题和详情时，导出的文件跟界面对不上——复盘时等于没有依据。
     */
    @Test
    fun `正文作为最后一列导出且换行被引号包住`() {
        val note = "价格向上突破\n现价 80,262  ·  24h +2.15%"
        // 正文自带换行，不能用 .lines()（它会把正文内部的 \n 也当成行分隔）
        val line = HistoryExport.csv(listOf(rec(note = note))).split("\r\n")[1]
        assertTrue("正文没写进 CSV：$line", line.contains("24h +2.15%"))
        // 含换行的单元格必须整体加引号，否则一行会被 Excel 拆成两行
        assertTrue("换行未加引号：$line", line.contains("\"价格向上突破"))
    }

    @Test
    fun `正文为空时不多出逗号`() {
        val line = HistoryExport.csv(listOf(rec())).lines()[1]
        // 8 个逗号 = 9 列；空正文就是行尾没有第 9 个字段内容
        assertEquals(8, line.count { it == ',' })
    }

    @Test
    fun `价格不加千分位`() {
        val line = HistoryExport.csv(listOf(rec(price = 123456.78))).lines()[1]
        // 加千分位的 123,456.78 会被 Excel 拆成两列
        assertTrue(line, line.contains(",123456.78,"))
        assertFalse(line.contains("123,456"))
    }

    @Test
    fun `价格缺失写空而不是零`() {
        val line = HistoryExport.csv(listOf(rec(price = 0.0))).lines()[1]
        // 时间,类型,币种,,标题 —— 第四格是空的
        assertTrue(line, line.contains(",BTCUSDT,,价格"))
    }

    @Test
    fun `标题含逗号时加引号`() {
        val csv = HistoryExport.csv(listOf(rec(title = "突破 80000, 成交量 3 倍")))
        assertTrue(csv.contains("\"突破 80000, 成交量 3 倍\""))
    }

    @Test
    fun `标题含引号时双写`() {
        val csv = HistoryExport.csv(listOf(rec(title = "规则\"A\"触发")))
        assertTrue(csv.contains("\"规则\"\"A\"\"触发\""))
    }

    @Test
    fun `标题含换行时仍是一行记录`() {
        val csv = HistoryExport.csv(listOf(rec(title = "第一行\n第二行")))
        // CRLF 只应出现在「表头后」和「记录后」两处
        val body = csv.removePrefix("\uFEFF")
        assertEquals(2, body.split("\r\n").size - 1)
    }

    @Test
    fun `换行用 CRLF`() {
        val csv = HistoryExport.csv(listOf(rec()))
        assertTrue(csv.contains("\r\n"))
        // 不能留下裸 LF：Excel 对混用行尾会错行
        assertFalse(csv.replace("\r\n", "").contains("\n"))
    }

    @Test
    fun `大单状态与重挂次数`() {
        val csv = HistoryExport.csv(
            listOf(
                rec(
                    kind = AlertHistory.Kind.WALL,
                    detail = "1200 万 USDT",
                    wallKey = "BTCUSDT|B|79900|1700000000000",
                    state = AlertHistory.WALL_CANCELLED,
                    churn = 3
                )
            )
        )
        val line = csv.lines()[1]
        assertTrue(line, line.contains("已撤销"))
        // 末尾多了「正文」空列，所以是 ",3," 而不是 ",3"
        assertTrue(line, line.contains(",已撤销,3,"))
    }

    @Test
    fun `没重挂过就留空`() {
        val line = HistoryExport.csv(listOf(rec(churn = 0))).lines()[1]
        assertTrue(line, line.endsWith(",\r") || line.endsWith(","))
    }

    @Test
    fun `旧大单没有追踪键则不写状态`() {
        val csv = HistoryExport.csv(
            listOf(rec(kind = AlertHistory.Kind.WALL, wallKey = "", state = AlertHistory.WALL_ALIVE))
        )
        // wallStateText() 为空，避免把升级前的旧记录标成「仍在挂单」
        assertFalse(csv.contains("仍在挂单"))
    }

    @Test
    fun `文件名纯 ASCII 且带条数`() {
        val name = HistoryExport.fileName(1_700_000_000_000L, 12)
        assertTrue(name, name.matches(Regex("^[\\x20-\\x7E]+\\.csv$")))
        assertTrue(name, name.endsWith("-12.csv"))
        assertTrue(name, name.startsWith("coinsentinel-history-"))
    }

    @Test
    fun `多条记录行数正确`() {
        val csv = HistoryExport.csv(listOf(rec(), rec(symbol = "ETHUSDT")))
        val body = csv.removePrefix("\uFEFF")
        // 表头 + 2 条
        assertEquals(3, body.split("\r\n").count { it.isNotEmpty() })
    }

    @Test
    fun `CSV 文本公式与控制字符前缀被中和`() {
        assertEquals("'=1+1", HistoryExport.csvTextGuard("=1+1"))
        assertEquals("'+1", HistoryExport.csvTextGuard("+1"))
        assertEquals("'-1", HistoryExport.csvTextGuard("-1"))
        assertEquals("'@SUM(A1:A2)", HistoryExport.csvTextGuard("@SUM(A1:A2)"))
        assertEquals("'\t=1+1", HistoryExport.csvTextGuard("\t=1+1"))
        assertEquals("'\uFEFF =1+1", HistoryExport.csvTextGuard("\uFEFF =1+1"))
        assertEquals("普通标题", HistoryExport.csvTextGuard("普通标题"))
        assertEquals("2026-12-23", HistoryExport.csvTextGuard("2026-12-23"))
    }

    @Test
    fun `恶意币种或标题导出的公式被加上文本前缀`() {
        val csv = HistoryExport.csv(
            listOf(rec(symbol = "=HYPERLINK(\"http://evil.example\")", title = "=1+1"))
        )
        assertTrue(csv, csv.contains(",\"'=HYPERLINK("))
        assertTrue(csv, csv.contains(",'=1+1,"))
        assertFalse(csv.contains(",\"=HYPERLINK"))
    }
}
