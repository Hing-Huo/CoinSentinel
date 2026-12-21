package com.coinsentinel.oss.service

import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.engine.RuleProgress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程内轻量事件总线：Service 接收行情，Activity 订阅刷新。
 */
object TickerBus {

    val prices = ConcurrentHashMap<String, Ticker>()

    /**
     * 每条规则当前的「距触发」读数（key = rule.id），由 Service 在每拍行情后写入。
     *
     * 放在总线上而不是让界面去反查引擎：引擎在 Service 里，界面拿不到；
     * 而且窗口涨跌幅/量能只能由引擎的队列算，界面自己重算必然对不上。
     */
    val ruleProgress = ConcurrentHashMap<String, RuleProgress.Info>()

    @Volatile
    var connected: Boolean = false

    @Volatile
    var stateMsg: String = "未启动"

    /** 给行情卡片显示的简短状态提示 */
    @Volatile
    var detail: String = ""

    /** 当前是否正在播放报警铃声，UI 据此显示停止入口 */
    @Volatile
    var alarmPlaying: Boolean = false

    private val alarmStateListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addAlarmStateListener(l: () -> Unit) {
        if (!alarmStateListeners.contains(l)) alarmStateListeners.add(l)
    }

    fun removeAlarmStateListener(l: () -> Unit) {
        alarmStateListeners.remove(l)
    }

    fun postAlarmState() {
        for (l in alarmStateListeners) {
            try {
                l()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private val tickerListeners = CopyOnWriteArrayList<(Ticker) -> Unit>()
    private val stateListeners = CopyOnWriteArrayList<(Boolean, String) -> Unit>()
    private val alertListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addAlertListener(l: () -> Unit) {
        if (!alertListeners.contains(l)) alertListeners.add(l)
    }

    fun removeAlertListener(l: () -> Unit) {
        alertListeners.remove(l)
    }

    fun postAlert() {
        for (l in alertListeners) {
            try {
                l()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    fun addTickerListener(l: (Ticker) -> Unit) {
        if (!tickerListeners.contains(l)) tickerListeners.add(l)
    }

    fun removeTickerListener(l: (Ticker) -> Unit) {
        tickerListeners.remove(l)
    }

    fun addStateListener(l: (Boolean, String) -> Unit) {
        if (!stateListeners.contains(l)) stateListeners.add(l)
    }

    fun removeStateListener(l: (Boolean, String) -> Unit) {
        stateListeners.remove(l)
    }

    fun postTicker(t: Ticker) {
        prices[t.symbol] = t
        for (l in tickerListeners) {
            try {
                l(t)
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    fun postState(connected: Boolean, msg: String) {
        this.connected = connected
        this.stateMsg = msg
        for (l in stateListeners) {
            try {
                l(connected, msg)
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}
