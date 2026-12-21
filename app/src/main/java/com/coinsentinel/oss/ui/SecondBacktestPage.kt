package com.coinsentinel.oss.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.core.PageController
import com.coinsentinel.oss.core.UiKit
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.engine.SecondBacktest
import com.coinsentinel.oss.engine.SecondData
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 秒级急变回测页。
 *
 * 为什么单独做一页而不是塞进规则对话框：规则回测（[com.coinsentinel.oss.engine.Backtest]）
 * 复放的是「规则命中 + 多周期收益」，而急变模拟盘是一条**单持仓 + 冷却**的状态机，
 * 参数、撮合口径、统计量都不一样。混在一起会让两边都说不清。
 *
 * 数据来源三选一：内置 BTC 1 秒（3 小时）、内置 ETH 1 秒（70 分钟）、自己导入文件。
 * 内置数据的时间跨度只够验证逻辑，**不足以支撑「策略有效」的结论**，页面上直接写出来，
 * 避免把一段 3 小时的漂亮曲线当成证据。
 */
class SecondBacktestPage(act: MainActivity) : PageController(act) {

    private companion object {
        const val ASSET_BTC = "second_btc_1s.json"
        const val ASSET_ETH = "second_eth_1s.json"
        const val PREF = "second_backtest"
        const val MAX_POINTS = 480
    }

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)

    private lateinit var status: TextView
    private lateinit var resultBox: LinearLayout
    private lateinit var runBtn: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvExit: TextView
    private lateinit var tvDir: TextView

    /** 参数输入框：key 见 [keys] */
    private val fields = LinkedHashMap<String, EditText>()

    private var series: SecondData.Series? = null
    private var seq = 0
    private var running = false

    private var selMode = SecondBacktest.Mode.REVERSAL
    private var selExit = SecondBacktest.ExitMode.FIXED
    private var selDir = SecondBacktest.Direction.BOTH

    private val keys = listOf(
        "window", "trigger", "stop", "take", "trailAct", "trailRetrace",
        "hold", "cooldown", "balance", "margin", "leverage", "fee", "slip"
    )

    override fun show() {
        val scroll = ScrollView(act).apply { setBackgroundColor(0xFF161618.toInt()) }
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        scroll.addView(col)

        val title = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        title.addView(TextView(act).apply {
            text = "秒级回测"
            textSize = 18f
            setTextColor(cGold)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        title.addView(actionLink("导入文件") { act.importSecondData() })
        col.addView(title)

        status = TextView(act).apply {
            text = "选择数据源后开始"
            textSize = 10.5f
            setTextColor(cDim)
            setPadding(0, dp(4), 0, dp(8))
        }
        col.addView(status)

        // ---------- 数据源 ----------
        val srcCard = card("数据源")
        val chips = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        chips.addView(chip("内置 BTC 1s") { loadAsset(ASSET_BTC, "内置 BTC 1s", "BTCUSDT") })
        chips.addView(space(dp(6)))
        chips.addView(chip("内置 ETH 1s") { loadAsset(ASSET_ETH, "内置 ETH 1s", "ETHUSDT") })
        chips.addView(space(dp(6)))
        chips.addView(chip("导入文件…") { act.importSecondData() })
        srcCard.addView(chips)
        srcCard.addView(TextView(act).apply {
            text = "内置 BTC 覆盖 3 小时、ETH 覆盖 70 分钟 1 秒 K 线；样本太短，只能验证逻辑，" +
                "不能当成策略有效的证据。导入支持 K 线 JSON/CSV，也支持币安逐笔成交（aggTrades，" +
                "微秒时间戳）自动聚合成 1 秒。"
            textSize = 10f
            setTextColor(cFaint)
            setPadding(0, dp(6), 0, 0)
        })
        col.addView(srcCard)

        // ---------- 参数 ----------
        val pCard = card("条件")
        numRow(pCard, "window", "观察窗口（秒）", "60")
        numRow(pCard, "trigger", "触发幅度（%）", "0.5")
        tvDir = pickRow(pCard, "方向", selDir.label) {
            val opts = SecondBacktest.Direction.values()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("方向")
                .setItems(opts.map { it.label }.toTypedArray()) { _, w ->
                    selDir = opts[w]
                    tvDir.text = selDir.label
                }
                .show()
        }
        tvMode = pickRow(pCard, "开仓方向", selMode.label) {
            val opts = SecondBacktest.Mode.values()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("开仓方向")
                .setItems(opts.map { it.label }.toTypedArray()) { _, w ->
                    selMode = opts[w]
                    tvMode.text = selMode.label
                }
                .show()
        }
        tvExit = pickRow(pCard, "止盈方式", selExit.label) {
            val opts = SecondBacktest.ExitMode.values()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("止盈方式")
                .setItems(opts.map { it.label }.toTypedArray()) { _, w ->
                    selExit = opts[w]
                    tvExit.text = selExit.label
                }
                .show()
        }
        numRow(pCard, "stop", "止损（%）", "1")
        numRow(pCard, "take", "止盈（%）", "2")
        numRow(pCard, "trailAct", "回撤激活（%）", "1")
        numRow(pCard, "trailRetrace", "回撤比例（%）", "0.5")
        numRow(pCard, "hold", "最大持仓（秒）", "900")
        numRow(pCard, "cooldown", "冷却（秒）", "600")
        numRow(pCard, "balance", "初始资金（USDT）", "10000")
        numRow(pCard, "margin", "保证金比例（%）", "10")
        numRow(pCard, "leverage", "杠杆（倍）", "5")
        numRow(pCard, "fee", "手续费（%）", "0.05")
        numRow(pCard, "slip", "滑点（bps）", "2")
        col.addView(pCard)

        runBtn = TextView(act).apply {
            text = "开始回测"
            textSize = 14f
            setTextColor(0xFF161618.toInt())
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(act, R.drawable.bg_btn_gold)
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { run() }
        }
        col.addView(runBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        resultBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        col.addView(resultBox)

        restoreParams()
        saveParams()

        val dlg = AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        dialog = dlg
        dlg.setOnDismissListener {
            alive = false
            seq++
            ui.removeCallbacksAndMessages(null)
            saveParams()
            if (dialog === dlg) dialog = null
        }
        dlg.show()
    }

    // ---------------- 数据源 ----------------

    private fun loadAsset(asset: String, label: String, fallback: String) {
        if (running) return
        val my = ++seq
        status.setTextColor(cDim)
        status.text = "载入$label…"
        Thread {
            var text: String? = null
            var err: String? = null
            try {
                text = act.assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            val t = text
            val parsed = if (t == null) null else try {
                SecondData.parse(t, fallback, label)
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
                null
            }
            ui.post {
                if (!alive || my != seq) return@post
                onSeries(parsed, label, err)
            }
        }.start()
    }

    /** 文件选择器回包（MainActivity.onActivityResult → REQ_IMPORT_BT_DATA） */
    fun onFileText(text: String, name: String) {
        if (running) return
        val my = ++seq
        status.setTextColor(cDim)
        status.text = "解析 $name…"
        Thread {
            var parsed: SecondData.Series? = null
            var err: String? = null
            try {
                parsed = SecondData.parse(text, "BTCUSDT", name)
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            val p = parsed
            ui.post {
                if (!alive || my != seq) return@post
                onSeries(p, name, err)
            }
        }.start()
    }

    private fun onSeries(s: SecondData.Series?, label: String, err: String?) {
        if (s == null) {
            status.setTextColor(cRed)
            status.text = "载入失败：${err ?: "未知错误"}"
            return
        }
        series = s
        val from = if (s.bars.isEmpty()) 0L else s.bars.first().t
        val to = if (s.bars.isEmpty()) 0L else s.bars.last().t
        val gap = maxGap(s)
        status.setTextColor(cGreen)
        status.text = buildString {
            append(label).append(" · ").append(s.symbol).append(" · ")
            append(s.bars.size).append(" 根 · ")
            append(timeFmt.format(Date(from))).append(" → ")
            append(timeFmt.format(Date(to))).append(" · ")
            append(Fmt.f("%.1f 分钟", (to - from) / 60000.0))
            if (gap > 1) append(" · 最大缺口 ").append(gap).append(" 秒")
            if (s.dropped > 0) append(" · 丢弃 ").append(s.dropped).append(" 行")
            if (s.duplicates > 0) append(" · 去重 ").append(s.duplicates).append(" 行")
        }
    }

    private fun maxGap(s: SecondData.Series): Int {
        var gap = 0L
        for (i in 1 until s.bars.size) {
            val d = s.bars[i].t - s.bars[i - 1].t
            if (d > gap) gap = d
        }
        return (gap / 1000L).toInt()
    }

    // ---------------- 回测 ----------------

    private fun run() {
        if (running) return
        val s = series
        if (s == null || s.bars.isEmpty()) {
            status.setTextColor(cRed)
            status.text = "先选一个数据源"
            return
        }
        val p = readParams() ?: return
        val bad = p.validate()
        if (bad != null) {
            status.setTextColor(cRed)
            status.text = bad
            return
        }
        hideKeyboard()
        running = true
        runBtn.isEnabled = false
        runBtn.text = "计算中…"
        val my = ++seq
        Thread {
            val r = try {
                SecondBacktest.run(s.bars, p)
            } catch (e: Exception) {
                null
            }
            ui.post {
                running = false
                if (!alive) return@post
                runBtn.isEnabled = true
                runBtn.text = "开始回测"
                if (my != seq) return@post
                val res = r
                if (res == null) {
                    status.setTextColor(cRed)
                    status.text = "回测失败"
                } else {
                    render(res)
                }
            }
        }.start()
    }

    private fun readParams(): SecondBacktest.Params? {
        fun d(key: String, label: String): Double {
            val raw = fields[key]?.text?.toString()?.trim().orEmpty()
            return raw.toDoubleOrNull()
                ?: throw IllegalArgumentException("${label}要填数字")
        }
        return try {
            SecondBacktest.Params(
                windowSec = d("window", "观察窗口").toInt(),
                triggerPct = d("trigger", "触发幅度") / 100.0,
                mode = selMode,
                exitMode = selExit,
                direction = selDir,
                stopLossPct = d("stop", "止损") / 100.0,
                takeProfitPct = d("take", "止盈") / 100.0,
                trailActivationPct = d("trailAct", "回撤激活") / 100.0,
                trailRetracePct = d("trailRetrace", "回撤比例") / 100.0,
                maxHoldingSec = d("hold", "最大持仓").toInt(),
                cooldownSec = d("cooldown", "冷却").toInt(),
                initialBalance = d("balance", "初始资金"),
                marginFraction = d("margin", "保证金比例") / 100.0,
                leverage = d("leverage", "杠杆"),
                feeRate = d("fee", "手续费") / 100.0,
                slippageBps = d("slip", "滑点")
            )
        } catch (e: IllegalArgumentException) {
            status.setTextColor(cRed)
            status.text = e.message
            null
        }
    }

    private fun render(r: SecondBacktest.Result) {
        resultBox.removeAllViews()
        val st = r.stats

        val head = card("结果")
        val m1 = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        m1.addView(metric("交易", "${st.trades} 笔", cText), weight())
        m1.addView(metric("胜率", if (st.trades > 0) Fmt.f("%.1f%%", st.winRate) else "—",
            if (st.winRate >= 50) cGreen else cRed), weight())
        m1.addView(metric("净盈亏", "${if (st.netPnl >= 0) "+" else ""}${Fmt.f("%,.2f", st.netPnl)}",
            if (st.netPnl >= 0) cGreen else cRed), weight())
        head.addView(m1)

        val m2 = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        m2.addView(metric("总收益率", Fmt.pct(st.totalReturnPct),
            if (st.totalReturnPct >= 0) cGreen else cRed), weight())
        m2.addView(metric("最大回撤", Fmt.f("%.2f%%", st.maxDrawdownPct), cRed), weight())
        m2.addView(metric("盈亏比", if (st.profitFactor.isInfinite()) "∞"
            else Fmt.f("%.2f", st.profitFactor), cText), weight())
        head.addView(m2)

        head.addView(kv("样本", "${st.bars} 根 · ${Fmt.f("%.1f", st.spanSec / 60.0)} 分钟 · " +
            "${timeFmt.format(Date(st.fromTs))} → ${timeFmt.format(Date(st.toTs))}"))
        if (st.maxGapSec > 1) head.addView(kv("数据缺口", "${st.maxGapSec} 秒", cRed))
        head.addView(kv("信号", "${st.signals} 段 · 冷却拦截 ${st.blocked} 段" +
            if (st.forceClosed) " · 末尾强平" else ""))
        head.addView(kv("持仓", "平均 ${Fmt.f("%.0f", st.avgHoldSec)} 秒 · 最长 ${st.maxHoldSec} 秒"))
        head.addView(kv("佣金滑点", "手续费 ${Fmt.f("%.2f", r.params.feeRate * 100)}% · " +
            "滑点 ${Fmt.f("%.1f", r.params.slippageBps)} bps · " +
            "名义 ${Fmt.f("%,.0f", r.params.initialBalance)} × ${Fmt.f("%.0f", r.params.marginFraction * 100)}% × " +
            "${Fmt.f("%.1f", r.params.leverage)}x"))
        head.addView(kv("口径", "${r.params.windowSec} 秒窗口 · 触发 ${Fmt.f("%.2f", r.params.triggerPct * 100)}% · " +
            "${r.params.mode.label} · ${r.params.exitMode.label} · ${r.params.direction.label}"))
        resultBox.addView(head)

        if (r.equity.size >= 2) {
            val curve = card("权益曲线")
            val v = downsample(r.equity, MAX_POINTS)
            curve.addView(SparkView(act).apply {
                setFilled(true)
                setData(v, if (st.netPnl >= 0) cGreen else cRed)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(90)
            ).apply { topMargin = dp(6) })
            curve.addView(kv("区间", "${Fmt.f("%,.2f", v.minOrNull() ?: 0.0)} → " +
                "${Fmt.f("%,.2f", v.lastOrNull() ?: 0.0)} USDT"))
            resultBox.addView(curve)
        }

        if (r.trades.isNotEmpty()) {
            val tc = card("成交明细（最近 20 笔）")
            for (t in r.trades.takeLast(20).reversed()) {
                val color = if (t.pnl >= 0) cGreen else cRed
                tc.addView(kv(
                    "${timeFmt.format(Date(t.entryTs))} ${t.side} ${t.reason}",
                    "${Fmt.price(t.entryPx)} → ${Fmt.price(t.exitPx)} · " +
                        "${t.holdSec}s · ${if (t.pnl >= 0) "+" else ""}${Fmt.f("%,.2f", t.pnl)} USDT" +
                        " (${Fmt.pct(t.returnOnMarginPct)})",
                    color
                ))
            }
            resultBox.addView(tc)
        }

        resultBox.addView(TextView(act).apply {
            text = "说明：按每根 1 秒 K 线的收盘价撮合，止损止盈都在触发的那一秒收盘成交，" +
                "不猜同一根 K 线里的先后顺序。样本不足 3 小时，结果只用于验证撮合口径与参数敏感性。"
            textSize = 10f
            setTextColor(cFaint)
            setPadding(dp(2), 0, dp(2), 0)
        })
    }

    private fun downsample(v: List<Double>, max: Int): DoubleArray {
        if (v.size <= max) return v.toDoubleArray()
        val step = v.size.toDouble() / max
        return DoubleArray(max) { i -> v[minOf((i * step).toInt(), v.size - 1)] }
    }

    // ---------------- 参数持久化 ----------------

    private fun prefs() = act.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun defaults(key: String): String = when (key) {
        "window" -> "60"
        "trigger" -> "0.5"
        "stop" -> "1"
        "take" -> "2"
        "trailAct" -> "1"
        "trailRetrace" -> "0.5"
        "hold" -> "900"
        "cooldown" -> "600"
        "balance" -> "10000"
        "margin" -> "10"
        "leverage" -> "5"
        "fee" -> "0.05"
        "slip" -> "2"
        else -> "0"
    }

    private fun restoreParams() {
        val p = prefs()
        for (k in keys) fields[k]?.setText(p.getString("p_$k", null) ?: defaults(k))
        selMode = runCatching {
            SecondBacktest.Mode.valueOf(p.getString("mode", null) ?: "")
        }.getOrDefault(SecondBacktest.Mode.REVERSAL)
        selExit = runCatching {
            SecondBacktest.ExitMode.valueOf(p.getString("exit", null) ?: "")
        }.getOrDefault(SecondBacktest.ExitMode.FIXED)
        selDir = runCatching {
            SecondBacktest.Direction.valueOf(p.getString("dir", null) ?: "")
        }.getOrDefault(SecondBacktest.Direction.BOTH)
        tvMode.text = selMode.label
        tvExit.text = selExit.label
        tvDir.text = selDir.label
    }

    private fun saveParams() {
        if (!::tvMode.isInitialized) return
        val e = prefs().edit()
        for (k in keys) fields[k]?.let { e.putString("p_$k", it.text.toString()) }
        e.putString("mode", selMode.name)
        e.putString("exit", selExit.name)
        e.putString("dir", selDir.name)
        e.apply()
    }

    // ---------------- 视图辅助 ----------------
    // card / row / weight / metric / kv 委托给 UiKit（唯一实现）；
    // chip / numRow / pickRow / space 是回测页特有的输入控件，留在本页。

    private fun card(title: String): LinearLayout = UiKit.card(act, ::dp, title, cGold)

    private fun space(w: Int) = View(act).apply {
        layoutParams = LinearLayout.LayoutParams(w, 1)
    }

    private fun weight() = UiKit.weight()

    private fun chip(text: String, onClick: () -> Unit): TextView = TextView(act).apply {
        this.text = text
        textSize = 11.5f
        setTextColor(cText)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = ContextCompat.getDrawable(act, R.drawable.bg_chip)
        setOnClickListener { onClick() }
    }

    private fun numRow(parent: LinearLayout, key: String, label: String, initial: String) {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        row.addView(TextView(act).apply {
            text = label
            textSize = 12f
            setTextColor(cDim)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val et = EditText(act).apply {
            textSize = 13f
            setTextColor(cText)
            setHintTextColor(cFaint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setSingleLine()
            gravity = Gravity.END
            setText(initial)
        }
        fields[key] = et
        row.addView(et, LinearLayout.LayoutParams(dp(104), dp(38)))
        parent.addView(row)
    }

    private fun pickRow(parent: LinearLayout, label: String, initial: String, onClick: () -> Unit): TextView {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        row.addView(TextView(act).apply {
            text = label
            textSize = 12f
            setTextColor(cDim)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val tv = TextView(act).apply {
            text = initial
            textSize = 13f
            setTextColor(cGold)
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            setOnClickListener { onClick() }
        }
        row.addView(tv, LinearLayout.LayoutParams(dp(104), dp(38)))
        parent.addView(row)
        return tv
    }

    private fun metric(label: String, value: String, color: Int): LinearLayout =
        UiKit.metric(act, label, value, color)

    private fun kv(k: String, v: String, color: Int = cDim): TextView =
        UiKit.kv(act, ::dp, k, v, color)

    private fun hideKeyboard() {
        try {
            val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(runBtn.windowToken, 0)
        } catch (e: Exception) {
            // 输入法不可用不影响回测
        }
    }
}