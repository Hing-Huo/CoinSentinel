package com.coinsentinel.oss.data

object Fmt {

    /**
     * 通知与历史里的数字一律走这里。
     *
     * 不锁 Locale 的 `String.format` 在德语环境会把 84,841 写成 84.841，
     * 在阿拉伯语环境会变成阿拉伯-印度数字——价格看起来像另一个数。
     * 全工程的 `String.format` 统一收口到这里，锁 Locale.US。
     */
    fun f(format: String, vararg args: Any?): String =
        String.format(java.util.Locale.US, format, *args)

    private fun us(fmt: String, v: Double): String = f(fmt, v)

    fun price(p: Double): String {
        // 与 priceSmart/qtySmart 同口径：NaN/Inf 落进 else 会被显示成 "0"，
        // 一个「价格 0」比 "--" 危险得多——用户会以为真的跌到零。
        if (!p.isFinite()) return "--"
        return when {
            p >= 1000 -> us("%,.2f", p)
            p >= 100 -> us("%.3f", p)
            p >= 1 -> us("%.4f", p)
            p >= 0.01 -> us("%.6f", p)
            p > 0 -> us("%.8f", p)
            else -> "0"
        }
    }

    fun pct(v: Double): String = us("%+.2f%%", v)

    /**
     * 价格展示（自适应精度）。
     *
     * [price] 的精度规则是对的，但没有千分位；[exact] 有千分位却会为 0.0000123 输出
     * 一长串。界面上的「现价 / 24h 高低 / 分档价位 / 挂单区间上下界」既要能读又要
     * 对得上盘口，所以合起来：
     *
     *  - ≥1000：带千分位，整数就显示整数，有小数才保留两位（`84,841.20` / `76,000`）
     *  - 1–1000：3–4 位小数
     *  - <1：按数量级加精度，最低到 8 位
     *
     * 旧界面用的是固定 4 位小数的格式化，PEPE（0.0000123）这类币的现价、区间上下界、
     * 大单价位全部显示成 `0.0000` —— 数字全一样，功能等于废掉。
     */
    fun priceSmart(p: Double): String {
        if (!p.isFinite()) return "--"
        if (p <= 0.0) return "0"
        return when {
            p >= 1000 -> if (p == Math.floor(p)) {
                us("%,.0f", p)
            } else {
                us("%,.2f", p)
            }
            p >= 100 -> us("%.3f", p)
            p >= 1 -> us("%.4f", p)
            p >= 0.01 -> us("%.6f", p)
            else -> us("%.8f", p)
        }
    }

    /**
     * 数量展示。
     *
     * 与 [priceSmart] 同样的理由：挂单量在微盘币上是「几百万枚」，在 BTC 上是
     * 「0.0003 枚」，固定 4 位小数会把后者显示成 `0.0000`。
     */
    fun qtySmart(v: Double): String {
        if (!v.isFinite()) return "--"
        if (v <= 0.0) return "0"
        return when {
            v >= 10000 -> us("%,.0f", v)
            v >= 100 -> us("%.0f", v)
            v >= 1 -> us("%.2f", v)
            v >= 0.01 -> us("%.4f", v)
            v >= 0.0001 -> us("%.6f", v)
            else -> us("%.8f", v)
        }
    }

    /**
     * 精确数值：不四舍五入、不用科学计数法，整数部分加千分位。
     *
     * 大单报警要能对得上盘口上的真实数字，`%.2f` 这类格式会把
     * 0.000012341 和 0.000012342 显示成同一个值，等于把关键信息抹掉了。
     * BigDecimal.valueOf 走 Double.toString 的最短表示，不会引入二进制误差尾巴。
     */
    fun exact(v: Double): String {
        if (!v.isFinite()) return "--"
        if (v == 0.0) return "0"
        val s = java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
        return group(s)
    }

    /** 只给整数部分加千分位，小数部分原样保留 */
    private fun group(raw: String): String {
        val dot = raw.indexOf('.')
        val intPart = if (dot >= 0) raw.substring(0, dot) else raw
        val decPart = if (dot >= 0) raw.substring(dot) else ""
        val neg = intPart.startsWith("-")
        val digits = if (neg) intPart.substring(1) else intPart
        val sb = StringBuilder(digits.length + digits.length / 3 + 4)
        for ((i, c) in digits.withIndex()) {
            if (i > 0 && (digits.length - i) % 3 == 0) sb.append(',')
            sb.append(c)
        }
        return (if (neg) "-" else "") + sb + decPart
    }

    fun compact(v: Double): String {
        if (!v.isFinite()) return "--"
        return when {
            v >= 1_000_000_000 -> us("%.2fB", v / 1_000_000_000)
            v >= 1_000_000 -> us("%.2fM", v / 1_000_000)
            v >= 1_000 -> us("%.2fK", v / 1_000)
            else -> us("%.0f", v)
        }
    }

    fun timeFull(ts: Long): String {
        // 本文件开头写死了「全工程锁 Locale.US」：德语会把 84,841 写成 84.841，
        // 阿拉伯语环境会输出阿拉伯-印度数字。这里以前用 Locale.getDefault()，
        // 是整份文件唯一的例外，诊断报告的时间戳因此在非拉丁语言下变形。
        // 注意 resourceConfigurations=['zh','en'] 只裁剪资源，不改变 getDefault()。
        val sdf = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
        return sdf.format(java.util.Date(ts))
    }

    fun base(symbol: String): String = symbol.removeSuffix("USDT").removeSuffix("BUSD").removeSuffix("USDC")
}
