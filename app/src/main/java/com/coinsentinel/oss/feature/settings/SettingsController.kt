package com.coinsentinel.oss.feature.settings

import android.content.Intent
import android.graphics.Color
import android.media.RingtoneManager
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.doAfterTextChanged
import com.coinsentinel.oss.BuildConfig
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.BinanceJumpType
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.Numbers
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.SourceMode
import com.coinsentinel.oss.data.SparkInterval
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.data.TrafficEstimate
import com.coinsentinel.oss.service.AlarmGate
import com.coinsentinel.oss.service.AlarmPolicy
import com.coinsentinel.oss.service.AlarmSound
import com.coinsentinel.oss.service.MonitorService
import com.coinsentinel.oss.service.NightPolicy
import com.coinsentinel.oss.service.Notifier
import com.coinsentinel.oss.service.TickerBus
import com.coinsentinel.oss.ui.MarketAdapter

/**
 * 设置页控制器（从 MainActivity 抽出的第七块，重构 P3 move-only）。
 *
 * 包含：ensureSettingsSections（分区折叠与重排）、setupCollapsibleSettings、
 * setupPushChannelTabs（推送渠道切换）。与原实现逐字一致（with(act) 包装），
 * 分区记忆、渠道自动定位全部保留。
 */
class SettingsController(private val act: MainActivity) {

    fun ensureSettingsSections() = with(act) {
        if (settingsSectionsReady) return
        settingsSectionsReady = true
        setupCollapsibleSettings()
    }

    fun setupCollapsibleSettings() = with(act) {
        val anchor = pageSettings.findViewById<TextView>(R.id.titleLocal) ?: return
        val parent = anchor.parent as? android.view.ViewGroup ?: return

        // 分区标题 → 默认是否展开。
        // 实测：只要有一组默认展开，它就能占满整屏（「手机本地提醒」有 8 行），
        // 展开等于没减重。所以默认全部收起 —— 首屏是一屏目录，8 个分区名一眼看全，
        // 要改哪个点开哪个。展开状态会记住，第二次进来还是上次的样子。
        val sections = linkedMapOf(
            R.id.titleLocal to false,
            R.id.titleNotifyJump to false,
            R.id.titleDisplay to false,
            R.id.titleSource to false,
            R.id.titleGuard to false,
            R.id.titleHistory to false,
            R.id.titleSystem to false
        )

        // 按标题切组。0 号位之前的「运行状态」不属于任何组，永远可见
        val members = HashMap<Int, MutableList<android.view.View>>()
        var cur = 0
        for (i in 0 until parent.childCount) {
            val v = parent.getChildAt(i)
            if (sections.containsKey(v.id)) {
                cur = v.id
                members[cur] = ArrayList()
            } else if (cur != 0) {
                members[cur]?.add(v)
            }
        }

        // 分区顺序：高频在前。
        // 布局文件里的顺序是历史累积下来的（推送渠道一度排在数据源、大额挂单前面），
        // 这里按「多久会改一次」重排。不动 XML —— 移动 XML 块很容易漏掉某个 View，
        // 而 ViewGroup 的 addView 追加顺序就是最终显示顺序，重排更安全。
        // 「运行状态」卡不属于任何组，没被搬动，所以永远在最上面。
        run {
            val order = listOf(
                R.id.titleLocal,      // 响铃 / 震动 / 静音时段
                R.id.titleNotifyJump, // 点击通知跳币安
                R.id.titleSource,     // 中继与刷新：连不上时才动
                R.id.titleGuard,      // 守护：设一次
                R.id.titleDisplay,    // 红涨绿跌 / 合约口径：设一次
                R.id.titleHistory,    // 导出 CSV：偶尔
                R.id.titleSystem      // 高级与排障：很少
            )
            val moved = ArrayList<android.view.View>()
            for (id in order) {
                parent.findViewById<android.view.View>(id)?.let { moved.add(it) }
                members[id]?.let { moved.addAll(it) }
            }
            for (v in moved) {
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                parent.addView(v)
            }
        }

        val prefs = getSharedPreferences("ui_sections", android.content.Context.MODE_PRIVATE)
        for ((id, list) in members) {
            val title = parent.findViewById<TextView>(id) ?: continue
            var open = prefs.getBoolean("s$id", sections[id] ?: false)

            fun render() {
                for (v in list) {
                    v.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
                }
                title.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    0, 0,
                    if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right,
                    0
                )
            }

            render()
            title.setOnClickListener {
                open = !open
                prefs.edit().putBoolean("s$id", open).apply()
                render()
            }
        }
    }

    // ================= 设置项绑定（从 MainActivity 抽出的第八块，move-only） =================

    fun bindAlarmMaxPicker() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowAlarmMax)
        val value = pageSettings.findViewById<TextView>(R.id.tvAlarmMax)
        val options = AlarmPolicy.OPTIONS_MIN

        fun render() {
            value.text = AlarmPolicy.label(cfg.alarmMaxMin)
        }
        render()

        row.setOnClickListener {
            val idx = options.indexOf(cfg.alarmMaxMin).coerceAtLeast(0)
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("响铃上限")
                .setSingleChoiceItems(options.map { AlarmPolicy.label(it) }.toTypedArray(), idx) { d, which ->
                    cfg.alarmMaxMin = options[which]
                    Store.saveConfig()
                    render()
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun bindStopPausePicker() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowStopPause)
        val options = AlarmPolicy.STOP_PAUSE_OPTIONS

        renderStopPause()
        row.setOnClickListener {
            val idx = options.indexOf(cfg.stopPauseMin).coerceAtLeast(0)
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("停止响铃后暂停多久")
                .setSingleChoiceItems(
                    options.map { AlarmPolicy.stopPauseLabel(it) }.toTypedArray(), idx
                ) { d, which ->
                    cfg.stopPauseMin = options[which]
                    Store.saveConfig()
                    renderStopPause()
                    d.dismiss()
                    toast(
                        if (cfg.stopPauseMin <= 0)
                            "已设为永不暂停：停止后下一条信号立刻响"
                        else "停止后 ${AlarmPolicy.stopPauseLabel(cfg.stopPauseMin)}内不再响"
                    )
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 设置页「停止后暂停」的当前值。告警页改完也要回头刷一下，两处是同一个配置 */
    fun renderStopPause() = with(act) {
        runCatching {
            pageSettings.findViewById<TextView>(R.id.tvStopPause).text =
                AlarmPolicy.stopPauseLabel(cfg.stopPauseMin)
        }
    }

    fun bindAlarmSound() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowAlarmSound)
        renderAlarmSound()
        row.setOnClickListener {
            val items = arrayOf("选择铃声…", "试听当前铃声", "恢复默认（系统闹钟铃声）")
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("警报铃声")
                .setItems(items) { dlg, which ->
                    dlg.dismiss()
                    when (which) {
                        0 -> openRingtonePicker()
                        1 -> {
                            if (TickerBus.alarmPlaying) {
                                // 两个播放器会叠在一起，听不出是哪个；也让「停止响铃」变得说不清
                                toast("正在响铃，先停止再试听")
                            } else {
                                Notifier.previewSound(this, cfg.alarmSoundUri)
                                toast("试听 3 秒")
                            }
                        }

                        else -> {
                            cfg.alarmSoundUri = AlarmSound.DEFAULT
                            Store.saveConfig()
                            renderAlarmSound()
                            toast("已恢复系统默认铃声")
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun renderAlarmSound() = with(act) {
        if (!isPageSettingsReady()) return
        val value = pageSettings.findViewById<TextView>(R.id.tvAlarmSound) ?: return
        value.text = Notifier.soundTitle(this, cfg.alarmSoundUri)
    }

    /** 打开系统铃声选择器（只列闹钟类，不给自己加「静音」这一档） */
    fun openRingtonePicker() = with(act) {
        try {
            val cur = AlarmSound.normalize(cfg.alarmSoundUri)
            val existing = if (cur.isEmpty()) {
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            } else {
                Uri.parse(cur)
            }
            val i = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "选择警报铃声")
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                // 不提供「静音」：真不想听应该关掉上面的「响铃」开关，
                // 而不是选一个听起来像设置好了、实际永远不响的铃声
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existing)
            }
            ringtonePicker.launch(i)
        } catch (e: Exception) {
            toast("这台设备没有可用的铃声选择器")
        }
    }

    /**
     * 锁屏浮层：状态检测 + 一键授权 + 试一次。
     *
     * 三件事必须放在一起。用户遇到的典型情况是「报警响了，但没浮到锁屏上」，
     * 而根本原因（Android 14 起「全屏通知」是独立授权项）藏在系统设置第三层，
     * 只写说明文字没人找得到；所以既给状态、给跳转，也给一次真实的演示。
     */
    fun bindAlarmGate() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowFullScreen)
        renderFullScreenState()

        row.setOnClickListener {
            when {
                AlarmGate.canFullScreen(this) -> toast("系统已允许币哨弹出全屏提醒")
                AlarmGate.openSettings(this) -> toast("在「全屏通知」里允许币哨")
                else -> toast("请到 系统设置 → 通知 → 全屏通知 里允许币哨")
            }
            renderFullScreenState()
        }

        pageSettings.findViewById<View>(R.id.btnTestAlarm).setOnClickListener {
            // 通知被关时浮层一定不会出现（连载体都没有），先拦住，别让它误报成"浮层坏了"
            if (!hasNotifPermission()) {
                toast("先允许通知，否则报警连通知都不会出现")
                requestNotifPermission()
                return@setOnClickListener
            }
            if (notificationsTurnedOff()) {
                toast("系统已关闭币哨通知，先打开")
                openAppNotificationSettings()
                return@setOnClickListener
            }
            toast("3 秒后触发，现在可以锁屏观察")
            ui.postDelayed({
                val ts = Notifier.fireTestAlarm(this)
                // 5 秒后回查：AlarmActivity 到底有没有真的起来
                ui.postDelayed({
                    if (Notifier.wasAlarmShownAfter(ts)) {
                        toast("浮层已弹出，点「停止响铃」即可")
                    } else {
                        showAlarmGateHelp()
                    }
                }, 5_000L)
            }, 3_000L)
        }
    }

    fun renderFullScreenState() = with(act) {
        if (!isPageSettingsReady()) return
        val value = pageSettings.findViewById<TextView>(R.id.tvFullScreen) ?: return
        val ok = AlarmGate.canFullScreen(this)
        value.text = if (ok) "可用" else "被限制 · 点此开启"
        value.setTextColor(if (ok) C_GOLD else Color.parseColor("#F6465D"))
    }

    fun showAlarmGateHelp() = with(act) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("浮层没有弹出来")
            .setMessage(AlarmGate.helpText())
            .setPositiveButton("去系统设置") { _, _ -> AlarmGate.openSettings(this) }
            .setNegativeButton("知道了", null)
            .show()
    }

    /**
     * 夜间静音：开关 + 时段。
     *
     * 时段完全由用户决定：既可以从几个常见作息里选，也可以自己填任意起止小时，
     * 还可以明确选「不设」——静音时段是可选项，不是强制配置。
     */
    fun bindNightQuiet() = with(act) {
        val sw = pageSettings.findViewById<SwitchCompat>(R.id.swNight)
        val row = pageSettings.findViewById<View>(R.id.rowNightWindow)
        val value = pageSettings.findViewById<TextView>(R.id.tvNightWindow)

        // 常见作息只作为快捷入口，真正的值永远是用户自己定的两个小时
        val presets = listOf(23 to 8, 22 to 7, 0 to 8, 1 to 9)

        fun render() {
            value.text = if (!cfg.nightQuiet) {
                "不设（不静音）"
            } else {
                NightPolicy.label(cfg.nightFromHour, cfg.nightToHour)
            }
            row.alpha = if (cfg.nightQuiet) 1f else 0.45f
            if (sw.isChecked != cfg.nightQuiet) sw.isChecked = cfg.nightQuiet
        }

        sw.setOnCheckedChangeListener { _, checked ->
            cfg.nightQuiet = checked
            Store.saveConfig()
            render()
        }
        render()

        row.setOnClickListener {
            val labels = ArrayList<String>(presets.size + 2)
            labels.add("不设（全天不静音）")
            presets.forEach { labels.add(NightPolicy.label(it.first, it.second)) }
            labels.add("自定义时段…")

            val idx = when {
                !cfg.nightQuiet -> 0
                else -> presets.indexOfFirst {
                    it.first == cfg.nightFromHour && it.second == cfg.nightToHour
                } + 1
            }.coerceAtLeast(0)

            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("静音时段")
                .setSingleChoiceItems(labels.toTypedArray(), idx) { d, which ->
                    when {
                        which == 0 -> {
                            cfg.nightQuiet = false
                            Store.saveConfig()
                            render()
                        }
                        which <= presets.size -> {
                            val p = presets[which - 1]
                            cfg.nightFromHour = p.first
                            cfg.nightToHour = p.second
                            cfg.nightQuiet = true
                            Store.saveConfig()
                            render()
                        }
                        else -> {
                            d.dismiss()
                            showCustomNightWindow(::render)
                            return@setSingleChoiceItems
                        }
                    }
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 自定义静音时段：两个 0–23 的小时输入框 */
    fun showCustomNightWindow(onSaved: () -> Unit) = with(act) {
        val pad = px(16)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, px(6), pad, 0)
        }
        fun hourInput(label: String, initial: Int): EditText = EditText(this).apply {
            hint = label
            textSize = 14f
            setText(initial.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            background = androidx.core.content.ContextCompat.getDrawable(this@with, R.drawable.bg_input)
            setPadding(px(13), px(10), px(13), px(10))
            setSingleLine()
        }
        val etFrom = hourInput("开始（0–23 点）", cfg.nightFromHour)
        val etTo = hourInput("结束（0–23 点）", cfg.nightToHour)
        box.addView(TextView(this).apply {
            text = "开始"
            textSize = 11f
            setTextColor(C_DIM)
            setPadding(px(2), px(8), 0, px(5))
        })
        box.addView(etFrom, LinearLayout.LayoutParams(-1, px(44)))
        box.addView(TextView(this).apply {
            text = "结束（早于开始表示跨零点）"
            textSize = 11f
            setTextColor(C_DIM)
            setPadding(px(2), px(12), 0, px(5))
        })
        box.addView(etTo, LinearLayout.LayoutParams(-1, px(44)))
        box.addView(TextView(this).apply {
            text = "例：23 到 8 表示晚上 11 点到次日早上 8 点"
            textSize = 11f
            setTextColor(C_FAINT)
            setPadding(px(2), px(10), 0, 0)
        })

        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("自定义静音时段")
            .setView(box)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        trackDialog(dialog)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val from = etFrom.text.toString().toIntOrNull()
                val to = etTo.text.toString().toIntOrNull()
                if (from == null || to == null || from !in 0..23 || to !in 0..23) {
                    toast("开始和结束都填 0–23 之间的整点")
                    return@setOnClickListener
                }
                if (from == to) {
                    // 引擎里起止相同表示"全天生效"，放到静音上就是整天都不响，肯定不是用户本意
                    toast("开始和结束不能相同；不想静音请选「不设」")
                    return@setOnClickListener
                }
                cfg.nightFromHour = from
                cfg.nightToHour = to
                cfg.nightQuiet = true
                Store.saveConfig()
                onSaved()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** 行情卡迷你走势线的采样间隔：1 秒 / 1 / 5 / 15 / 30 分钟 / 2 小时 */
    fun bindSparkPicker() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowSpark)
        val value = pageSettings.findViewById<TextView>(R.id.tvSpark)
        val hint = pageSettings.findViewById<TextView>(R.id.tvSparkHint)
        val values = SparkInterval.VALUES
        val labels = SparkInterval.LABELS

        fun render() {
            val idx = values.indexOf(cfg.sparkIntervalSec)
            value.text = if (idx >= 0) labels[idx] else "${cfg.sparkIntervalSec} 秒"
            // 把「走势线到底展示多长」直接写在设置里，省得靠图猜
            val span = sparkSpanText(cfg.sparkIntervalSec)
            hint.text = if (cfg.sparkIntervalSec < 300) {
                "覆盖最近 $span · 读取本地秒级采样（App 自动落库，保留 6 小时）"
            } else {
                "覆盖最近 $span · 读取本地 5m K 线聚合"
            }
        }
        render()

        row.setOnClickListener {
            val idx = values.indexOf(cfg.sparkIntervalSec).coerceAtLeast(0)
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("走势线周期")
                .setSingleChoiceItems(labels, idx) { d, which ->
                    cfg.sparkIntervalSec = values[which]
                    Store.saveConfig()
                    render()
                    // 设置页与行情卡周期 chip 写同一份配置：改完立刻重建行情列表的走势线，
                    // 不等下一次价格 tick 顺带刷新（冷门币可能几分钟没 tick）
                    refreshSparklines()
                    toast("走势线按 ${labels[which]} 采样")
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /**
     * 走势线覆盖时长 = 采样槽位数 × 间隔。
     * 槽位数直接取 [MarketAdapter.SPARK_POINTS]，不再手写 48——两处各写一份必然漂移。
     */
    private fun sparkSpanText(intervalSec: Int): String {
        val total = MarketAdapter.SPARK_POINTS * intervalSec.coerceAtLeast(1)
        return when {
            total < 60 -> "$total 秒"
            total < 3600 -> "${total / 60} 分钟"
            total < 86400 -> "${total / 3600} 小时"
            else -> "${total / 86400} 天"
        }
    }

    /** 行情刷新间隔：1 / 2 / 3 / 5 / 10 秒 */
    fun bindRefreshPicker() = with(act) {
        val row = pageSettings.findViewById<View>(R.id.rowRefresh)
        val value = pageSettings.findViewById<TextView>(R.id.tvRefresh)
        val values = intArrayOf(1, 2, 3, 5, 10)

        fun render() {
            value.text = if (cfg.refreshSec <= 1) "1 秒（最快）" else "${cfg.refreshSec} 秒"
        }
        render()

        row.setOnClickListener {
            val idx = values.indexOf(cfg.refreshSec).coerceAtLeast(0)
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("刷新间隔")
                .setSingleChoiceItems(
                    values.map { if (it == 1) "1 秒（最快）" else "$it 秒" }.toTypedArray(),
                    idx
                ) { d, which ->
                    cfg.refreshSec = values[which]
                    Store.saveConfig()
                    render()
                    // 不需要通知服务：RestPoller 每一轮都现读 refreshSec，
                    // 下一轮就按新间隔走。以前这里调 refresh()，
                    // 改个间隔要把规则历史、行情缓存、大单去重一起清掉。
                    if (values[which] == 1) {
                        val relay = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
                        if (SourceMode.priceViaRelay(cfg.priceSource, relay.isNotEmpty())) {
                            // 不再强制夹到 2 秒，但要把代价说清楚。数字按当前币种数实算，
                            // 不写死成「2.1 GB」——加两个币就变了，写死只会误导。
                            val n = Store.symbols.size
                            val metaRelay = SourceMode.metaViaRelay(cfg.metaSource, relay.isNotEmpty())
                            fun totalMb(sec: Int) = TrafficEstimate.priceMonthlyMb(n, sec, true) +
                                TrafficEstimate.metaMonthlyMb(n, metaRelay)
                            val calls = TrafficEstimate.SECONDS_PER_MONTH / 10000
                            toast(
                                "1 秒约 $calls 万次调用、${TrafficEstimate.format(totalMb(1))}/月；" +
                                    "2 秒约 ${TrafficEstimate.format(totalMb(2))}/月"
                            )
                        }
                    }
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun bindSwitch(id: Int, initial: Boolean, onChange: (Boolean) -> Unit) = with(act) {
        val sw = pageSettings.findViewById<SwitchCompat>(id)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, checked ->
            onChange(checked)
            Store.saveConfig()
            refreshSettingsState()
        }
    }

    /** 设置页全部输入框与开关的初始化（从 MainActivity 抽出的第九块，move-only） */
    fun setupSettings() = with(act) {

        // ---------- 通知跳转币安 ----------
        val tvJumpTypes = pageSettings.findViewById<TextView>(R.id.tvJumpTypes)
        fun renderJumpTypes() {
            val names = BinanceJumpType.labels(cfg.binanceJumpTypes)
            tvJumpTypes.text = if (names.isEmpty()) "未选任何类型（点击通知不会跳转）" else
                names.joinToString("、") + "（${names.size}/${BinanceJumpType.ALL.size}）"
        }
        renderJumpTypes()
        bindSwitch(R.id.swBinanceJump, cfg.binanceJump) {
            cfg.binanceJump = it
            renderJumpTypes()
        }
        pageSettings.findViewById<View>(R.id.rowJumpTypes).setOnClickListener {
            val keys = BinanceJumpType.ALL.map { it.first }
            val labels = BinanceJumpType.ALL.map { it.second }.toTypedArray()
            val cur = BinanceJumpType.keys(cfg.binanceJumpTypes)
            val checked = BooleanArray(keys.size) { keys[it] in cur }
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("哪些报警类型点击通知跳转币安")
                .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
                .setPositiveButton("确定") { _, _ ->
                    cfg.binanceJumpTypes = keys.filterIndexed { i, _ -> checked[i] }.joinToString(",")
                    Store.saveConfig()
                    renderJumpTypes()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        bindSwitch(R.id.swLocal, cfg.enableLocal) { cfg.enableLocal = it }
        bindSwitch(R.id.swSound, cfg.sound) { cfg.sound = it }
        bindSwitch(R.id.swVibrate, cfg.vibrate) { cfg.vibrate = it }
        bindAlarmMaxPicker()
        bindStopPausePicker()
        bindAlarmSound()
        bindAlarmGate()
        bindNightQuiet()
        bindSwitch(R.id.swRedUp, cfg.redUp) {
            cfg.redUp = it
            marketAdapter.notifyDataSetChanged()
        }
        bindSwitch(R.id.swFutures, cfg.futures) {
            cfg.futures = it
            Store.saveConfig()
            MonitorService.refresh(this)
        }
        bindSwitch(R.id.swRestOnly, cfg.restOnly) {
            cfg.restOnly = it
            Store.saveConfig()
            MonitorService.refresh(this)
        }

        // ---------- 中继地址（唯一字段） ----------
        val etRelay = pageSettings.findViewById<EditText>(R.id.etFuturesApi)
        val tvRelaySource = pageSettings.findViewById<TextView>(R.id.tvRelaySource)
        etRelay.setText(cfg.relayBase)
        var appliedRelay = cfg.relayBase

        fun renderRelaySource() {
            val src = when (com.coinsentinel.oss.data.RelayConfig.source()) {
                com.coinsentinel.oss.data.RelayConfig.Source.CUSTOM -> "自定义"
                com.coinsentinel.oss.data.RelayConfig.Source.BUILTIN -> "内置默认"
                com.coinsentinel.oss.data.RelayConfig.Source.NONE -> "未配置（核心功能直连）"
            }
            val host = com.coinsentinel.oss.data.RelayConfig.redacted()
            tvRelaySource.text = if (host.isEmpty()) "当前来源：$src" else "当前来源：$src · $host"
        }
        renderRelaySource()

        fun applyRelay(raw: String, announce: Boolean) {
            val v = RelayUrl.normalize(raw)
            if (raw.isNotEmpty() && v.isEmpty()) {
                etRelay.setText(appliedRelay)
                toast("地址格式不对，未保存")
                return
            }
            if (v.isNotEmpty() && !BuildConfig.DEBUG && !v.startsWith("https://")) {
                etRelay.setText(appliedRelay)
                toast("正式版中继必须使用 HTTPS")
                return
            }
            if (v != appliedRelay) {
                cfg.relayBase = v
                appliedRelay = v
                if (v != raw) etRelay.setText(v)
                Store.saveConfig()
                MonitorService.refresh(this)
                renderRelaySource()
                if (announce) {
                    toast(
                        when (com.coinsentinel.oss.data.RelayConfig.source()) {
                            com.coinsentinel.oss.data.RelayConfig.Source.CUSTOM -> "中继已切换"
                            com.coinsentinel.oss.data.RelayConfig.Source.BUILTIN -> "已恢复内置默认中继"
                            com.coinsentinel.oss.data.RelayConfig.Source.NONE -> "已清空中继，核心功能直连"
                        }
                    )
                }
            }
        }

        etRelay.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) applyRelay(etRelay.text.toString().trim(), announce = true)
        }
        pageSettings.findViewById<View>(R.id.btnRelayTest).setOnClickListener {
            val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
            if (base.isEmpty()) {
                toast("未配置中继")
                return@setOnClickListener
            }
            val shown = com.coinsentinel.oss.data.RelayConfig.redacted()
            toast("正在测试 $shown …")
            Thread({
                val result = try {
                    val req = okhttp3.Request.Builder()
                        .url("$base/fapi/v1/ping")
                        .header("User-Agent", com.coinsentinel.oss.net.Http.USER_AGENT)
                        .build()
                    com.coinsentinel.oss.net.Http.base.newCall(req).execute().use { r ->
                        "HTTP ${r.code}"
                    }
                } catch (e: Exception) {
                    e.message ?: "连接失败"
                }
                ui.post { toast("中继测试：$result") }
            }, "relay-test").start()
        }
        pageSettings.findViewById<View>(R.id.btnRelayReset).setOnClickListener {
            etRelay.setText("")
            applyRelay("", announce = true)
        }

        bindRefreshPicker()
        bindSparkPicker()

        // 断连告警分钟数（0=关闭）
        val etDisconnectMin = pageSettings.findViewById<EditText>(R.id.etDisconnectMin)
        etDisconnectMin.setText(cfg.disconnectAlertMin.toString())
        etDisconnectMin.doAfterTextChanged {
            val v = it?.toString()?.toIntOrNull() ?: return@doAfterTextChanged
            if (v in 0..1440 && v != cfg.disconnectAlertMin) {
                cfg.disconnectAlertMin = v
                Store.saveConfig()
                ui.removeCallbacks(guardRefreshTask)
                ui.postDelayed(guardRefreshTask, 900L)
            }
        }

        // 存活心跳小时数（0=关闭）
        val etHeartbeatHours = pageSettings.findViewById<EditText>(R.id.etHeartbeatHours)
        etHeartbeatHours.setText(cfg.heartbeatHours.toString())
        etHeartbeatHours.doAfterTextChanged {
            val v = it?.toString()?.toIntOrNull() ?: return@doAfterTextChanged
            if (v in 0..168 && v != cfg.heartbeatHours) {
                cfg.heartbeatHours = v
                Store.saveConfig()
                ui.removeCallbacks(guardRefreshTask)
                ui.postDelayed(guardRefreshTask, 900L)
            }
        }

        bindSwitch(R.id.swAutoStart, cfg.autoStart) { cfg.autoStart = it }

        pageSettings.findViewById<View>(R.id.btnExportRules).setOnClickListener { exportRules() }
        pageSettings.findViewById<View>(R.id.btnImportRules).setOnClickListener { importRules() }
        pageSettings.findViewById<View>(R.id.btnExportHistory).setOnClickListener { exportHistory() }

        pageSettings.findViewById<View>(R.id.btnToggleService).setOnClickListener {
            if (MonitorService.running) {
                MonitorService.stop(this)
                toast("监控已停止")
            } else {
                ensureServiceRunning()
            }
        }

        pageSettings.findViewById<View>(R.id.btnBattery).setOnClickListener { requestIgnoreBattery() }
        pageSettings.findViewById<View>(R.id.btnNotifPerm).setOnClickListener {
            when {
                !hasNotifPermission() -> requestNotifPermission()
                notificationsTurnedOff() -> {
                    toast("系统已关闭币哨通知，报警收不到")
                    openAppNotificationSettings()
                }
                else -> toast("通知权限已开启")
            }
        }
        pageSettings.findViewById<View>(R.id.btnDiag).setOnClickListener { showDiagnostics() }

        try {
            @Suppress("DEPRECATION")
            val info = packageManager.getPackageInfo(packageName, 0)
            pageSettings.findViewById<TextView>(R.id.tvVersion).text =
                "币哨 v${info.versionName} · 数据来源 Binance"
        } catch (e: Exception) {
            // keep default text
        }

        refreshSettingsState()
    }
}
