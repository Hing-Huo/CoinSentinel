package com.coinsentinel.ui

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.data.AlertCost
import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.ExtraCond
import com.coinsentinel.data.LinkCond
import com.coinsentinel.data.Numbers
import com.coinsentinel.data.RuleType
import com.coinsentinel.data.RuleSpecs
import com.coinsentinel.data.RuleWindow
import com.coinsentinel.data.Severity
import com.coinsentinel.data.Store
import com.coinsentinel.engine.Backtest
import com.coinsentinel.net.KlineApi
import java.util.UUID

/**
 * 告警规则编辑弹窗。
 *
 * 从 MainActivity 搬出来的独立模块（原三百行）。这里只做「收集输入 → 存规则」，
 * 保存后的刷新与服务唤醒由 MainActivity 的回调完成，行为与搬移前完全一致。
 */
object RuleDialog {

    private data class RuleTemplate(
        val name: String,
        val type: RuleType,
        val value: Double,
        val windowSec: Int = 60,
        val dir: Int = 1,
        val far: Boolean = false
    )

    /**
     * 回测样本长度档位。
     *
     * 全部保证「命中后 30 分钟」这个观察窗口至少有一根 K 线可看，
     * 否则胜率会变成「命中后 4 小时是否还朝那走」，和线上一分钟的判定完全两码事。
     *
     * 早先写死 2000 根 5 分钟（6.9 天）：一条每天触发一次的条件只能拿到个位数样本，
     * 用户照着胜率改阈值等于在噪声上调参。
     */
    private data class Span(
        val label: String,
        val interval: String,
        val bars: Int,
        /** 单根 K 线的秒数，用于把「30 分钟观察期」换算成根数 */
        val barSec: Int
    ) {
        /** 文案里要写清粒度，否则用户会把 15 分钟粒度的结论当成 5 分钟 */
        val granularity: String
            get() = when (barSec) {
                300 -> "5 分钟"
                900 -> "15 分钟"
                3600 -> "1 小时"
                else -> "${barSec / 60} 分钟"
            }

        /** 观察期固定 30 分钟，按粒度换算成根数（粗粒度下至少 1 根） */
        val horizonBars: Int
            get() = (1800 / barSec).coerceAtLeast(1)
    }

    private val SPANS = listOf(
        Span("近 10 天（5 分钟 K 线）", "5m", 2_880, 300),
        Span("近 30 天（5 分钟 K 线）", "5m", 8_640, 300),
        Span("近 90 天（5 分钟 K 线）", "5m", 25_920, 300),
        Span("近 1 年（15 分钟 K 线）", "15m", 35_040, 900)
    )

    /**
     * 新建规则时的快捷模板。
     *
     * 阈值不是拍脑袋定的：用 365 天 15 分钟 K 线在 BTC/ETH/BNB/SOL 上跑过一遍，
     * 每个模板后面的数字是「4 个币合计每周触发次数」——这是决定会不会被吵到的
     * 唯一指标，比胜率更实际（这类规则的回测胜率普遍在 42–51%，看不出差异）。
     *
     * 上一版有两个模板明显是噪音源：
     *   - 「插针 0.5%」实测每周 142.8 次（单币一天 5 次），已提到 1.8%
     *   - 「放量 3×」每周 24 次，已提到 8×（每周约 2 次）
     *
     * 另外新增两个实测表现最好的：回撤 3%（唯一在 4 个币上平均收益都为正）、
     * 反弹 5%（平均 +0.098%）。
     */
    private val TEMPLATES = listOf(
        // 24h 涨跌用窗口 86400 表示，和「N 秒急涨跌」是同一个类型
        RuleTemplate("涨 5%", RuleType.CHANGE, 5.0, RuleType.DAY_SEC, dir = 1),   // 每周约 2
        RuleTemplate("跌 5%", RuleType.CHANGE, 5.0, RuleType.DAY_SEC, dir = -1),  // 每周约 2.5
        RuleTemplate("急涨 1.5%/60s", RuleType.CHANGE, 1.5, 60, dir = 1),         // 每周约 1.3
        RuleTemplate("急跌 1.5%/60s", RuleType.CHANGE, 1.5, 60, dir = -1),        // 每周约 1.2
        RuleTemplate("回撤 3%", RuleType.NEAR_EXTREME, 3.0, dir = 1, far = true), // 每周约 2.5
        RuleTemplate("反弹 5%", RuleType.NEAR_EXTREME, 5.0, dir = -1, far = true),// 每周约 1.1
        RuleTemplate("接近新高 2%", RuleType.NEAR_EXTREME, 2.0, dir = 1),         // 每周约 3
        RuleTemplate("接近新低 2%", RuleType.NEAR_EXTREME, 2.0, dir = -1),        // 每周约 3.4
        RuleTemplate("放量 2.5×/10min", RuleType.VOLUME_SURGE, 2.5, 600),          // 每周约 3–9（带方向）
        RuleTemplate("插针 1.8%/60s", RuleType.WICK_SPIKE, 1.8, 60),              // 每周约 4.7
        RuleTemplate("买盘 60%", RuleType.TAKER_SURGE, 60.0, 300)
    )

    fun show(act: MainActivity, presetSymbol: String?, existing: AlertRule?) {
        if (Store.symbols.isEmpty()) {
            act.toast("请先添加监控币种")
            return
        }
        val p = act.px(16)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, act.px(4), p, 0)
        }

        var selSymbol = presetSymbol ?: Store.symbols.first()
        var selType = existing?.type ?: RuleType.CROSS
        // 方向与「靠近/远离」：类型收敛后它们是字段，不再是两个枚举值
        var selDir = existing?.dir ?: 1
        var selFar = existing?.far ?: false

        fun addLabel(t: String) {
            root.addView(TextView(act).apply {
                text = t
                textSize = 11f
                setTextColor(act.C_DIM)
                setPadding(act.px(2), act.px(12), 0, act.px(6))
            })
        }

        fun makePicker(initial: String, onPick: (String) -> Unit): TextView {
            val tv = TextView(act).apply {
                text = initial
                textSize = 14f
                setTextColor(act.C_TEXT)
                background = ContextCompat.getDrawable(act, R.drawable.bg_input)
                setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            }
            tv.setOnClickListener {
                val items = Store.symbols.toTypedArray()
                AlertDialog.Builder(act, R.style.DialogTheme)
                    .setTitle("选择币种")
                    .setItems(items) { _, which ->
                        val v = items[which]
                        tv.text = v
                        onPick(v)
                    }
                    .show()
            }
            return tv
        }

        addLabel("监控币种")
        val tvSymbol = makePicker(selSymbol) { selSymbol = it }
        root.addView(tvSymbol, LinearLayout.LayoutParams(-1, act.px(44)))

        addLabel("触发条件")
        val tvType = TextView(act).apply {
            text = selType.label
            textSize = 14f
            setTextColor(act.C_TEXT)
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
        }
        root.addView(tvType, LinearLayout.LayoutParams(-1, act.px(44)))

        // ---------- 方向 ----------
        // 一个下拉装下「向上/向下」和「靠近/远离」两种选择：
        // 拆成两个下拉时，用户在「接近高点」和「自高点回撤」之间要连点两次，
        // 而这两个选项本来就是同一件事的两面（距离的不等号方向相反）。
        val dirBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        dirBox.addView(TextView(act).apply {
            text = "方向"
            textSize = 11f
            setTextColor(act.C_DIM)
            setPadding(act.px(2), act.px(12), 0, act.px(6))
        })
        val tvDir = TextView(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
        }
        dirBox.addView(tvDir, LinearLayout.LayoutParams(-1, act.px(44)))
        root.addView(dirBox, LinearLayout.LayoutParams(-1, -2))

        // 选项 → (dir, far)。far 只有「距 24h 极值」用得上。
        // 具体有哪些方向由类型自己的 RuleSpec 声明，弹窗不再按类型写 when：
        // 新增策略时这里不用改，也就不会出现「能选方向但引擎不认」的错配
        fun dirOptions(): List<Pair<String, Pair<Int, Boolean>>> =
            RuleSpecs.of(selType).dirOptions.map { it.label to (it.dir to it.far) }

        fun syncDir() {
            val opts = dirOptions()
            dirBox.visibility = if (opts.isEmpty()) View.GONE else View.VISIBLE
            if (opts.isEmpty()) return
            // 换了类型后旧的方向可能不存在（例如「向下跌破」切到「涨跌幅」仍然合法，
            // 但「自高点回撤」切到「价格穿越」就没有 far 这个概念了）→ 落到第一项
            if (opts.none { it.second.first == selDir && it.second.second == selFar }) {
                selDir = opts[0].second.first
                selFar = opts[0].second.second
            }
            tvDir.text = opts.firstOrNull { it.second.first == selDir && it.second.second == selFar }
                ?.first ?: opts[0].first
        }

        tvDir.setOnClickListener {
            val opts = dirOptions()
            if (opts.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("方向")
                .setItems(opts.map { it.first }.toTypedArray()) { _, which ->
                    selDir = opts[which].second.first
                    selFar = opts[which].second.second
                    tvDir.text = opts[which].first
                }
                .show()
        }

        addLabel("阈值")
        val etValue = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            if (existing != null) setText(existing.threshold.toString())
        }
        root.addView(etValue, LinearLayout.LayoutParams(-1, act.px(44)))

        val windowBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val tvWindowLabel = TextView(act).apply {
            text = "观察窗口（秒）"
            textSize = 11f
            setTextColor(act.C_DIM)
            setPadding(act.px(2), act.px(12), 0, act.px(6))
        }
        windowBox.addView(tvWindowLabel)
        val etWindow = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            // 唐奇安的窗口按「根」显示，其余按秒；存的一律是秒。
            // 注意 defaultWindow 本身就是**显示单位**，不能再过一遍 displayWindow
            // （20 根会被当成 20 秒折成 0 根）
            val initSpec = RuleSpecs.of(selType)
            setText(
                if (existing != null) initSpec.displayWindow(existing.windowSec).toString()
                else initSpec.defaultWindow.toString()
            )
        }
        windowBox.addView(etWindow, LinearLayout.LayoutParams(-1, act.px(44)))
        root.addView(windowBox, LinearLayout.LayoutParams(-1, -2))

        // ---------- 附加条件（与主条件同时成立才报警）----------
        var selExtra = existing?.extra ?: ExtraCond.NONE
        // 方向并进同一个下拉：涨/跌、增/减、正/负费率本来就是同一个字段的两种取法
        var selExtraDir = existing?.extraDir ?: 1
        addLabel("附加条件（可选：与主条件同时成立才报警）")
        val tvExtra = TextView(act).apply {
            text = "无条件"
            textSize = 14f
            setTextColor(act.C_TEXT)
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
        }
        root.addView(tvExtra, LinearLayout.LayoutParams(-1, act.px(44)))

        val extraBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val tvExtraHint = TextView(act).apply {
            text = ""
            textSize = 10f
            setTextColor(act.C_DIM)
            setPadding(act.px(2), act.px(6), 0, 0)
        }
        val etExtraValue = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            if (existing != null && existing.extra != ExtraCond.NONE) {
                setText(existing.extraValue.toString())
            }
        }
        extraBox.addView(etExtraValue, LinearLayout.LayoutParams(-1, act.px(44)))
        extraBox.addView(tvExtraHint)
        root.addView(extraBox, LinearLayout.LayoutParams(-1, -2))

        fun extraLabel(): String = when (selExtra) {
            ExtraCond.NONE -> "无条件"
            ExtraCond.PRICE_ABOVE -> "且价格高于"
            ExtraCond.PRICE_BELOW -> "且价格低于"
            ExtraCond.CHANGE -> if (selExtraDir >= 0) "且涨幅 ≥" else "且跌幅 ≥"
            ExtraCond.FUNDING -> if (selExtraDir >= 0) "且费率 ≥" else "且费率 ≤ -x"
        }

        fun syncExtra() {
            extraBox.visibility = if (selExtra == ExtraCond.NONE) View.GONE else View.VISIBLE
            etExtraValue.hint = when (selExtra) {
                ExtraCond.PRICE_ABOVE, ExtraCond.PRICE_BELOW -> "价格，如 76000"
                ExtraCond.CHANGE ->
                    if (selExtraDir >= 0) "涨幅百分比，如 3" else "跌幅百分比，如 3"
                ExtraCond.FUNDING ->
                    if (selExtraDir >= 0) "费率百分比，如 0.05（多头过热）"
                    else "费率百分比，如 0.05（判负，空头过热）"
                ExtraCond.NONE -> ""
            }
            tvExtraHint.text = when {
                selExtra == ExtraCond.NONE -> ""
                selExtra == ExtraCond.FUNDING && selExtraDir >= 0 ->
                    "资金费率每 8 小时结算一次，费率偏高通常意味着多头过热；数据取不到时不拦报警"
                selExtra == ExtraCond.FUNDING ->
                    "填正数，实际判断「费率 ≤ -你填的值」，即空头过热；数据取不到时不拦报警"
                else -> ""
            }
            tvExtra.text = extraLabel()
        }
        syncExtra()

        tvExtra.setOnClickListener {
            // 无条件 + 每种条件的两个方向，一次性列出来：
            // 分成「条件」和「方向」两级下拉，选「跌幅」要多点一次，还容易漏看方向
            val opts = listOf(
                Triple("无条件", ExtraCond.NONE, 1),
                Triple("且价格高于", ExtraCond.PRICE_ABOVE, 1),
                Triple("且价格低于", ExtraCond.PRICE_BELOW, 1),
                Triple("且涨幅 ≥", ExtraCond.CHANGE, 1),
                Triple("且跌幅 ≥", ExtraCond.CHANGE, -1),
                Triple("且费率 ≥", ExtraCond.FUNDING, 1),
                Triple("且费率 ≤ -x", ExtraCond.FUNDING, -1)
            )
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("附加条件")
                .setItems(opts.map { it.first }.toTypedArray()) { _, which ->
                    selExtra = opts[which].second
                    selExtraDir = opts[which].third
                    syncExtra()
                }
                .show()
        }

        fun syncHint() {
            val spec = RuleSpecs.of(selType)
            // 提示、标签、窗口单位全部来自类型规格：唐奇安的窗口是「根」，
            // 其余是「秒」，写死在弹窗里迟早会出现单位错配
            etValue.hint = spec.thresholdHint(selDir, selFar)
            tvWindowLabel.text = spec.windowLabel
            // 这里刻意不动输入框：换类型时由下面的「类型默认值」统一重填，
            // 原地做单位换算会把用户在旧类型里填的数悄悄改成另一个量级
            windowBox.visibility = if (selType.needWindow) View.VISIBLE else View.GONE
            syncDir()
        }
        syncHint()

        // ---------- 打扰级别 ----------
        var selSeverity = existing?.severity ?: Severity.RING
        addLabel("打扰级别（夜间静音开启时，只有「响铃」级别会真的响）")
        val tvSeverity = TextView(act).apply {
            text = selSeverity.label
            textSize = 14f
            setTextColor(act.C_TEXT)
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
        }
        root.addView(tvSeverity, LinearLayout.LayoutParams(-1, act.px(44)))
        tvSeverity.setOnClickListener {
            val items = Severity.values()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("打扰级别")
                .setItems(items.map { it.label }.toTypedArray()) { _, which ->
                    selSeverity = items[which]
                    tvSeverity.text = selSeverity.label
                }
                .show()
        }

        // ---------- 重复提醒 ----------
        addLabel("重复提醒（分钟，0 = 只提醒一次）")
        val etRepeat = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            hint = "价格一直在阈值外时，按这个间隔再提醒一次"
            setText((existing?.repeatMin ?: 0).toString())
        }
        root.addView(etRepeat, LinearLayout.LayoutParams(-1, act.px(44)))

        // ---------- 生效时段 ----------
        addLabel("生效时段（小时 0–23，起止填一样 = 全天）")
        val hourRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val etFrom = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            hint = "起"
            setText((existing?.activeFromHour ?: 0).toString())
        }
        val etTo = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            hint = "止"
            setText((existing?.activeToHour ?: 0).toString())
        }
        val hourLp = LinearLayout.LayoutParams(0, act.px(44), 1f)
        hourRow.addView(etFrom, hourLp)
        hourRow.addView(View(act), LinearLayout.LayoutParams(act.px(8), 1))
        hourRow.addView(etTo, LinearLayout.LayoutParams(0, act.px(44), 1f))
        root.addView(hourRow, LinearLayout.LayoutParams(-1, -2))

        // ---------- 联动条件 ----------
        var selLinkSymbol = existing?.linkSymbol ?: ""
        var selLinkCond = existing?.linkCond ?: LinkCond.NONE
        addLabel("联动条件（可选：另一个币同时满足才报警）")
        val tvLink = TextView(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
        }
        root.addView(tvLink, LinearLayout.LayoutParams(-1, act.px(44)))

        val linkValueBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val etLinkValue = EditText(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setHintTextColor(act.C_FAINT)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = ContextCompat.getDrawable(act, R.drawable.bg_input)
            setPadding(act.px(13), act.px(10), act.px(13), act.px(10))
            setSingleLine()
            if (existing != null && existing.linkCond != LinkCond.NONE) {
                setText(existing.linkValue.toString())
            }
        }
        linkValueBox.addView(etLinkValue, LinearLayout.LayoutParams(-1, act.px(44)))
        root.addView(linkValueBox, LinearLayout.LayoutParams(-1, -2))

        fun renderLink() {
            tvLink.text = if (selLinkCond == LinkCond.NONE || selLinkSymbol.isBlank()) {
                "不联动"
            } else {
                "$selLinkSymbol ${selLinkCond.label.substringAfter(' ')}"
            }
            linkValueBox.visibility = if (selLinkCond == LinkCond.NONE) View.GONE else View.VISIBLE
            etLinkValue.hint = when (selLinkCond) {
                LinkCond.PRICE_ABOVE, LinkCond.PRICE_BELOW -> "价格，如 76000"
                LinkCond.NONE -> ""
                else -> "百分比，如 2"
            }
        }
        renderLink()

        fun chooseLinkCond() {
            val conds = LinkCond.values()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("联动条件")
                .setItems(conds.map { it.label }.toTypedArray()) { _, which ->
                    selLinkCond = conds[which]
                    renderLink()
                }
                .show()
        }

        tvLink.setOnClickListener {
            val others = Store.symbols.filter { !it.equals(selSymbol, true) }
            val items = ArrayList<String>(others.size + 1)
            items.add("不联动")
            items.addAll(others)
            val idx = if (selLinkSymbol.isBlank()) 0 else others.indexOf(selLinkSymbol) + 1
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("联动币种")
                .setSingleChoiceItems(items.toTypedArray(), idx.coerceAtLeast(0)) { d, which ->
                    selLinkSymbol = if (which == 0) "" else others[which - 1]
                    if (selLinkSymbol.isBlank()) selLinkCond = LinkCond.NONE
                    renderLink()
                    d.dismiss()
                    if (selLinkSymbol.isNotBlank() && selLinkCond == LinkCond.NONE) {
                        chooseLinkCond()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 已有联动条件时，长按可以改条件本身
        tvLink.setOnLongClickListener {
            if (selLinkSymbol.isNotBlank()) {
                chooseLinkCond()
                true
            } else {
                false
            }
        }

        // 快捷模板：一键填好条件、阈值与窗口
        val tplGrid = GridLayout(act).apply { columnCount = 3 }
        val tm = act.px(4)
        for (tpl in TEMPLATES) {
            val chip = TextView(act).apply {
                text = tpl.name
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(act.C_GOLD)
                background = ContextCompat.getDrawable(act, R.drawable.bg_chip)
                setOnClickListener {
                    selType = tpl.type
                    selDir = tpl.dir
                    selFar = tpl.far
                    tvType.text = tpl.type.label
                    etValue.setText(tpl.value.toString())
                    etWindow.setText(tpl.windowSec.toString())
                    syncHint()
                }
            }
            val lp = GridLayout.LayoutParams()
            lp.width = 0
            lp.height = act.px(36)
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            lp.setMargins(tm, tm, tm, tm)
            tplGrid.addView(chip, lp)
        }
        root.addView(tplGrid, LinearLayout.LayoutParams(-1, -2))

        tvType.setOnClickListener {
            val names = RuleType.values().map { it.label }.toTypedArray()
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("选择条件")
                .setItems(names) { _, which ->
                    selType = RuleType.values()[which]
                    tvType.text = selType.label
                    // 换类型时给一组能用的默认值：倍数的量纲和百分比完全不同，
                    // 沿用上一个类型的数字（比如 5）会得到「60 秒放量 5 倍」这种几乎不会触发、
                    // 或者「振幅 5%」这种只有插针到崩盘才报的组合
                    val spec = RuleSpecs.of(selType)
                    etValue.setText(spec.defaultValue)
                    // defaultWindow 是显示单位（唐奇安为「根」），直接填，不再换算
                    etWindow.setText(spec.defaultWindow.toString())
                    syncHint()
                }
                .show()
        }

        val title = if (existing == null) "新建告警规则" else "编辑告警规则"
        // 规则字段变多了（分级/重复/时段/联动），必须能滚动，否则小屏上保存按钮会被挤出屏幕
        val scroll = android.widget.ScrollView(act).apply { addView(root) }
        val dialog = AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("保存", null)
            .setNeutralButton("回测", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            // 弹窗里有多个输入框，键盘弹起时把内容顶上去，别让底部输入框被遮住
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            // 回测按钮的点击处理放在「保存」回调**之后**绑定：
            // 它要读附加条件、生效时段、联动这些表单字段，而那些变量在下方才声明，
            // 早绑定会拿不到（v1.87 前就是因为顺序不对，回测只传了主条件）。
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // Numbers.parse 会挡掉 NaN / ±Infinity。裸的 toDoubleOrNull 对 "NaN"
                // 返回的是合法 Double，而 `v <= 0.0` 对 NaN 是 false ——
                // 校验通过 → 规则带上 NaN → price >= NaN 恒 false，永久静默。
                // 阈值范围由类型规格声明：占比 >100 永远不可能满足、放量 <=1 等于没放量，
                // 这些约束和类型绑定，写在弹窗里就会漏掉新加的类型
                val spec = RuleSpecs.of(selType)
                val v = Numbers.parse(etValue.text)
                if (v == null || v < spec.minThreshold || v > spec.maxThreshold) {
                    act.toast(spec.thresholdError)
                    return@setOnClickListener
                }
                // 输入框是「显示单位」（唐奇安是根，其余是秒），存储一律用秒
                val winDisplay = etWindow.text.toString().toIntOrNull() ?: spec.defaultWindow
                val winRaw = spec.storeWindow(winDisplay)
                // 窗口上限各有原因：放量基线要取到 60 分钟前、涨跌最多 24h、
                // 唐奇安受 5m 柱缓冲上限约束。夹取逻辑在 RuleWindow（有单测），
                // 这里只负责把提示弹出来，避免「设了 600 秒实际按 300 跑」的静默截断
                val windowFix = RuleWindow.clamp(selType, winRaw)
                // 不能在这里直接 toast：紧接着保存成功还会弹一条「规则已保存」，
                // 后一条会把前一条顶掉，用户永远看不到「窗口被夹取」这件事
                // （实测填 900 秒保存后只显示「规则已保存」，卡片却变成 600 秒）。
                // 先收集起来，合并进最后那条提示。
                val windowHint = windowFix.hint
                val win = windowFix.windowSec

                // 附加条件选了就必须填阈值，否则等于没设却会静默拦住报警
                var exValue = 0.0
                if (selExtra != ExtraCond.NONE) {
                    exValue = Numbers.parse(etExtraValue.text) ?: -1.0
                    if (exValue <= 0.0) {
                        act.toast("请输入附加条件的数值，或把附加条件改回「无条件」")
                        return@setOnClickListener
                    }
                }

                val repeatMin = etRepeat.text.toString().toIntOrNull() ?: 0
                if (repeatMin < 0 || repeatMin > 1440) {
                    act.toast("重复提醒填 0–1440 分钟")
                    return@setOnClickListener
                }
                val fromHour = etFrom.text.toString().toIntOrNull() ?: 0
                val toHour = etTo.text.toString().toIntOrNull() ?: 0
                if (fromHour !in 0..23 || toHour !in 0..23) {
                    act.toast("生效时段填 0–23 点")
                    return@setOnClickListener
                }

                // 联动选了币种就必须填阈值，且不能选自己（自己跟自己联动没有意义）
                var linkValue = 0.0
                if (selLinkCond != LinkCond.NONE && selLinkSymbol.isNotBlank()) {
                    if (selLinkSymbol.equals(selSymbol, true)) {
                        act.toast("联动币不能和监控币种相同")
                        return@setOnClickListener
                    }
                    linkValue = Numbers.parse(etLinkValue.text) ?: -1.0
                    if (linkValue <= 0.0) {
                        act.toast("请输入联动条件的数值")
                        return@setOnClickListener
                    }
                } else {
                    // 选了联动币却没选条件（用户中途返回）时，两个字段一起清干净：
                    // 只清条件会存下 linkSymbol 有值、linkCond=NONE 的脏规则
                    selLinkCond = LinkCond.NONE
                    selLinkSymbol = ""
                }

                val rule = if (existing == null) {
                    AlertRule(
                        id = UUID.randomUUID().toString(),
                        symbol = selSymbol,
                        type = selType,
                        threshold = v,
                        windowSec = if (selType.needWindow) win else 60,
                        dir = selDir,
                        far = selFar,
                        enabled = true,
                        armed = true,
                        lastFireAt = 0L,
                        // 冷却按「这条规则多久会自然重复」定（见 cooldownFor）
                        cooldownSec = cooldownFor(selType, win),
                        extra = selExtra,
                        extraValue = exValue,
                        extraDir = selExtraDir,
                        severity = selSeverity,
                        repeatMin = repeatMin,
                        activeFromHour = fromHour,
                        activeToHour = toHour,
                        linkSymbol = selLinkSymbol,
                        linkCond = selLinkCond,
                        linkValue = linkValue
                    )
                } else {
                    existing.apply {
                        this.symbol = selSymbol
                        this.type = selType
                        this.threshold = v
                        this.windowSec = if (selType.needWindow) win else 60
                        this.dir = selDir
                        this.far = selFar
                        this.armed = true
                        this.extra = selExtra
                        this.extraValue = exValue
                        this.extraDir = selExtraDir
                        this.severity = selSeverity
                        this.repeatMin = repeatMin
                        this.activeFromHour = fromHour
                        this.activeToHour = toHour
                        this.linkSymbol = selLinkSymbol
                        this.linkCond = selLinkCond
                        this.linkValue = linkValue
                    }
                }

                if (existing == null) {
                    Store.addRule(rule)
                } else {
                    Store.saveRules()
                }
                act.refreshRules()
                act.ensureServiceRunning()
                // 这里刻意不调 MonitorService.refresh()：那是给「换数据源」用的全量重启，
                // 会 resetAll 价格窗口、清空大单档案并进 20 秒预热盲窗。
                // 规则在每个 tick 从 Store.rules 现读，改完立刻生效，不需要重启链路。
                act.toast(
                    if (windowHint != null) "规则已保存 · $windowHint" else "规则已保存"
                )
                dialog.dismiss()
            }

            // 回测：把表单里的**全部**条件原样带过去，不只是主条件。
            //
            // v1.87 之前这里只构造了 type/threshold/dir/far，附加条件（「且 24h 涨幅 ≥2%」）、
            // 生效时段、跨币种联动全被丢掉。结果是叠加过条件的规则，回测按单条件跑，
            // 命中次数明显偏多——用户拿这个数字调阈值，等于按错的样本做决定。
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val btSpec = RuleSpecs.of(selType)
                if (!btSpec.backtestable) {
                    // 5 分钟 K 线能还原价格，但 Candle 里没有 taker 字段，
                    // 硬跑会显示「0 次命中」，比不给回测更误导
                    act.toast(btSpec.backtestDisabledHint)
                    return@setOnClickListener
                }
                val v = Numbers.parse(etValue.text)
                // 阈值范围和保存走同一套规格：唐奇安允许 0（触线即报），
                // 这里写死 <= 0 会让「缓冲 0」的规则连回测都点不了
                if (v == null || v < btSpec.minThreshold || v > btSpec.maxThreshold) {
                    act.toast(if (v == null) "先填好阈值再回测" else btSpec.thresholdError)
                    return@setOnClickListener
                }
                val win = RuleWindow.clamp(
                    selType,
                    btSpec.storeWindow(
                        etWindow.text.toString().toIntOrNull() ?: btSpec.defaultWindow
                    )
                ).windowSec
                val exValue = if (selExtra == ExtraCond.NONE) 0.0
                else Numbers.parse(etExtraValue.text) ?: 0.0
                val probe = AlertRule(
                    id = "probe",
                    symbol = selSymbol,
                    type = selType,
                    threshold = v,
                    windowSec = if (selType.needWindow) win.coerceAtLeast(10) else 60,
                    dir = selDir,
                    far = selFar,
                    // 回测必须带上冷却与重复提醒：
                    //  VOLUME_SURGE / WICK_SPIKE 线上默认冷却 300 秒，而 AlertRule 的默认是 180，
                    //  回测按 180 跑会把命中数抬高约 1.7 倍；
                    //  设了 repeatMin 的规则线上会在条件持续期间反复提醒，回测完全不模拟，
                    //  命中数又会大幅偏低。两个方向都会让用户按错的样本调阈值。
                    cooldownSec = cooldownFor(selType, win),
                    repeatMin = etRepeat.text.toString().toIntOrNull()
                        ?.coerceIn(0, 1440) ?: 0,
                    extra = selExtra,
                    extraValue = exValue,
                    extraDir = selExtraDir,
                    activeFromHour = etFrom.text.toString().toIntOrNull() ?: 0,
                    activeToHour = etTo.text.toString().toIntOrNull() ?: 0,
                    linkSymbol = selLinkSymbol,
                    linkCond = selLinkCond,
                    linkValue = Numbers.parse(etLinkValue.text) ?: 0.0
                )
                // 先问"回测多长的历史"：7 天的样本对统计判断来说太薄，
                // 一天触发一次的条件只能拿到个位数样本，胜率毫无意义
                AlertDialog.Builder(act, R.style.DialogTheme)
                    .setTitle("回测多长的历史？")
                    .setItems(SPANS.map { it.label }.toTypedArray()) { _, idx ->
                        runBacktest(act, probe, SPANS[idx])
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        dialog.show()
    }

    /**
     * 规则的自然冷却时间。
     *
     * 抽成函数是因为**保存**和**回测**必须用同一个值：以前保存路径内联了一段 when，
     * 回测探针没传 cooldownSec，于是按 AlertRule 的默认 180 秒跑——
     * 放量/插针规则线上是 300 秒，回测命中数会虚高约 1.7 倍。
     *
     * - 24h 涨跌一天才走一次，10 分钟冷却足够
     * - 短窗口涨跌/放量/插针/买盘是一波行情里连着满足的，压住 5 分钟
     * - 穿越与极值靠 armed 装填，180 秒只是兜底
     */
    private fun cooldownFor(type: RuleType, win: Int): Int =
        RuleSpecs.of(type).cooldown(win)

    /** 时间窗标签，和 [Backtest.HORIZON_MINUTES] 对应 */
    private fun horizonLabel(mins: Int): String = when (mins) {
        30 -> "30 分钟"
        60 -> "1 小时"
        360 -> "6 小时"
        1_440 -> "1 天"
        4_320 -> "3 天"
        else -> if (mins % 1_440 == 0) "${mins / 1_440} 天" else "$mins 分钟"
    }

    /**
     * 拉历史 K 线并把当前表单条件重放一遍。
     *
     * 分页拉取可能要十几秒（90 天 = 26 页），期间必须给进度，否则用户会以为卡死；
     * 进度框不可取消——中途退出会留下半截样本算出来的胜率，比不显示更误导。
     */
    private fun runBacktest(
        act: MainActivity,
        probe: AlertRule,
        span: Span
    ) {
        val progress = AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("正在拉取 ${span.granularity} K 线")
            .setMessage("已取 0 / ${span.bars} 根")
            .setCancelable(false)
            .create()
        progress.show()

        KlineApi.fetchCandles(
            symbol = probe.symbol,
            total = span.bars,
            interval = span.interval,
            onProgress = { loaded, want ->
                if (!act.isFinishing && !act.isDestroyed && progress.isShowing) {
                    progress.setMessage("已取 $loaded / $want 根")
                }
            }
        ) { candles ->
            try {
                if (progress.isShowing) progress.dismiss()
            } catch (e: Exception) {
                // 页面已经销毁，忽略
            }
            // 回测要几秒，期间页面可能已经销毁；此时再弹窗会 BadTokenException
            if (act.isFinishing || act.isDestroyed) return@fetchCandles

            val text = if (candles.size < 20) {
                "取不到足够的 K 线（${candles.size} 根），换个币种或稍后再试"
            } else {
                val r = Backtest.run(
                    probe, candles,
                    horizonBars = span.horizonBars,
                    barSec = span.barSec
                )
                val spanDays = (candles.last().t - candles.first().t) / 86_400_000.0
                val observeMin = span.horizonBars * span.barSec / 60
                buildString {
                    append(probe.symbol).append(" · ").append(probe.type.label).append("\n")
                    append(
                        String.format(
                            java.util.Locale.US,
                            "样本 %.1f 天 / %d 根 %s K 线\n\n",
                            spanDays, candles.size, span.granularity
                        )
                    )
                    if (r.evaluatedBars < 12) {
                        // 必须和"真的没触发"分开说：新币上市不满 24 小时时，
                        // 24 小时类条件根本没有可用样本。旧版在这时说
                        // 「一次都不会触发——阈值可能定得太严」，
                        // 用户照着把阈值改松，反而把一个本来正常的规则改坏
                        append("样本不足，无法判断。\n\n")
                        append("可用于判定的只有 ").append(r.evaluatedBars).append(" 根 ").append(span.granularity).append(" K 线")
                        append(String.format(java.util.Locale.US, "（共 %.1f 天）。\n", spanDays))
                        append("涉及 24 小时高低点 / 涨跌幅的条件需要满一天历史才算得准。\n\n")
                        append("→ 换更长的样本，或等它有足够历史再回测。")
                    } else if (r.hits == 0) {
                        append("这段时间一次都不会触发——阈值可能定得太严，或者该条件不适合这段行情。")
                    } else {
                        append("命中 ").append(r.hits).append(" 次\n")
                        // 有没有方向由策略自己声明，界面不再按类型名写死：
                        // 后者在新增一个无方向策略时不会有任何提醒，胜率会被当真
                        val directional = r.directional

                        // 同一个信号在不同持有期的表现经常反过来：短线有效、拿久反噬，
                        // 或者短线是噪音、拿住才有戏。只报 30 分钟会把这条信息整个漏掉
                        if (r.horizons.any { it.n > 0 }) {
                            append("\n持有多久")
                            append(if (directional) "：" else "（这个条件没有方向，只看价格怎么走）：")
                            append("\n")
                            for (h in r.horizons) {
                                append("  ").append(horizonLabel(h.minutes)).append(" · ")
                                if (h.n == 0) {
                                    append("样本还没走完\n")
                                    continue
                                }
                                if (directional) {
                                    append(String.format(java.util.Locale.US, "%.0f%%", h.winRate)).append(" · ")
                                    append(String.format(java.util.Locale.US, "%+.3f%%", h.avgMove))
                                } else {
                                    append(String.format(java.util.Locale.US, "平均 %+.3f%%", h.avgRaw))
                                }
                                append(" · ").append(h.n).append(" 次\n")
                            }
                            if (r.horizons.any { it.n < r.hits }) {
                                append("（越往后样本越少：末尾那几笔命中还没走完那么久）\n")
                            }
                            append("\n")
                        }

                        if (directional) {
                            append("其中 ").append(r.good).append(" 次在 ").append(observeMin)
                            append(" 分钟后仍朝预期方向")
                            append(String.format(java.util.Locale.US, "（%.0f%%）", r.winRate))
                            append(String.format(java.util.Locale.US, "，平均 %+.3f%%\n\n", r.avgMove))
                            // 判读口径按「胜率偏离 50% 的程度」分档。
                            // 90 天 × 4 币的实测里，几乎所有规则的胜率都落在 42–51%，
                            // 所以 43% 不是"这条规则很差"，而是"命中后更容易反向走"——
                            // 那是衰竭/假突破的特征，用法完全不同，必须说清
                            append(
                                when {
                                    r.winRate >= 58 -> "→ 明显偏向预期方向，可以作为方向信号用"
                                    r.winRate >= 52 -> "→ 略有偏向，幅度不大，最好再叠一个条件"
                                    r.winRate >= 48 -> "→ 方向基本随机。当「有事发生」的雷达用，别拿它判方向"
                                    r.winRate >= 42 -> "→ 命中后反向走的概率更高：更像衰竭/假突破，别顺着它追"
                                    else -> "→ 明显反向。要么把预期方向反过来理解，要么换个阈值"
                                }
                            )
                            if (r.avgMove != 0.0 && Math.abs(r.avgMove) < 0.02) {
                                append("\n幅度只有 ").append(String.format(java.util.Locale.US, "%.3f%%", r.avgMove))
                                append("，基本是噪声区间——看了也不该动手。")
                            }
                            // 持有期趋势：样本足够时给一句方向性结论
                            val usable = r.horizons.filter { it.n >= 10 }
                            if (usable.size >= 3) {
                                val first = usable.first().avgMove
                                val last = usable.last().avgMove
                                val tip = when {
                                    first > 0 && last < 0 ->
                                        "\n→ 只有短线有效：短窗还有一点优势，拿久了转亏，适合快进快出。"
                                    first < 0 && last > 0 ->
                                        "\n→ 短线是噪音、长线才有戏：这种信号要拿住，别因为 30 分钟不灵就丢掉它。"
                                    first < 0 && last < first ->
                                        "\n→ 越拿越亏：这种信号拖久了只会放大亏损，别扛。"
                                    last > first * 2 && last > 0 ->
                                        "\n→ 持有越久优势越明显。"
                                    first > last * 2 && first > 0 ->
                                        "\n→ 优势集中在短线，拖久了会被磨掉。"
                                    else -> ""
                                }
                                if (tip.isNotEmpty()) append(tip)
                            }
                        } else {
                            // 放量/插针没有方向，「命中后是否继续朝预期方向走」根本不适用，
                            // 硬算一个胜率只会误导用户按它去调阈值
                            append("\n这个条件没有方向，回测只告诉你「这段时间会触发几次」，")
                            append("不给胜率。\n调到每小时 1–3 次比较合适；")
                            append("一次都不触发说明倍数/振幅定得太高。")
                        }
                        // 频率 → 成本。命中多不代表能用：扣掉摩擦可能全是给交易所打工。
                        // 文案与算法在 AlertCost.backtestCostLine 里，可单测。
                        append(
                            AlertCost.backtestCostLine(
                                hits = r.hits,
                                spanDays = spanDays,
                                avgMove = r.avgMove,
                                directional = directional
                            )
                        )
                        if (r.windowApproximated) {
                            append("\n\n注：观察窗口小于 ").append(span.granularity)
                            append(" K 线粒度，已按 1 根 K 线近似，结果仅作定性参考。")
                        }
                        // 叠加了回测还原不了的条件时，必须说明结果偏乐观。
                        // 不说的话，用户会拿「命中 80 次」去判断阈值，而实际可能只有 30 次。
                        if (r.unsupported.isNotEmpty()) {
                            append("\n\n注：这条规则还叠加了「")
                            append(r.unsupported.joinToString("、"))
                            append("」，历史 K 线还原不了，所以上面的命中次数比实际偏多，")
                            append("真实触发会更少。别直接按这个数字定阈值。")
                        }
                    }
                }
            }
            AlertDialog.Builder(act, R.style.DialogTheme)
                .setTitle("规则回测")
                .setMessage(text)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

}
