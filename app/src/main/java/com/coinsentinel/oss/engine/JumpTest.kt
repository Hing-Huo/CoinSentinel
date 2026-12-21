package com.coinsentinel.oss.engine

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 跳变检验（Lee & Mykland 2008），用来把「大 K 线」拆成两种性质完全不同的东西。
 *
 * 依据决策基线 C2：2h 尺度上，被判为跳变的那根之后 24 小时波动**低于**同等大小的正常波动，
 * 8/8 币一致（BTC 1.39× vs 2.25×、BNB 1.58× vs 2.62×）。
 *
 * 直观解释：跳变是**一次性冲击**（新闻、清算），打完就进入新位置；
 * 而「同等大小但属正常波动放大」说明波动率状态已经上来了，后面还会继续颠。
 *
 * 所以告警的紧迫度应该**跟是不是跳变反着来**——
 * 这是本项目里唯一一条「反直觉但 8/8 币验证过」的结论。
 */
object JumpTest {

    /** 局部波动的窗口长度。论文常用 16–270，2h 尺度取 24（= 两天） */
    const val K = 24

    /** 显著性水平 */
    const val ALPHA = 0.01

    /** 值得单独告警的幅度门槛（对数收益）。2h ATR 中位约 1.34%，2% ≈ 1.5 ATR */
    const val BIG_MOVE = 0.02

    /** Gumbel 的 -log(-log(1-α))，1% 时约 4.6001 */
    private fun gumbelQuantile(alpha: Double): Double = -ln(-ln(1.0 - alpha))

    /**
     * 给定样本量算判定阈值。
     *
     * ξ = C_n + S_n · (−log(−log(1−α)))，其中 C_n = √(2·ln n)、**S_n = 1/√(2·ln n)**。
     *
     * S_n 是 Gumbel 分布的**尺度**参数，必须与 C_n 同阶。历史上这里写成 `1/(2·ln n)`，
     * 尺度小了 √(2 ln n) 倍：n=1100 时阈值 4.07 而非 4.97，声称 α=1% 实际约 5%，
     * 且会把"局部波动的 4σ 大棒"误判成跳变 —— 而跳变在 Notifier 里是降级（不响铃），
     * 于是最大的那几根 K 线反而被静默掉。
     *
     * n 越大阈值越高（样本越多，越不允许偶然的极值冒充跳变）。
     */
    fun threshold(n: Int, alpha: Double = ALPHA): Double {
        val nn = n.coerceAtLeast(3).toDouble()
        val cn = sqrt(2.0 * ln(nn))
        val sn = 1.0 / cn
        return cn + sn * gumbelQuantile(alpha)
    }

    data class Result(
        val isJump: Boolean,
        /** |L| 统计量 */
        val stat: Double,
        /** 阈值 ξ */
        val threshold: Double,
        /** 这一根的对数收益 */
        val ret: Double,
        /** 局部波动率（对数收益标准差） */
        val sigma: Double,
        /** 幅度是否达到「值得告警」的级别 */
        val bigMove: Boolean
    )

    /** 收盘后判定：最后一根已收盘 K 线是不是跳变 */
    fun evaluate(
        candles: List<Backtest.Candle>,
        nowMs: Long = System.currentTimeMillis(),
        k: Int = K
    ): Result? {
        val closed = closedOnly(candles, nowMs) ?: return null
        return build(closed, closed.last().close, k, live = false)
    }

    /**
     * 盘中判定：拿**当前价**当这一根还没收的 close。
     *
     * 告警是实时发生的，等 2h 收盘再判定就晚了两个小时。
     * 这里只用已收盘的历史算 σ（尺子不能被自己污染），
     * 用实时价算收益——所以它会随价格变化，但在 2% 门槛以上才生效，抖动不影响结论。
     */
    fun evaluateLive(
        candles: List<Backtest.Candle>,
        price: Double,
        nowMs: Long = System.currentTimeMillis(),
        k: Int = K
    ): Result? {
        if (price <= 0.0) return null
        val closed = closedOnly(candles, nowMs) ?: return null
        return build(closed, price, k, live = true)
    }

    private fun closedOnly(candles: List<Backtest.Candle>, nowMs: Long): List<Backtest.Candle>? {
        // 未收盘那根的 H/L/C 都还在变，拿它当历史会把尺子搞歪
        val closed = candles.filter { it.t + 7_200_000L <= nowMs }
        return if (closed.size < K + 2) null else closed
    }

    /**
     * @param lastPrice 待判定的价格：live=true 时是当前价（还没收的那根），
     *                  live=false 时无意义（直接用最后一根已收盘 K 线自己的收益）
     */
    private fun build(
        closed: List<Backtest.Candle>,
        lastPrice: Double,
        k: Int,
        live: Boolean
    ): Result? {
        if (closed.size < k + 2) return null

        // 收益序列：closed 内部相邻两根，live 时再追加「当前价 vs 最后一根收盘」
        val rets = ArrayList<Double>(closed.size)
        for (i in 1 until closed.size) {
            val a = closed[i - 1].close
            val b = closed[i].close
            if (a <= 0.0 || b <= 0.0) return null
            rets.add(ln(b / a))
        }
        if (live) {
            val lastClose = closed.last().close
            if (lastClose <= 0.0) return null
            val tail = ln(lastPrice / lastClose)
            if (!tail.isFinite()) return null
            rets.add(tail)
        }
        if (rets.size < k) return null

        val i = rets.size - 1              // 待判定的那个收益
        // 双幂变差：只用 i 之前的历史算 σ。
        // 若用普通标准差，那根跳变会把自己的尺子抬高，反而测不出来（这就是这个检验的核心）。
        var bpv = 0.0
        var cnt = 0
        var j = i - 1
        while (j >= 1 && cnt < k - 2) {
            bpv += abs(rets[j]) * abs(rets[j - 1])
            cnt++
            j--
        }
        if (cnt < 2) return null
        val varI = (Math.PI / 2.0) * bpv / cnt
        if (varI <= 0.0) return null
        val sigma = sqrt(varI)

        val r = rets[i]
        val stat = abs(r) / sigma
        val th = threshold(rets.size + 1)
        return Result(
            isJump = stat > th,
            stat = stat,
            threshold = th,
            ret = r,
            sigma = sigma,
            bigMove = abs(r) >= BIG_MOVE
        )
    }

    /** 告警分级：决定这条告警该升级、降级还是照常 */
    enum class Grade {
        /** 跳变 + 大棒：一次性冲击，事后会平静 → 降级（不响铃、不弹浮层） */
        JUMP,

        /** 非跳变 + 大棒：波动率状态上升的一部分 → 升级（正常响铃） */
        NORMAL_BIG,

        /** 幅度不够，谈不上冲击 → 照常 */
        SMALL
    }

    fun grade(result: Result?): Grade {
        if (result == null || !result.bigMove) return Grade.SMALL
        return if (result.isJump) Grade.JUMP else Grade.NORMAL_BIG
    }

    /** 通知里追加的一句说明，空串表示不需要说明 */
    fun note(result: Result?): String {
        if (result == null || !result.bigMove) return ""
        return if (result.isJump) {
            "一次性冲击 · 事后通常迅速平静"
        } else {
            "波动率状态上升 · 后续大概率延续"
        }
    }
}
