package com.coinsentinel.oss.ui

/**
 * 迷你走势线的数据装配（纯函数，可单测）。
 *
 * 设计底线：**图上每一个点都必须对应真实发生过的一个价格**。
 *  - 周期 ≥ 1 分钟：只用交易所同周期 K 线的收盘价（[bucketize] 处理 K 线开盘时间），
 *    当前还没收盘的那一桶由实时成交价覆盖（见 [MarketAdapter.SparkSeries.replaceWith]）；
 *  - 1 秒周期：交易所不提供 1s K 线，只用本地落库的真实秒级采样，
 *    缺的秒就留空断线，不拿相邻价格去「补」出一个看起来连续的形状。
 *
 * 旧实现（v2.12.0）把本地任意时刻的采样点、交易所 K 线、补缺口 K 线混在一条线里，
 * 且实时价用「采样时刻」而不是「成交时刻」落桶——同一条线前后段口径不一致，
 * 看起来像走势、实际对不上真实价格路径。v2.12.1 起统一在这里做桶对齐。
 */
internal object SparkData {

    /**
     * 把 (时间戳, 价格) 序列按 [intervalMs] 分桶，同一桶保留**最后一条**（最接近桶末的价）。
     *
     * - K 线传开盘时间：1m/5m/15m/30m/2h 的开盘时间都对齐到桶边界，桶号 = ts / intervalMs；
     *   若拿到的是更细粒度的 K 线（同一桶多根），后一根收盘价覆盖前一根，结果仍是桶末收盘。
     * - 秒级采样传采样时刻：1 分钟桶里保留该分钟最后一笔真实成交价。
     * - 只保留 [nowBucket] 往前数 [points] 个桶；窗口外、时间戳非法、价格非正/非有限一律丢弃。
     *
     * 输入不要求有序：内部按时间升序排一遍再覆盖，避免上游乱序时「旧值盖掉新值」。
     */
    fun bucketize(
        rows: List<Pair<Long, Double>>,
        intervalMs: Long,
        nowBucket: Long,
        points: Int
    ): Map<Long, Float> {
        if (intervalMs <= 0L || points <= 0) return emptyMap()
        val oldest = nowBucket - (points - 1)
        val out = LinkedHashMap<Long, Float>(points * 2)
        for ((ts, v) in rows.sortedBy { it.first }) {
            if (ts <= 0L || !v.isFinite() || v <= 0.0) continue
            val b = ts / intervalMs
            if (b < oldest || b > nowBucket) continue
            out[b] = v.toFloat()
        }
        return out
    }
}
