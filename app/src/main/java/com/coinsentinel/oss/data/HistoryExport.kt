package com.coinsentinel.oss.data

import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 告警历史导出成 CSV。
 *
 * 为什么不复用「复制」那段拼接：复制是给人看的（中文对齐、省略年份），
 * 导出是给 Excel / 脚本吃的——两者对**同一份数据**的格式要求正好相反。
 * 所以这里单独一套，且是纯函数，方便单测钉住。
 *
 * 三个必须写对的地方：
 * 1. **UTF-8 BOM**。没有它，Excel 会按本地 ANSI 解码，中文整列乱码。
 * 2. **数字不加千分位**。`Fmt.exact` 会输出 `123,456`，进 CSV 要么被当成两列、
 *    要么被引号包成文本，排序和求和都失效。这里一律输出裸数字。
 * 3. **只在必要时加引号**。全字段加引号会让 Excel 把数字认成文本（左上角小三角）。
 */
object HistoryExport {

    /** Excel 认这个头才按 UTF-8 解码 */
    private const val BOM = "\uFEFF"

    private val HEADER =
        arrayOf("时间", "类型", "币种", "价格", "标题", "详情", "大单状态", "重挂次数", "正文")

    /** 行分隔用 CRLF：Excel 与 Windows 记事本都能正确断行 */
    private const val EOL = "\r\n"

    /**
     * 生成 CSV 正文。
     *
     * @param recs 要导出的记录，顺序即输出顺序（调用方传筛选后的结果）
     */
    fun csv(recs: List<AlertHistory.Rec>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder(BOM.length + 64 + recs.size * 96)
        sb.append(BOM)
        sb.append(HEADER.joinToString(",") { cell(it) }).append(EOL)

        for (r in recs) {
            sb.append(cell(fmt.format(Date(r.at)))).append(',')
                .append(cell(r.kind.label)).append(',')
                .append(cell(r.symbol)).append(',')
                .append(cell(num(r.price))).append(',')
                .append(cell(r.title)).append(',')
                .append(cell(r.detail)).append(',')
                .append(cell(r.wallStateText())).append(',')
                // 0 次重挂写空：一列全是 0 会让人以为导出错了
                .append(if (r.churn > 0) cell(r.churn.toString()) else "").append(',')
                // 正文（通知原文）：24h 涨跌 / 动量 / 量能 / 持仓 / 距高低点等判断依据。
                // 放在最后一列是为了不破坏既有表头顺序，用 Excel/脚本读旧版的人照常能用
                .append(cell(r.note))
                .append(EOL)
        }
        return sb.toString()
    }

    /**
     * 导出文件名。
     *
     * 全 ASCII：部分机型的文件管理器对中文名的排序和分享都出过问题。
     * 带时间戳，同一天导多次不会互相覆盖。
     */
    fun fileName(now: Long, count: Int): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
        return "coinsentinel-history-${fmt.format(Date(now))}-$count.csv"
    }

    /** 裸数字：不要千分位、不要科学计数法；价格缺失写空而不是 0 */
    private fun num(v: Double): String {
        if (!v.isFinite() || v <= 0.0) return ""
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    }

    /**
     * 按 CSV 规则转义：含逗号、引号、换行或首尾空格时才加引号，内部引号双写。
     */
    private fun cell(raw: String): String {
        if (raw.isEmpty()) return ""
        val safe = csvTextGuard(raw)
        val needQuote = safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
            safe.first().isWhitespace() || safe.last().isWhitespace()
        if (!needQuote) return safe
        return '"' + safe.replace("\"", "\"\"") + '"'
    }

    /**
     * 公式注入防护（所有文本型 CSV 单元格共用）。
     *
     * Excel/WPS 会执行 = + - @ 开头的单元格；前置 TAB/CR/控制字符、BOM 或若干空白也可能
     * 被忽略后仍按公式解析。因此按第一个“有效字符”判定，命中就在最前面加单引号。
     * 数值列不经过这里，保持可排序/求和。
     */
    internal fun csvTextGuard(raw: String): String {
        if (raw.isEmpty()) return raw
        val head = raw.firstOrNull {
            !it.isWhitespace() && !it.isISOControl() && it != '\uFEFF'
        } ?: return raw
        return if (head == '=' || head == '+' || head == '-' || head == '@') "'$raw" else raw
    }
}
