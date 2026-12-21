package com.coinsentinel.oss.engine

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 秒级行情解析。
 *
 * 支持四种输入，全部落到 [SecondBacktest.Bar]：
 *
 *  1. 币安 K 线 JSON 数组：`[[open_time, "open", "high", "low", "close", "volume", ...], ...]`
 *     —— 本地 `BTCUSDT_1s_ext.json` 就是这种格式。
 *  2. JSON 对象：`{"symbol":"BTCUSDT","bars":[...]}`（bars 也可以是 `data` / `klines`）。
 *  3. JSON 对象数组：`[{"t":..., "open":...}, ...]`。
 *  4. CSV / TSV：带表头（`open_time,open,high,low,close,volume`）或直接按币安列序。
 *
 * 时间戳自动识别秒 / 毫秒 / 微秒 / 纳秒；解析后按时间升序、同一时间戳保留最后一条。
 * 纯 JVM 实现，不依赖 Android，可直接单测。
 */
object SecondData {

    data class Series(
        val symbol: String,
        val bars: List<SecondBacktest.Bar>,
        val source: String,
        val dropped: Int,
        val duplicates: Int
    )

    /** 文件硬上限：再大就不适合在手机上一次性载入内存。 */
    const val MAX_TEXT_BYTES = 32 * 1024 * 1024
    const val MAX_BARS = 400_000

    fun parse(text: String, fallbackSymbol: String = "BTCUSDT", source: String = "导入文件"): Series {
        val raw = text.removePrefix("\uFEFF").trim()
        require(raw.isNotEmpty()) { "文件是空的" }
        require(raw.length <= MAX_TEXT_BYTES) { "文件超过 32 MB，请先裁剪" }

        val rows: List<SecondBacktest.Bar>
        var symbol = fallbackSymbol
        var dropped = 0
        var duplicates = 0

        when (raw.first()) {
            '[' -> {
                val arr = JSONArray(raw)
                rows = parseJsonArray(arr) { dropped++ }
                if (arr.length() > 0 && arr.opt(0) is JSONObject) {
                    symbol = (arr.opt(0) as? JSONObject)?.optString("symbol").orEmpty().ifBlank { symbol }
                }
            }
            '{' -> {
                val obj = JSONObject(raw)
                symbol = obj.optString("symbol").ifBlank { fallbackSymbol }
                val arr = firstArray(obj, "bars", "data", "klines", "candles", "rows")
                    ?: throw IllegalArgumentException("JSON 里找不到 bars/data/klines 数组")
                rows = parseJsonArray(arr) { dropped++ }
            }
            else -> {
                val parsed = parseDelimited(raw)
                rows = parsed.bars
                symbol = parsed.symbol ?: fallbackSymbol
                dropped = parsed.dropped
            }
        }

        require(rows.isNotEmpty()) { "没有解析到任何有效 K 线" }
        require(rows.size <= MAX_BARS) {
            "数据有 ${rows.size} 根，超过 ${MAX_BARS} 根上限，请裁剪到约 4 天以内"
        }

        val sorted = rows.sortedBy { it.t }
        val dedup = ArrayList<SecondBacktest.Bar>(sorted.size)
        for (b in sorted) {
            if (dedup.isNotEmpty() && dedup.last().t == b.t) {
                dedup[dedup.size - 1] = b
                duplicates++
            } else {
                dedup.add(b)
            }
        }

        return Series(
            symbol = symbol,
            bars = dedup,
            source = source,
            dropped = dropped,
            duplicates = duplicates
        )
    }

    private fun firstArray(obj: JSONObject, vararg keys: String): JSONArray? {
        for (k in keys) {
            val v = obj.opt(k)
            if (v is JSONArray) return v
        }
        return null
    }

    private inline fun parseJsonArray(arr: JSONArray, onDrop: () -> Unit): List<SecondBacktest.Bar> {
        val out = ArrayList<SecondBacktest.Bar>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.opt(i)
            val bar = when (row) {
                is JSONArray -> fromArray(row)
                is JSONObject -> fromObject(row)
                else -> null
            }
            if (bar == null) onDrop() else out.add(bar)
        }
        return out
    }

    private fun fromArray(a: JSONArray): SecondBacktest.Bar? {
        if (a.length() < 6) return null
        val t = normalizeTs(optLong(a, 0) ?: return null)
        val o = optDouble(a, 1) ?: return null
        val h = optDouble(a, 2) ?: return null
        val l = optDouble(a, 3) ?: return null
        val c = optDouble(a, 4) ?: return null
        val v = optDouble(a, 5) ?: 0.0
        return build(t, o, h, l, c, v)
    }

    private fun fromObject(o: JSONObject): SecondBacktest.Bar? {
        val t = normalizeTs(
            optLong(o, "t", "ts", "time", "open_time", "openTime", "timestamp", "时间") ?: return null
        )
        val open = optDouble(o, "open", "o", "开盘") ?: return null
        val high = optDouble(o, "high", "h", "最高") ?: return null
        val low = optDouble(o, "low", "l", "最低") ?: return null
        val close = optDouble(o, "close", "c", "收盘") ?: return null
        val vol = optDouble(o, "volume", "v", "成交量") ?: 0.0
        return build(t, open, high, low, close, vol)
    }

    private fun build(t: Long, o: Double, h: Double, l: Double, c: Double, v: Double): SecondBacktest.Bar? {
        if (t <= 0L) return null
        if (!o.isFinite() || !h.isFinite() || !l.isFinite() || !c.isFinite() || !v.isFinite()) return null
        if (o <= 0.0 || h <= 0.0 || l <= 0.0 || c <= 0.0) return null
        if (h < l) return null
        if (c > h * 1.0001 || c < l * 0.9999) return null
        return SecondBacktest.Bar(t = t, open = o, high = h, low = l, close = c, volume = v)
    }

    // ---------------- CSV / TSV ----------------

    private class Delimited(
        val bars: List<SecondBacktest.Bar>,
        val symbol: String?,
        val dropped: Int
    )

    private fun parseDelimited(text: String): Delimited {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        require(lines.isNotEmpty()) { "文件是空的" }

        val delimiter = when {
            lines.first().count { it == '\t' } > lines.first().count { it == ',' } -> '\t'
            else -> ','
        }
        val header = splitDelimited(lines.first(), delimiter)
        // 表头判定：首列不是数字，且整行有字母。
        // 旧写法只看「有没有字母」，逐笔成交数据里的 False/True 会让第一行被当成表头，
        // 于是整份文件按表头模式解析 → 一行都认不出来。
        val hasHeader = header.firstOrNull()?.trim()?.toDoubleOrNull() == null &&
            header.any { it.any { ch -> ch.isLetter() } }
        val map = if (hasHeader) headerMap(header) else null
        val dataStart = if (hasHeader) 1 else 0

        // 币安逐笔成交（aggTrades）：8 列、第 6 列是**微秒**时间戳。
        // 这种文件一小时就有几十万行，不能逐行当 K 线用，要先按秒聚合成 OHLCV。
        val probe = if (dataStart < lines.size) splitDelimited(lines[dataStart], delimiter) else emptyList()
        val isAgg = (map?.containsKey("transact_time") == true) || looksLikeAggTrades(probe, map == null)
        if (isAgg) return parseAggTrades(lines, dataStart, delimiter, map)

        val out = ArrayList<SecondBacktest.Bar>(lines.size)
        var dropped = 0
        var symbol: String? = null
        for (i in (if (hasHeader) 1 else 0) until lines.size) {
            val cells = splitDelimited(lines[i], delimiter)
            if (cells.isEmpty()) {
                dropped++
                continue
            }
            var t: Long?
            var o: Double?
            var h: Double?
            var l: Double?
            var c: Double?
            var v: Double = 0.0
            if (map != null) {
                t = headerTs(map, cells)
                o = headerValue(map, cells, "open")
                h = headerValue(map, cells, "high")
                l = headerValue(map, cells, "low")
                c = headerValue(map, cells, "close")
                v = headerValue(map, cells, "volume") ?: 0.0
                if (symbol == null) {
                    val idx = map["symbol"] ?: map["币种"]
                    if (idx != null && idx < cells.size) symbol = cells[idx].trim().ifBlank { null }
                }
            } else {
                if (cells.size < 6) {
                    dropped++
                    continue
                }
                t = parseTs(cells[0])
                o = cells[1].toDoubleOrNull()
                h = cells[2].toDoubleOrNull()
                l = cells[3].toDoubleOrNull()
                c = cells[4].toDoubleOrNull()
                v = cells[5].toDoubleOrNull() ?: 0.0
            }
            if (t == null || o == null || h == null || l == null || c == null) {
                dropped++
                continue
            }
            val bar = build(normalizeTs(t), o, h, l, c, v)
            if (bar == null) dropped++ else out.add(bar)
        }
        return Delimited(out, symbol, dropped)
    }

    /** 无表头时判断是不是逐笔成交：8 列，第 6 列是 16 位微秒时间戳。 */
    private fun looksLikeAggTrades(cells: List<String>, bare: Boolean): Boolean {
        if (!bare || cells.size < 8) return false
        val t = cells[5].trim()
        if (t.length < 15 || !t.all { it.isDigit() }) return false
        if (cells[0].trim().toLongOrNull() == null) return false
        val p = cells[1].trim().toDoubleOrNull() ?: return false
        val q = cells[2].trim().toDoubleOrNull() ?: return false
        return p > 0 && q >= 0
    }

    /**
     * 逐笔成交 → 1 秒 K 线。open = 该秒第一笔价，high/low = 该秒最高/最低成交价，
     * close = 最后一笔，volume = 该秒成交量之和。
     *
     * 为什么值得支持：逐笔的 `transact_time` 是**微秒**，是公开数据里能拿到的最细粒度；
     * 用它聚合出的 1 秒 K 线可以与官方 1 秒线对账（实测收盘价差异 0），
     * 也能看出「一秒之内到底有没有先打穿止损」。
     */
    private fun parseAggTrades(
        lines: List<String>,
        start: Int,
        delimiter: Char,
        map: Map<String, Int>?
    ): Delimited {
        val priceIdx = map?.let { headerIndex(it, "price", "p") } ?: 1
        val qtyIdx = map?.let { headerIndex(it, "qty", "quantity", "q") } ?: 2
        val timeIdx = map?.let { headerIndex(it, "transact_time", "time", "T") } ?: 5
        val ticks = ArrayList<Triple<Long, Double, Double>>(lines.size)
        var dropped = 0
        for (i in start until lines.size) {
            val cells = splitDelimited(lines[i], delimiter)
            if (cells.size <= maxOf(priceIdx, qtyIdx, timeIdx)) { dropped++; continue }
            val p = cells[priceIdx].trim().toDoubleOrNull()
            val q = cells[qtyIdx].trim().toDoubleOrNull()
            val t = parseTs(cells[timeIdx])?.let { normalizeTs(it) }
            if (p == null || q == null || t == null || p <= 0 || q < 0) { dropped++; continue }
            ticks.add(Triple(t, p, q))
        }
        ticks.sortBy { it.first }
        val out = ArrayList<SecondBacktest.Bar>(ticks.size / 8 + 1)
        var curSec = Long.MIN_VALUE
        var o = 0.0; var h = 0.0; var l = 0.0; var c = 0.0; var vol = 0.0; var has = false
        fun flush() {
            if (has) out.add(
                SecondBacktest.Bar(t = curSec * 1000, open = o, high = h, low = l, close = c, volume = vol)
            )
            has = false
        }
        for (x in ticks) {
            val sec = x.first / 1000
            val p = x.second
            val q = x.third
            if (sec != curSec) {
                flush()
                curSec = sec
                o = p; h = p; l = p; c = p; vol = q; has = true
            } else {
                if (p > h) h = p
                if (p < l) l = p
                c = p; vol += q
            }
        }
        flush()
        return Delimited(out, null, dropped)
    }

    private fun splitDelimited(line: String, delimiter: Char): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '"') {
                if (quoted && i + 1 < line.length && line[i + 1] == '"') {
                    sb.append('"')
                    i++
                } else {
                    quoted = !quoted
                }
            } else if (ch == delimiter && !quoted) {
                out.add(sb.toString())
                sb.setLength(0)
            } else {
                sb.append(ch)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    private fun headerMap(header: List<String>): Map<String, Int> {
        val out = HashMap<String, Int>()
        header.forEachIndexed { i, raw ->
            val k = raw.trim().lowercase(Locale.US)
                .removePrefix("\uFEFF")
                .replace(" ", "")
                .replace("-", "_")
            val canonical = when (k) {
                "time", "t", "ts", "timestamp", "open_time", "opentime", "日期", "时间" -> "time"
                "open", "o", "开盘", "开盘价" -> "open"
                "high", "h", "最高", "最高价" -> "high"
                "low", "l", "最低", "最低价" -> "low"
                "close", "c", "收盘", "收盘价" -> "close"
                "volume", "v", "vol", "成交量" -> "volume"
                "quantity", "qty", "数量" -> "qty"
                "transact_time", "transacttime", "trade_time", "成交时间" -> "transact_time"
                "symbol", "pair", "币种", "交易对" -> "symbol"
                else -> k
            }
            if (!out.containsKey(canonical)) out[canonical] = i
        }
        return out
    }

    private fun headerIndex(map: Map<String, Int>, vararg names: String): Int? {
        for (n in names) map[n]?.let { return it }
        return null
    }

    private fun headerValue(map: Map<String, Int>, cells: List<String>, vararg names: String): Double? {
        val idx = headerIndex(map, *names) ?: return null
        if (idx >= cells.size) return null
        return cells[idx].trim().toDoubleOrNull()
    }

    private fun headerTs(map: Map<String, Int>, cells: List<String>): Long? {
        val idx = headerIndex(map, "time") ?: return null
        if (idx >= cells.size) return null
        return parseTs(cells[idx])
    }

    private fun parseTs(raw: String): Long? {
        val s = raw.trim()
        s.toLongOrNull()?.let { return it }
        s.toDoubleOrNull()?.let { return it.toLong() }
        // ISO 时间兜底（不带时区偏移的按 UTC 处理）。
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm:ss.SSS"
        )
        for (p in patterns) {
            try {
                val fmt = SimpleDateFormat(p, Locale.US)
                fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
                return fmt.parse(s)?.time
            } catch (_: Exception) {
                // try next
            }
        }
        return null
    }

    // ---------------- JSON helpers ----------------

    private fun optLong(a: JSONArray, idx: Int): Long? {
        if (idx >= a.length()) return null
        val v = a.opt(idx) ?: return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: v.trim().toDoubleOrNull()?.toLong()
            else -> null
        }
    }

    private fun optDouble(a: JSONArray, idx: Int): Double? {
        if (idx >= a.length()) return null
        val v = a.opt(idx) ?: return null
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    private fun optLong(o: JSONObject, vararg keys: String): Long? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.opt(k) ?: continue
            when (v) {
                is Number -> return v.toLong()
                is String -> {
                    val t = v.trim()
                    t.toLongOrNull()?.let { return it }
                    t.toDoubleOrNull()?.let { return it.toLong() }
                    parseTs(t)?.let { return it }
                }
            }
        }
        return null
    }

    private fun optDouble(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.opt(k) ?: continue
            when (v) {
                is Number -> return v.toDouble()
                is String -> v.trim().toDoubleOrNull()?.let { return it }
            }
        }
        return null
    }

    /** 秒 / 毫秒 / 微秒 / 纳秒统一到毫秒。 */
    fun normalizeTs(v: Long): Long = when {
        v <= 0L -> 0L
        v >= 100_000_000_000_000_000L -> v / 1_000_000L // 纳秒
        v >= 100_000_000_000_000L -> v / 1_000L        // 微秒
        v >= 100_000_000_000L -> v                     // 毫秒
        else -> v * 1_000L                              // 秒
    }
}
