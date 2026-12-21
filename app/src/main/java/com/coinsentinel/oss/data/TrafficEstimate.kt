package com.coinsentinel.oss.data

import java.util.Locale

/**
 * 中继（云函数等）月度出网流量估算。
 *
 * 为什么需要它：中继的免费额度只有 2 GB/月，超出要么停服要么扣钱，而用户完全
 * 看不到自己「再加两个币种」意味着多少流量。这里按实测参数给一个数量级正确的
 * 估算，让设置页能直接显示「约 1.05 GB / 2 GB」。
 *
 * 参数来源（v1.52 + 中继 v3 实测）：
 *   - `?fmt=2` 二维数组（中继 v4）：每个币种约 69 B
     *     （`["BTCUSDT","104260.00","2.35","1234567890.12","108800.00","99750.00"]`）
 *   - 响应头（HTTP/1.1 + date/content-type/cache-control/CORS）约 256 B
 *   - 中继单次最多接受 20 个 symbols（`slice(0, 20)`），超过要分批，每批都要再付一次头
 *   - 刷新间隔完全按用户设置（1–10 秒）；12 币 2 秒约 1.35 GB，1 秒约 2.7 GB
 *   - 费率/持仓量走 `fapi/v1/premiumIndex`，约 220 B，缓存 15 分钟
 *
 * 估算刻意取「亮屏时的最快频率」，即偏保守（实际熄屏会降到 5 秒）：
 * 宁可提示得高一点，也不要让用户以为 2 GB 很宽裕。
 */
object TrafficEstimate {

    /** 中继单次请求的 symbol 上限，与服务端 `slice(0, 20)` 对齐 */
    const val MAX_SYMBOLS_PER_CALL = 20

    /** 单个 HTTP 响应的固定开销（状态行 + date/content-type/cache-control/CORS）
     *  标定于 2026-10-22 的中继 v3 实测：v2 的 381 B 减去删掉的两行 CORS 82 B ≈ 299 B */
    const val HEADER_BYTES = 300L

    /** fmt=2 下每个币种贡献的 body 字节数（实测 4 币 278 B ≈ 69.5 B/币）
     *  v4 比 v3 多回 24h 高低价两个值，每币约 +20 B（`,"85630.10","80215.40"`）：
     *  没有这两个值，合约上的「距高低点 / 回撤 / 反弹」全部无法判定，
     *  这点流量换功能是划算的 —— 4 币 2 秒仍只有约 707 MB/月。 */
    const val BYTES_PER_SYMBOL = 68L

    /** premiumIndex 单个响应体（lastFundingRate / markPrice / indexPrice 等字段） */
    const val META_BYTES_PER_CALL = 220L

    /**
     * App 侧补拉费率/持仓量的间隔（`FundingApi.TTL_MS` = 15 分钟）。
     * 注意不是中继里 24h 统计的 `STATS_TTL_MS`（那是 60 秒，长驻实例内生效）。
     */
    const val META_TTL_SEC = 900

    /** 用户可选的刷新间隔范围（秒），与设置页的 1/2/3/5/10 五档对应 */
    const val MIN_INTERVAL_SEC = 1
    const val MAX_INTERVAL_SEC = 10

    /** 30 天 */
    const val SECONDS_PER_MONTH = 30L * 24 * 3600

    private const val MIB = 1024.0 * 1024.0

    /** 一轮要发几次请求：超过 20 个币种就分批 */
    fun callsPerRound(symbols: Int): Int {
        if (symbols <= 0) return 0
        return (symbols + MAX_SYMBOLS_PER_CALL - 1) / MAX_SYMBOLS_PER_CALL
    }

    /** 价格链路一轮的总字节数（各批的头分别计） */
    fun bytesPerRound(symbols: Int): Long {
        if (symbols <= 0) return 0
        var left = symbols
        var total = 0L
        while (left > 0) {
            val n = if (left > MAX_SYMBOLS_PER_CALL) MAX_SYMBOLS_PER_CALL else left
            total += HEADER_BYTES + BYTES_PER_SYMBOL * n
            left -= n
        }
        return total
    }

    /**
     * 实际生效的刷新间隔。
     *
     * 只夹到设置页允许的范围（1–10 秒），**不再额外加 2 秒下限**——
     * 合约链路已经完全按用户选择跑，估算再按 2 秒算就会和实际对不上。
     * 上限仍然要夹：配置里存成 99 时实际按 10 秒跑，不夹会低估十倍。
     */
    fun effectiveIntervalSec(refreshSec: Int): Int =
        refreshSec.coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)

    /**
     * 价格链路的月度流量（MB，1 MB = 1024×1024 B）。
     * [viaRelay] 为 false（价格走 Gate 直连）时返回 0。
     */
    fun priceMonthlyMb(symbols: Int, refreshSec: Int, viaRelay: Boolean): Double {
        if (!viaRelay || symbols <= 0) return 0.0
        val interval = effectiveIntervalSec(refreshSec).toDouble()
        val rounds = SECONDS_PER_MONTH / interval
        return rounds * bytesPerRound(symbols) / MIB
    }

    /**
     * 费率 / 持仓量的月度流量（MB）：每个币种每 [META_TTL_SEC] 秒一次。
     *
     * 不含两项零头：洞察页打开的 openInterest 第二个请求、`InsightApi`
     * 的 `fundingRate?limit=30`（约 2–3 KB/15 分钟）。合计不到 1%。
     */
    fun metaMonthlyMb(symbols: Int, viaRelay: Boolean): Double {
        if (!viaRelay || symbols <= 0) return 0.0
        val calls = SECONDS_PER_MONTH / META_TTL_SEC.toDouble() * symbols
        return calls * (HEADER_BYTES + META_BYTES_PER_CALL) / MIB
    }

    /** 人类可读的流量：0.4 GB / 860 MB / 12 MB */
    fun format(mb: Double): String = when {
        mb <= 0.0 -> "0"
        mb >= 1024.0 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
        mb >= 100.0 -> String.format(Locale.US, "%.0f MB", mb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        else -> String.format(Locale.US, "%.2f MB", mb)
    }

    /** 2 GB 免费额度 */
    const val FREE_QUOTA_MB = 2048.0

    fun quotaPercent(mb: Double): Int {
        if (mb <= 0.0) return 0
        val p = (mb / FREE_QUOTA_MB * 100.0).toInt()
        return if (p > 999) 999 else p
    }

    /**
     * 设置页展示的三行文案。
     *
     * 第一行价格链路，第二行指标链路，第三行合计与告警。
     */
    fun describe(
        symbols: Int,
        refreshSec: Int,
        priceViaRelay: Boolean,
        metaViaRelay: Boolean
    ): String {
        if (symbols <= 0) return "暂无监控币种，添加后这里会显示预估值"

        val price = priceMonthlyMb(symbols, refreshSec, priceViaRelay)
        val meta = metaMonthlyMb(symbols, metaViaRelay)
        val total = price + meta

        val batches = callsPerRound(symbols)
        val batchNote = if (batches > 1) " · $batches 批" else ""
        val line1 = if (priceViaRelay && symbols > 0) {
            "合约取价 ${format(price)}/月（${symbols} 币 · ${
                effectiveIntervalSec(refreshSec)
            } 秒/轮$batchNote）"
        } else {
            "合约取价 不占用中继额度（走 Gate 直连）"
        }

        val line2 = if (metaViaRelay && symbols > 0) {
            // 不含打开洞察页时每 60 秒一次的额外请求，以及 洞察页的费率历史。
            // 注意：v2.2 起持仓量改走独立的聚合接口，不再占用本中继额度，
            // 而 metaMonthlyMb 仍按"费率+持仓量"一起估，所以这个数会偏保守（估高）。
            "费率/持仓量 ${format(meta)}/月（不含洞察页；持仓量实际已改走聚合接口，此值偏保守）"
        } else {
            "费率 不占用中继额度（走 Gate 直连）；持仓量走聚合接口"
        }

        val line3 = when {
            total <= 0.0 -> "合计 0，中继额度完全省下"
            total > FREE_QUOTA_MB -> "合计 ${format(total)}，已超出 2 GB 免费额度 ${
                String.format(Locale.US, "%.0f", (total / FREE_QUOTA_MB - 1) * 100)
            }%"
            else -> "合计 ${format(total)} / 2 GB 免费额度（${quotaPercent(total)}%）"
        }

        val hint = if (symbols > MAX_SYMBOLS_PER_CALL) {
            "\n每批最多 $MAX_SYMBOLS_PER_CALL 个币种，拆批后每批都要多付一份响应头（约 $HEADER_BYTES B）"
        } else {
            ""
        }
        return line1 + "\n" + line2 + "\n" + line3 + hint
    }
}
