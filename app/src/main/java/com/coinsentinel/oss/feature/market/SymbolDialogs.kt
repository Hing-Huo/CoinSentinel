package com.coinsentinel.oss.feature.market

import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertCost
import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.ui.RuleDialog

/**
 * 币种弹窗组（从 MainActivity 抽出的第四块，重构 P3 move-only）。
 *
 * 包含：showSymbolMenu（长按/点击菜单）、
 * showCostExplain（为什么告警不是交易信号）、showModePicker（合约/现货切换）。
 * 与原实现逐字一致（with(act) 包装），文案与回测口径全部保留。
 */
class SymbolDialogs(private val act: MainActivity) {

    fun showSymbolMenu(symbol: String) = with(act) {
        val modeLabel = if (Store.isFutures(symbol)) "合约" else "现货"
        val items = arrayOf(
            "K 线走势",
            "市场洞察（价格 / 币安持仓量 / 资金费率）",
            "数据源：$modeLabel（点击切换）",
            "新建告警规则",
            "移除这个币种"
        )
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(symbol)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> trendDialog.show(symbol)
                    1 -> insightDialog.show(symbol)
                    2 -> showModePicker(symbol)
                    3 -> RuleDialog.show(this, symbol, null)
                    // 长按已改为拖动排序，移除入口挪到这里
                    else -> confirmRemoveSymbol(symbol)
                }
            }
            .show()
    }

    /**
     * 「为什么告警不是交易信号」说明。
     *
     * 这段不是套话，每一条都能在 tools/zhihu_quant_check.py 里复现：
     * 8 币 × 2022-10~2026-10 × 2h 原始 K 线，成本 taker 0.05% + 滑点 0.02%/边，
     * 信号 t 收盘产生、t+1 执行。数字写死在这里，改动须同步重跑脚本。
     */
    fun showCostExplain() = with(act) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val est = AlertCost.estimate(
            AlertHistory.all().map { it.at },
            System.currentTimeMillis(),
            Store.symbols.size.coerceAtLeast(1)
        )

        val body = buildString {
            append("【你现在的频率】\n")
            append(est.text().replace("\n", "\n"))
            append("\n")
            append(
                String.format(
                    java.util.Locale.US,
                    "（口径：单边 taker 0.05%% + 滑点 0.02%%，一次往返 %.2f%%）\n\n",
                    est.perTradeCostPct
                )
            )

            append("【频率为什么会决定生死】\n")
            append("同一套信号（EMA 20/60）在我们 8 个币 4 年的 2h 数据上：\n")
            append("  · 1h 跑：每年 79 笔，毛利 22.6% → 净 9.97%（成本吃掉 12.6 个点，56%）\n")
            append("  · 2h 跑：每年 38 笔，毛利 21.1% → 净 14.57%\n")
            append("  · 4h 跑：每年 18 笔，毛利 18.4% → 净 15.38%（成本只吃掉 3.1 个点）\n")
            append("  · 1d 跑：每年 3 笔，毛利 10.1% → 净 9.56%（笔数太少，信号被浪费）\n")
            append("所以加密里的成本边界大约在每年 40–80 笔，比 A 股的「200 次」低一半以上。\n\n")

            append("【2h 这个尺度是反转，不是动量】\n")
            append("过去 k 根 → 未来 h 根的秩相关，整张表几乎全负：\n")
            append("  · 过去 2h → 未来 2h：−0.054，而且 8 个币全部同号\n")
            append("  · 衰减很快：6h 降到 −0.030，12h 之后基本归零\n")
            append("  · 过去 48h → 未来 24h：−0.049，长回看同样偏反转\n")
            append("→ 追涨（顺着刚涨的方向做）在这个尺度上是系统性负期望；")
            append("超跌反弹的方向才对，但它只在 2–6 小时内还有效。\n\n")

            append("【急跌后反弹是真的，但做不成策略】\n")
            append("过去 12h 跌幅进最低 10% 的那组，未来 24h 中位 +0.37%、平均 +0.30%（8 币一致）。\n")
            append("可把它做成策略——滚动分位触发、持有 24h、t+1 执行、扣成本——")
            append("结果 8 个币里只有 1 个跑赢买入持有，中位 −3.84%/年。\n")
            append("加「只在 MA200 之上买」才转正（+2.17%），Calmar 仍只有 0.08（买入持有 0.30）。\n")
            append("→ 统计上显著，和扣完成本能不能赚，是两件事。\n\n")

            append("【所以这些告警该怎么用】\n")
            append("  · 当成「有事发生」的雷达：告诉你现在值得看一眼，不告诉你买还是卖。\n")
            append("  · 真想按它交易，先看单次平均幅度：不到 0.14% 就是亏的，")
            append("回测结果里已经直接标出来了。\n")
            append("  · 想降低成本，优先「降频」而不是「调参」——")
            append("把每币每周 4 次改成 2 次，成本直接减半，而信号质量几乎不变。\n")
            append("  · 别把多个规则同时触发的时刻当成更强的信号：那通常只是波动变大。\n\n")

            append("【这份结论的局限】\n")
            append("样本是 2022-10 → 2026-10 的单边牛市，换到熊市结论会变；")
            append("没算资金费率（8h 一次，年化常在 ±10% 量级）；")
            append("成交按 t+1 价格、未建模冲击成本。所以上面的数字是「量级参考」，不是精确承诺。")
        }

        val tv = TextView(this).apply {
            text = body
            setTextColor(getColor(R.color.text_dim))
            textSize = 13.0f
            setLineSpacing(0f, 1.18f)
            setPadding(dp(20), dp(6), dp(20), dp(6))
        }
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("为什么告警不是交易信号")
            .setView(sv)
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 每币种独立数据源：合约 / 现货，由用户明确选择 */
    fun showModePicker(symbol: String) = with(act) {
        val modes = arrayOf("futures", "spot")
        val labels = arrayOf("合约行情（永续）", "现货行情")
        val idx = if (Store.isFutures(symbol)) 0 else 1
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("$symbol 使用哪种行情")
            .setSingleChoiceItems(labels, idx) { d, which ->
                applySymbolMode(symbol, modes[which])
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}