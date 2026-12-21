package com.coinsentinel.feature.market

import android.annotation.SuppressLint
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.service.AlarmPolicy
import com.coinsentinel.net.EmotionApi
import com.coinsentinel.ui.MarketAdapter
import com.coinsentinel.data.Fmt
import com.coinsentinel.data.SparkInterval
import com.coinsentinel.data.Store
import com.coinsentinel.service.MonitorService
import com.coinsentinel.service.Notifier
import com.coinsentinel.service.TickerBus

/**
 * 行情控制器（从 MainActivity 抽出的第五块，重构 P3 move-only）。
 *
 * 包含：setupMarket（列表/拖动排序/各入口）、updateAlarmBanner/updateMarketEmpty、
 * persistDragOrder/sortedSymbols/resubmitMarket/showSortMenu、showAddSymbolDialog、
 * warnLoadFailuresOnce。与原实现逐字一致（with(act) 包装），
 * 拖动落盘、批量添加、加载失败提示全部保留。
 */
class MarketController(private val act: MainActivity) {

    fun setupMarket() = with(act) {
        // chip 行是横向滚动容器，Android 默认会保存/恢复 scrollX。用户滑到最右
        // （看到排序/添加币种）后重启 App，左侧「情绪/基准/背离雷达/事件/新闻」会
        // 全部停在屏幕外，看起来像功能入口消失。每次初始化复位到起点。
        pageMarket.findViewById<android.widget.HorizontalScrollView>(R.id.chipScroll)
            ?.scrollTo(0, 0)
        val rv = pageMarket.findViewById<RecyclerView>(R.id.rvMarket)
        rv.layoutManager = LinearLayoutManager(this)
        // 关掉列表项动画：每秒三次的价格刷新会不断触发 change 动画，
        // 淡入淡出叠加起来就是整屏发飘、掉帧的主因。
        rv.itemAnimator = null
        // 列表自身尺寸不随内容变化，跳过 adapter 变更引发的整表 requestLayout
        rv.setHasFixedSize(true)
        marketAdapter = MarketAdapter(
            onTap = { sym -> showSymbolMenu(sym) },

            onToggleMode = { sym ->
                applySymbolMode(sym, if (Store.isFutures(sym)) "spot" else "futures")
            },

            // v2.12.0：行情卡上的周期 chip 点击 → 切下一档横轴周期并立即重绘
            onSparkPeriodTap = { cycleSparkInterval() },

        )
        rv.adapter = marketAdapter

        // 长按卡片拖动排序（只允许上下）；松手时落盘，并把自动排序切回「默认」
        val touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = vh.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                // 手动排过序就必须退出自动排序，否则下一次刷新又被重排回去
                if (Store.config.marketSort != 0) {
                    Store.config.marketSort = 0
                    Store.saveConfig()
                }
                return marketAdapter.moveItem(from, to)
            }

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun isLongPressDragEnabled(): Boolean = true

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                persistDragOrder()
            }
        })
        touch.attachToRecyclerView(rv)
        resubmitMarket()

        pageMarket.findViewById<View>(R.id.btnSort).setOnClickListener {
            showSortMenu()
        }

        pageMarket.findViewById<View>(R.id.btnRadar).setOnClickListener {
            com.coinsentinel.ui.DivergencePage(this).show()
        }

        val btnEmotion = pageMarket.findViewById<TextView>(R.id.btnEmotion)
        btnEmotion.text = "—"
        btnEmotion.contentDescription = "市场情绪"
        btnEmotion.setOnClickListener { refreshEmotion() }
        refreshEmotion()


        pageMarket.findViewById<View>(R.id.btnNews).setOnClickListener {
            newsPage = com.coinsentinel.ui.NewsPage(this).apply { show() }
        }

        pageMarket.findViewById<View>(R.id.btnAddSymbol).setOnClickListener {
            showAddSymbolDialog()
        }

        pageMarket.findViewById<View>(R.id.btnStopAlarm).setOnClickListener {
            Notifier.muteAndStop()
            toast(
                if (cfg.stopPauseMin <= 0) "已停止响铃，后续告警照常响"
                else "已停止响铃，${AlarmPolicy.stopPauseLabel(cfg.stopPauseMin)}内不再响"
            )
            updateAlarmBanner()
        }

        updateMarketEmpty()
    }

    /**
     * 行情卡周期 chip：按 1s → 1m → 5m → 15m → 30m → 2h 循环切到下一档（v2.12.0）。
     *
     * 与设置页「走势线周期」写同一份配置（Store.config.sparkIntervalSec），
     * 改完立刻让行情列表按新周期重建序列并回填历史，不依赖下一次价格 tick 顺带刷新。
     */
    private fun cycleSparkInterval() = with(act) {
        val next = SparkInterval.next(Store.config.sparkIntervalSec)
        Store.config.sparkIntervalSec = next
        Store.saveConfig()
        val spanSec = MarketAdapter.SPARK_POINTS * next
        val span = when {
            spanSec < 60 -> "$spanSec 秒"
            spanSec < 3600 -> "${spanSec / 60} 分钟"
            else -> "${spanSec / 3600} 小时"
        }
        toast("走势线周期：${SparkInterval.label(next)} · 横轴覆盖最近 $span")
        refreshSparklines()
    }

    /** 行情页“情绪”位置直接显示恐慌指数数值；只刷新数值，不弹页。 */
    private fun refreshEmotion() = with(act) {
        val chip = pageMarket.findViewById<TextView>(R.id.btnEmotion)
        EmotionApi.fetch { fear, _ ->
            runOnUiThread {
                if (fear != null) {
                    chip.text = fear.value.toString()
                    chip.contentDescription = "市场情绪 ${fear.value}"
                } else if (chip.text.toString() == "情绪" || chip.text.isBlank()) {
                    chip.text = "—"
                }
            }
        }
    }

    /** 响铃时显示顶部红色横幅，给用户一个肯定能找到的停止入口 */
    fun updateAlarmBanner() = with(act) {
        try {
            pageMarket.findViewById<View>(R.id.bannerAlarm).visibility =
                if (TickerBus.alarmPlaying) View.VISIBLE else View.GONE
        } catch (e: Exception) {
            // ignore
        }
    }

    fun updateMarketEmpty() = with(act) {
        val empty = Store.symbols.isEmpty()
        pageMarket.findViewById<View>(R.id.tvEmptyMarket).visibility =
            if (empty) View.VISIBLE else View.GONE
        pageMarket.findViewById<View>(R.id.rvMarket).visibility =
            if (empty) View.GONE else View.VISIBLE
    }

    // ================= 行情排序 =================

    /** 拖动结束：把当前顺序写回 Store 并落盘（避免拖动过程中逐格写盘） */
    fun persistDragOrder() = with(act) {
        if (!isMarketAdapterReady()) return
        val order = marketAdapter.currentOrder()
        if (order.isEmpty()) return
        // 依赖 Store.setSymbols（同批任务在加）：内部原子替换 + 落盘。
        // 不能再用 clear()/addAll() 两步改写——服务线程在两步之间会读到 0 个币种而 stopSelf()，
        // 或用空列表启动轮询。
        Store.setSymbols(order)
    }

    fun sortedSymbols(): List<String> = with(act) {
        val list = Store.symbols.toList()
        when (Store.config.marketSort) {
            1 -> list.sortedByDescending { TickerBus.prices[it]?.changePercent ?: Double.NEGATIVE_INFINITY }
            2 -> list.sortedBy { TickerBus.prices[it]?.changePercent ?: Double.POSITIVE_INFINITY }
            3 -> list.sortedByDescending { TickerBus.prices[it]?.price ?: -1.0 }
            4 -> list.sorted()
            else -> list
        }
    }

    fun resubmitMarket() = with(act) {
        if (isMarketAdapterReady()) marketAdapter.submit(sortedSymbols())
    }

    fun showSortMenu() = with(act) {
        val names = arrayOf("默认（添加顺序）", "涨幅最高在前", "跌幅最大在前", "价格最高在前", "按名称")
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("行情排序")
            .setSingleChoiceItems(names, Store.config.marketSort) { d, which ->
                Store.config.marketSort = which
                Store.saveConfig()
                resubmitMarket()
                d.dismiss()
            }
            .show()
    }

    @SuppressLint("SetTextI18n")
    fun showAddSymbolDialog() = with(act) {
        val p = px(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, px(6), p, 0)
        }

        val input = EditText(this).apply {
            hint = "输入币名即可（自动补 USDT），逗号分隔可批量"
            setTextColor(C_TEXT)
            setHintTextColor(C_FAINT)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            background = ContextCompat.getDrawable(this@with, R.drawable.bg_input)
            setPadding(px(13), px(10), px(13), px(10))
            setSingleLine()
        }
        root.addView(input, LinearLayout.LayoutParams(-1, px(46)))

        val hint = TextView(this).apply {
            text = "热门币种"
            textSize = 11f
            setTextColor(C_DIM)
            setPadding(px(2), px(16), 0, px(8))
        }
        root.addView(hint)

        val grid = GridLayout(this).apply { columnCount = 3 }
        val m = px(4)
        for (sym in Store.POPULAR.take(9)) {
            val chip = TextView(this).apply {
                text = Fmt.base(sym)
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(C_GOLD)
                background = ContextCompat.getDrawable(this@with, R.drawable.bg_chip)
                setOnClickListener {
                    input.setText(sym)
                    input.setSelection(sym.length)
                }
            }
            val lp = GridLayout.LayoutParams()
            lp.width = 0
            lp.height = px(36)
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            lp.setMargins(m, m, m, m)
            grid.addView(chip, lp)
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, -2))

        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("添加监控币种")
            .setView(root)
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()

        trackDialog(dialog)
        dialog.setOnShowListener {
            // 键盘弹出时让对话框自身收缩，否则底部的「添加 / 取消」会被 IME 盖住，
            // 用户必须手动收起键盘才能点到（实测部分机型按钮坐标还会整体偏移）
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // 支持批量：逗号/空格/顿号/分号/斜杠/换行分隔，一次添加多个。
                // 只接受 ASCII 字母数字：`Store.addSymbol` 用的是 isLetterOrDigit()，
                // 汉字也算 Letter —— 输入"比特币"会被补成"比特币USDT"并真的进监控列表，
                // 币安回 Invalid symbol，该行永远没价，而且每轮轮询都带一个注定失败的请求。
                val rawParts = input.text.toString()
                    .split(Regex("[,，、;；/\\s]+"))
                    .map { it.trim().uppercase() }
                    .filter { it.isNotEmpty() }
                val invalid = rawParts.filter { !Regex("[A-Z0-9]{2,20}").matches(it) }
                val parts = rawParts
                    .filter { Regex("[A-Z0-9]{1,20}").matches(it) }
                    .filter { it.length >= 2 }
                    .map { s ->
                        // 只输币名时自动补 USDT：BTC → BTCUSDT
                        if (s.endsWith("USDT") || s.endsWith("USDC") || s.endsWith("USD")) s
                        else s + "USDT"
                    }
                    .filter { it.length <= 20 }
                    .distinct()
                if (parts.isEmpty()) {
                    toast(if (invalid.isNotEmpty()) "只能填字母和数字，比如 BTCUSDT" else "请输入有效的交易对")
                    return@setOnClickListener
                }
                var added = 0
                var dup = 0
                for (p in parts) {
                    if (Store.addSymbol(p)) added++ else dup++
                }
                if (added > 0) {
                    resubmitMarket()
                    updateMarketEmpty()
                    MonitorService.refresh(this)
                    refreshSettingsState()
                }
                toast(buildString {
                    append("已添加 ").append(added).append(" 个")
                    if (dup > 0) append("，").append(dup).append(" 个已存在")
                    if (invalid.isNotEmpty()) append("，").append(invalid.size).append(" 个含非法字符已跳过")
                })
                if (added > 0) dialog.dismiss()
            }
        }
        dialog.show()
    }

    /**
     * 配置/规则读取异常时提示一次。
     *
     * 这两类失败以前是静默的：内存里回落到默认值或空表，用户下一次保存就把默认值
     * 写回磁盘 —— 规则"自己消失"、推送突然不工作，而界面上没有任何线索。
     * 原文都已备份在 SharedPreferences（config_raw_backup / rules_raw_backup）。
     */
    fun warnLoadFailuresOnce() {
        with(act) {
            if (MainActivity.loadFailureWarned) return@with
            MainActivity.loadFailureWarned = true
            if (!Store.configLoadFailed && !Store.rulesLoadFailed) return@with
            val what = when {
                Store.configLoadFailed && Store.rulesLoadFailed -> "配置和规则"
                Store.configLoadFailed -> "配置"
                else -> "告警规则"
            }
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("本地数据读取失败")
                .setMessage(
                    "$what 的本地文件已损坏，已回退到默认值；原始内容已备份在应用私有目录。\n" +
                        "如果之后发现规则丢失或推送异常，可以联系开发者用备份恢复。"
                )
                .setPositiveButton("知道了", null)
                .show()
        }
    }
}