package com.coinsentinel.oss.feature.alerts

import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.service.AlarmPolicy
import com.coinsentinel.oss.service.MuteMenu
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.service.Notifier
import com.coinsentinel.oss.ui.RuleAdapter
import com.coinsentinel.oss.ui.RuleDialog

/**
 * 告警控制器（从 MainActivity 抽出的第六块，重构 P3 move-only）。
 *
 * 包含：setupAlerts（规则列表/新增/清空）、refreshRules、showMuteDialog（暂停告警）、
 * refreshMuteButton（暂停倒计时）、confirmRemoveRule。
 * 与原实现逐字一致（with(act) 包装），静音菜单、倒计时、删除确认全部保留。
 */
class AlertsController(private val act: MainActivity) {

    fun setupAlerts() = with(act) {
        val rv = pageAlerts.findViewById<RecyclerView>(R.id.rvRules)
        rv.layoutManager = LinearLayoutManager(this)
        // 关掉 change 动画：告警密集时 refreshRules 每 400ms 跑一次，
        // 全量 notifyDataSetChanged 会带一遍淡入淡出，肉眼可见地闪。
        // 行情列表和历史列表早就这么设了，规则列表漏了。
        rv.itemAnimator = null
        ruleAdapter = RuleAdapter(
            onToggle = { r, checked ->
                r.enabled = checked
                r.armed = true
                Store.saveRules()
                refreshRules()
                if (checked && Store.rules.any { it.enabled }) ensureServiceRunning()
            },
            onTap = { r -> RuleDialog.show(this, r.symbol, r) },
            onHold = { r -> confirmRemoveRule(r) }
        )
        rv.adapter = ruleAdapter

        pageAlerts.findViewById<View>(R.id.btnAddRule).setOnClickListener {
            RuleDialog.show(this, null, null)
        }
        pageAlerts.findViewById<View>(R.id.btnMute).setOnClickListener { showMuteDialog() }
        pageAlerts.findViewById<View>(R.id.btnHistory).setOnClickListener {
            showHistory()
        }
        pageAlerts.findViewById<View>(R.id.btnClearRules).setOnClickListener {
            if (Store.rules.isEmpty()) {
                toast("没有规则可清空")
                return@setOnClickListener
            }
            AlertDialog.Builder(this, R.style.DialogTheme)
                .setTitle("清空全部规则")
                .setMessage("将删除全部 ${Store.rules.size} 条告警规则，无法恢复。")
                .setPositiveButton("确认清空") { _, _ ->
                    Store.rules.clear()
                    Store.saveRules()
                    refreshRules()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        refreshRules()
    }

    fun refreshRules() = with(act) {
        if (!isRuleAdapterReady()) return
        ruleAdapter.submit(Store.rules.toList())
        val empty = Store.rules.isEmpty()
        pageAlerts.findViewById<View>(R.id.tvEmptyRules).visibility =
            if (empty) View.VISIBLE else View.GONE
        pageAlerts.findViewById<View>(R.id.rvRules).visibility =
            if (empty) View.GONE else View.VISIBLE
        pageAlerts.findViewById<TextView>(R.id.tvRuleCount).text =
            "告警规则 · ${Store.rules.size} 条（${Store.rules.count { it.enabled }} 条启用）"
        refreshMuteButton()
    }

    /**
     * 暂停告警。
     *
     * 底层本来就有「静音期」：点通知上的「停止响铃」会静音 5 分钟。但两个问题：
     *  - 入口藏在通知里，想主动少被打扰时找不到；
     *  - 静音期间界面上**完全看不出**，用户只会觉得「规则不响了」。
     *
     * 这里补一个显式入口：常用时长 + 剩余时间 + 取消。
     * 暂停期间本地通知和远程推送照常，压掉的只是响铃/全屏——暂停的是打扰，不是监控。
     *
     * 菜单里还有「永不暂停」这一档，和设置页的 `rowStopPause` 是同一个配置。
     * 放这里是因为它属于同一件事的两种反问：**我现在要不要静音** /
     * **以后每次停声要不要静音**。用户被「停一条、后面三条全吃掉」坑到时，
     * 一定是在这个按钮上找出路，不会想到去设置页翻。
     *
     * 这一档是**开关**而不是一次性时长：已经是「永不暂停」时再点一下改回默认档，
     * 否则用户在这个入口只能关不能开，还得回去设置页翻。
     * 文案里必须带「停止响铃后」——单写「永不暂停」会被读成「一直静音」，
     * 与真正想做的那件事（永久暂停）正好相反，而菜单里并没有永久暂停档。
     */
    fun showMuteDialog() = with(act) {
        val left = Notifier.muteMinutesLeft()
        val items = MuteMenu.items(
            leftMinutes = left,
            fromStop = Notifier.isMutedFromStop(),
            stopPauseMinutes = cfg.stopPauseMin
        )

        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle(if (left > 0) "响铃暂停，剩余 $left 分钟" else "暂停响铃")
            .setItems(MuteMenu.labels(items)) { _, which ->
                when (val item = items[which]) {
                    is MuteMenu.Item.Resume -> {
                        Notifier.unmute()
                        toast("已恢复响铃")
                    }
                    is MuteMenu.Item.Pause -> {
                        Notifier.muteForMinutes(item.minutes)
                        toast(
                            (if (item.minutes >= 60) "响铃暂停 ${item.minutes / 60} 小时"
                            else "响铃暂停 ${item.minutes} 分钟") + "，只发通知不响铃"
                        )
                    }
                    is MuteMenu.Item.StopPauseForever -> {
                        val target = MuteMenu.toggleTarget(item.currentMinutes)
                        cfg.stopPauseMin = target
                        Store.saveConfig()
                        if (target == 0) {
                            // 立刻生效：把这次自动暂停的尾巴清掉。手动暂停不动
                            val cleared = Notifier.clearStopPause()
                            toast(
                                if (cleared) "已设为永不暂停，并结束当前的自动暂停"
                                else "已设为永不暂停：停止响铃后下一条信号立刻响"
                            )
                        } else {
                            // 再点一下回到默认档：菜单里这一项是唯一开关，要能进也能出
                            toast("已改回：停止响铃后静音 ${AlarmPolicy.stopPauseLabel(target)}")
                        }
                    }
                }
                refreshMuteButton()
                renderStopPause() // 设置页同一项要跟着变
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 告警页右上角的暂停按钮：显示剩余时间，暂停中时用金色 */
    fun refreshMuteButton() = with(act) {
        val btn = runCatching { pageAlerts.findViewById<TextView>(R.id.btnMute) }.getOrNull()
            ?: return@with
        val left = Notifier.muteMinutesLeft()
        if (left > 0) {
            btn.text = if (left >= 60) {
                "响铃暂停 ${left / 60}h" + if (left % 60 > 0) "${left % 60}m" else ""
            } else {
                "响铃暂停 ${left}m"
            }
            btn.setTextColor(C_GOLD)
            // 停在告警页时让剩余时间自己走：否则「响铃暂停 30m」十分钟后还写着 30m，
            // 用户会以为暂停失效了。只挂一个，避免重复叠加
            ui.removeCallbacks(muteTick)
            ui.postDelayed(muteTick, 30_000L)
        } else {
            btn.text = "暂停"
            btn.setTextColor(C_DIM)
            ui.removeCallbacks(muteTick)
        }
    }

    /** 暂停倒计时：每 30 秒重绘一次按钮，暂停结束后自动变回「暂停」 */
    val muteTick: Runnable = Runnable { refreshMuteButton() }

    fun confirmRemoveRule(r: AlertRule) = with(act) {
        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("删除规则")
            .setMessage("${r.symbol} ${r.type.label} ${r.describe()}")
            .setPositiveButton("删除") { _, _ ->
                Store.removeRule(r.id)
                refreshRules()
                toast("已删除")
            }
            .setNegativeButton("取消", null)
            .show()
    }
}