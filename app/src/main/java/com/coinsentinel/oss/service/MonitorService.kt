package com.coinsentinel.oss.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.Coalescer
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.DataSourceState
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.RuleType
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.engine.AlertContext
import com.coinsentinel.oss.engine.RuleEngine
import com.coinsentinel.oss.data.BinanceJumpType
import com.coinsentinel.oss.data.MarketHistory
import com.coinsentinel.oss.data.MarketHistoryCore
import com.coinsentinel.oss.net.BinanceSocket
import com.coinsentinel.oss.net.FundingApi
import com.coinsentinel.oss.net.RestPoller
import org.json.JSONObject

class MonitorService : Service() {
    /**
     * 同规则同币的最近一次推送时刻，用于挡 2 秒内的重复通知。
     *
     * **必须并发安全**：`handleTicker` 会被两条链路分别从 OkHttp WebSocket 线程
     * （BinanceSocket.parse → onTicker）与 OkHttp 响应线程（RestPoller.onResponse →
     * onTicker）直接调用，两路并存时这段代码是并发执行的。
     */
    private val recentFireAt = java.util.concurrent.ConcurrentHashMap<String, Long>()


    companion object {
        private const val TAG = "MonitorService"

        /** 幽灵墙去重记忆的存储位置 */
        private const val GHOST_KEY = "ghosts"

        /** 同规则同币 2 秒内只推一次，用于挡重复 tick */
        private const val DUP_FIRE_GUARD_MS = 2_000L

        const val ACTION_START = "com.coinsentinel.oss.START"
        const val ACTION_STOP = "com.coinsentinel.oss.STOP"
        const val ACTION_REFRESH = "com.coinsentinel.oss.REFRESH"

        /**
         * 被 AlarmManager 唤醒的"节拍"。
         *
         * 熄屏进入 Doze 后 CPU 挂起，`Handler.postDelayed` 一律不计时：断连告警、心跳、
         * 资金费率补采全靠它，结果最该报警的时候（行情已经断了、没有任何网络包来唤醒 CPU）
         * 反而最不报警。这里每 10 分钟用 setAndAllowWhileIdle 把 CPU 顶醒一次，
         * 主线程队列里早已到点的消息会立刻派发，所有定时任务自动"补跑"。
         */
        const val ACTION_WAKE_TICK = "com.coinsentinel.oss.WAKE_TICK"
        private const val WAKE_TICK_MS = 10 * 60_000L
        private const val REQ_WAKE_TICK = 7301

        /**
         * 「划掉任务后自启被系统拒绝」的一次性通知。
         *
         * 独立 ID（2103）：不能落进 2000–2005 的告警轮转槽，否则一条状态提示会把
         * 用户刚收到的那条真实价格告警顶掉；也不与 2100/2101/2102 三个固定状态位冲突。
         */
        private const val ID_AUTOSTART_BLOCKED = 2103
        private const val REQ_AUTOSTART_BLOCKED = 7811

        /** 只重算币种分组（切合约/现货），不重置规则、不清价格缓存 */
        const val ACTION_RELOAD = "com.coinsentinel.oss.RELOAD"

        /**
         * 只让配置生效，**不重建链路**。
         *
         * 与 [ACTION_REFRESH] 的分界线是「会不会改变连哪些地址、订哪些币」：
         * 不会就走这里。大单阈值、刷新间隔、推送渠道、响铃时长、断连分钟数
         * 都属于这一类——它们要么在触发时现读 config，要么只需要换个变量。
         *
         * 分出这条路径的原因是旧的「一律重建」代价极高：
         * `engine.resetAll()` 让「60 秒急涨」失明 60 秒、「5 分钟放量」失明 5 分钟；
         * `TickerBus.prices.clear()` 让行情页闪一下空白；
         * `wallTracker.reset()` 清掉幽灵表，导致同一堵墙被当成新墙反复报。
         * 而这些全都因为用户改了一个字符的大单阈值。
         */
        const val ACTION_CONFIG = "com.coinsentinel.oss.CONFIG"

        const val MODE_WS = "WS"
        const val MODE_REST = "REST"
        const val ACTION_STOP_ALARM = "com.coinsentinel.oss.action.STOP_ALARM"
        /** 通知栏「静音 1 小时」：停掉当前响铃，并让接下来一小时只留通知 */
        const val ACTION_MUTE_1H = "com.coinsentinel.oss.action.MUTE_1H"

        /** 大单合并窗口：这一波里出现的多笔一起推，避免一秒十几条通知 */
        /** 同一币种两次响铃的最小间隔 */
        /** 窗口内静默更新通知的最小间隔 */

        /**
         * 大单消失后等多久做最终判定（先用价格触及判定，没命中再等这个时间兜底）。
         *
         * 必须大于一个行情刷新周期，否则探针还没等到任何一条新 ticker 就超时了，
         * 价格判据等于没跑过。合约轮询最快 1 秒、熄屏降频会拉长，
         * 取 6 秒覆盖绝大多数配置；真没等到新行情时走 [AlertHistory.WALL_GONE]，不猜。
         */
        private const val GONE_PROBE_MS = 6_000L

        /** 资金费率刷新间隔：正常 3 分钟。有缓存时 ensure 会直接跳过，不会多打请求；
         *  失败后 3 分钟即可重试，不必像以前那样干等 15 分钟。 */
        private const val FUNDING_REFRESH_MS = 3 * 60_000L

        /** 常驻通知里价格摘要的刷新间隔：太快会一直闪通知栏，太慢又失去意义 */
        private const val NOTIF_PRICE_MS = 5_000L

        /**
         * 熄屏时的刷新间隔。
         *
         * 熄屏后没人看得见通知栏，继续每 5 秒 `notify()` 一次纯属白烧：
         * 每次都要跨进程把整条通知（含若干字符串与 PendingIntent）送进 SystemUI。
         * 放到 30 秒，亮屏瞬间会立刻补一次（见 [screenReceiver]），观感没有变化。
         */
        private const val NOTIF_PRICE_OFF_MS = 30_000L

        @Volatile
        var running = false
            private set

        /** 诊断上报节奏（v2.8.2）：首发 60 秒，之后每 10 分钟；配置变更后 30 秒补报 */
        private const val DIAG_FIRST_MS = 60_000L
        private const val DIAG_EVERY_MS = 10 * 60_000L
        private const val DIAG_AFTER_CONFIG_MS = 30_000L

        /** 当前实例（诊断快照用；弱引用，避免拖住已销毁的服务） */
        @Volatile
        private var activeRef: java.lang.ref.WeakReference<MonitorService>? = null

        /** 把服务/深度流状态写进诊断快照；服务未运行时只写 running=false */
        fun fillDiag(o: org.json.JSONObject) {
            o.put("svc", org.json.JSONObject().apply { put("running", running) })
            val svc = activeRef?.get() ?: return
            try {
                svc.fillDiagFields(o)
            } catch (e: Exception) {
                o.put("svcErr", (e.message ?: e.toString()).take(200))
            }
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, MonitorService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                Log.w(TAG, "stop service failed", e)
            }
        }

        fun refresh(ctx: Context) {
            if (!running) return
            val i = Intent(ctx, MonitorService::class.java).setAction(ACTION_REFRESH)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                Log.w(TAG, "refresh failed", e)
            }
        }

        /** 某币种切了合约/现货：只重算分组，不动规则状态 */
        fun reload(ctx: Context) {
            if (!running) return
            val i = Intent(ctx, MonitorService::class.java).setAction(ACTION_RELOAD)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                Log.w(TAG, "reload failed", e)
            }
        }

        /**
         * 只应用配置，不重启链路。
         *
         * 改大单阈值/距离、刷新间隔、推送渠道、响铃与静音参数时用它。
         * 这些改动都不影响「连哪里、订哪些币」，没必要把规则历史和去重记忆一起清掉。
         */
        fun applyConfig(ctx: Context) {
            if (!running) return
            val i = Intent(ctx, MonitorService::class.java).setAction(ACTION_CONFIG)
            try {
                ctx.startService(i)
            } catch (e: Exception) {
                Log.w(TAG, "applyConfig failed", e)
            }
        }
    }

    private var socket: BinanceSocket? = null
    private var poller: RestPoller? = null
    private val engine = RuleEngine()
    private val handler = Handler(Looper.getMainLooper())


    private var lastFail = ""

    @Volatile
    private var wsLive = false

    @Volatile
    private var restLive = false

    /** 本实例是否真的启动过取价链路：用来区分「进程被 STOP_ALARM 临时拉起」和「正在监控」 */
    @Volatile
    private var monitoring = false

    /** 服务创建时刻，诊断里用来算运行时长 */
    @Volatile
    private var svcStartedAt = 0L

    @Volatile
    private var pendingSave = false
    private var lastStateText = ""

    // ---- 断连超时告警：断线开始计时，超时仍未恢复则推送一次；恢复即取消 ----
    @Volatile
    private var disconnectScheduled = false

    /**
     * 断连告警的**绝对截止时刻**，单位是 [SystemClock.elapsedRealtime]（含休眠时间）。
     *
     * `handler.postDelayed` 走的是 uptimeMillis：Doze 下 CPU 挂起，计时根本不走。
     * 若只在断线时排一个 postDelayed，用户断线后立刻息屏，等到下一次
     * [ACTION_WAKE_TICK] 被闹钟顶醒时，旧实现只调 [onConnectivityChanged]，
     * 而它在 `disconnectScheduled == true` 时直接 return —— 最该报的断连永远报不出来。
     *
     * 存绝对时刻后，唤醒时只需拿当前值比一下，与中间休眠了多久完全无关。0 表示未计时。
     */
    @Volatile
    private var disconnectDeadlineElapsed = 0L

    private val disconnectTask = Runnable {
        disconnectScheduled = false
        disconnectDeadlineElapsed = 0L
        if (wsLive || restLive) return@Runnable // 已恢复，不报
        fireDisconnectAlert()
    }

    /** 断连超时后的实际上报：定时器与 wake tick 复核共用，保证两条链路口径一致 */
    private fun fireDisconnectAlert() {
        val min = Store.config.disconnectAlertMin
        val body = buildString {
            append("已断连超过 ").append(min).append(" 分钟\n")
            append("状态：").append(TickerBus.stateMsg).append("\n")
            if (lastFail.isNotEmpty()) append("最后错误：").append(lastFail)
        }
        try {
            // 固定 ID 覆盖式更新：断连是持续状态，重复报不应越积越多；
            // 也不能走告警轮转槽位，否则一条「断连」把真实价格告警顶掉
            Notifier.fireStatus(
                this, Notifier.ID_DISCONNECT,
                "行情哨兵行情已断开", body, Store.config
            )
            Log.w(TAG, "disconnect alert fired after ${min}min")
        } catch (e: Exception) {
            Log.w(TAG, "disconnect alert failed", e)
        }
    }

    /** 下一次唤醒拍；进程重建后由 onStartCommand 重新装填 */
    private fun scheduleWakeTick() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            am.setAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + WAKE_TICK_MS,
                wakeTickIntent()
            )
        } catch (e: Exception) {
            Log.w(TAG, "schedule wake tick failed", e)
        }
    }

    private fun cancelWakeTick() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            am.cancel(wakeTickIntent())
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun wakeTickIntent(): android.app.PendingIntent {
        val i = Intent(this, MonitorService::class.java).setAction(ACTION_WAKE_TICK)
        var flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or android.app.PendingIntent.FLAG_IMMUTABLE
        }
        return android.app.PendingIntent.getService(this, REQ_WAKE_TICK, i, flags)
    }

    private fun onConnectivityChanged(live: Boolean) {
        val min = Store.config.disconnectAlertMin
        if (live) {
            disconnectScheduled = false
            disconnectDeadlineElapsed = 0L
            handler.removeCallbacks(disconnectTask)
            // 恢复了就撤掉断连通知：留着只会让人以为还断着，
            // 而常驻服务通知上的「连接失败」文本会随状态刷新自动消失
            try {
                Notifier.cancelStatus(this, Notifier.ID_DISCONNECT)
            } catch (e: Exception) {
                // ignore
            }
        } else if (min > 0 && !disconnectScheduled) {
            disconnectScheduled = true
            val delay = min * 60_000L
            // 截止时刻用 elapsedRealtime：即使这段延迟在 Doze 里完全不走，
            // 唤醒后也能靠 recheckDisconnectDeadline() 判断是否早已超时
            disconnectDeadlineElapsed = SystemClock.elapsedRealtime() + delay
            handler.postDelayed(disconnectTask, delay)
        }
    }

    /**
     * 唤醒拍里**无条件**复核断连截止时刻。
     *
     * 不能因为 `disconnectScheduled == true` 就跳过：那恰恰是「定时器已排队、但 Doze
     * 下计时不走」的状态，跳过等于永远不报。这里只认绝对时刻，到点立刻上报并清状态。
     * 幂等：定时器先跑过时 deadline 已被清 0，这里什么都不做。
     */
    private fun recheckDisconnectDeadline() {
        val deadline = disconnectDeadlineElapsed
        if (deadline <= 0L) return
        if (SystemClock.elapsedRealtime() < deadline) return
        handler.removeCallbacks(disconnectTask)
        disconnectScheduled = false
        disconnectDeadlineElapsed = 0L
        if (wsLive || restLive) {
            Log.i(TAG, "wake tick 复核：断连期间已恢复，撤销超时告警")
            return
        }
        Log.w(TAG, "wake tick 复核：断连已超时，立即补报（Doze 期间定时器未走）")
        fireDisconnectAlert()
    }

    /** 诊断字段：服务与深度流的真实状态（由 companion.fillDiag 调用） */
    private fun fillDiagFields(o: org.json.JSONObject) {
        val svc = o.optJSONObject("svc") ?: org.json.JSONObject().also { o.put("svc", it) }
        svc.put("monitoring", monitoring)
        svc.put("uptimeMin", if (svcStartedAt > 0) (System.currentTimeMillis() - svcStartedAt) / 60000L else 0L)
        svc.put("wsLive", wsLive)
        svc.put("restLive", restLive)
    }

    // ---- 存活心跳：每 N 小时静默推送一次"运行正常"，确认服务还活着 ----
    private val heartbeatTask = object : Runnable {
        override fun run() {
            sendHeartbeat()
            scheduleHeartbeat()
        }
    }

    private fun scheduleHeartbeat() {
        handler.removeCallbacks(heartbeatTask)
        val h = Store.config.heartbeatHours
        if (h > 0) handler.postDelayed(heartbeatTask, h * 3_600_000L)
    }

    /** 常驻通知里的价格摘要：最多 3 个币种，锁屏下拉一眼看到，不用打开 App */
    private fun priceLine(): String {
        val syms = Store.symbols.toList()
        if (syms.isEmpty()) return ""
        return syms.take(3).joinToString("  ") { s ->
            val t = TickerBus.prices[s]
            if (t == null || t.price <= 0.0) "${Fmt.base(s)} --"
            else "${Fmt.base(s)} ${Fmt.price(t.price)}"
        }
    }

    private val notifTick = object : Runnable {
        override fun run() {
            if (!running) return
            refreshServiceNotification()
            // 熄屏降频：通知栏不可见时没必要每 5 秒跨进程更新一次
            val delay = if (screenInteractive()) NOTIF_PRICE_MS else NOTIF_PRICE_OFF_MS
            handler.postDelayed(this, delay)
        }
    }

    /**
     * 刷新常驻通知。
     *
     * 响铃期间这条通知会额外挂一个「停止响铃」——告警通知可能被折叠、被划走，
     * 或被全屏闹钟页挡住，而常驻通知一定在通知栏里，是最稳的兜底停止入口。
     *
     * `!monitoring` 直接返回：进程可能是被通知按钮拉起来的（那时 onCreate 已置
     * running=true，但什么都没在跑），此时 notify 会留下一条名不副实的「运行中」，
     * 而服务马上就 stopSelf 了，没人会再去撤它。
     */
    /** 上一次常驻通知的文本与响铃按钮状态：完全相同就不必再跨进程 notify 一次 */
    private var lastSvcText = ""
    private var lastSvcRingStop = false

    private fun refreshServiceNotification() {
        if (!running || !monitoring) return
        val prices = priceLine()
        if (prices.isEmpty()) return
        val head = if (lastStateText.isEmpty()) "监控运行中" else lastStateText
        // 暂停告警期间必须让人看得见：否则「规则不响了」会被当成故障。
        // 常驻通知是唯一在任何界面都能看到的地方（锁屏下拉即可）
        val muted = Notifier.muteMinutesLeft()
        val muteTag = if (muted > 0) {
            " · 已暂停" + if (muted >= 60) " ${muted / 60}h" else " ${muted}m"
        } else {
            ""
        }
        val text = "$head$muteTag · $prices"
        val ringStop = TickerBus.alarmPlaying
        // 文本与按钮状态都没变就跳过：每 5 秒一次的跨进程 notify 在价格
        // 静止（停盘 / 熄屏降频到 30 秒）时纯属浪费，还会让通知时间戳无谓刷新
        if (text == lastSvcText && ringStop == lastSvcRingStop) return
        lastSvcText = text
        lastSvcRingStop = ringStop
        Notifier.updateServiceNotification(
            this,
            "行情哨兵监控运行中",
            text,
            ringStop = ringStop
        )
    }

    private fun sendHeartbeat() {
        val mode = if (wsLive) "实时推送" else if (restLive) "轮询中" else "未连接"
        val body = "状态：$mode\n" +
            "监控 ${Store.symbols.size} 个币种 · ${Store.rules.count { it.enabled }} 条规则启用\n" +
            "今日已告警 ${AlertHistory.todayCount()} 次"
        try {
            Notifier.fireQuiet(this, "行情哨兵心跳 · 运行正常", body, Store.config)
        } catch (e: Exception) {
            Log.w(TAG, "heartbeat failed", e)
        }
    }

    private val saveTask = Runnable {
        pendingSave = false
        try {
            Store.saveRules()
        } catch (e: Exception) {
            Log.w(TAG, "save rules failed", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        activeRef = java.lang.ref.WeakReference(this)
        svcStartedAt = System.currentTimeMillis()
        // 记住 Context：进程被杀后用户再点「停止响铃」，新进程里才有东西能撤掉那条常驻通知
        Notifier.rememberContext(this)
        Notifier.initChannels(this)
        socket = BinanceSocket(
            onTicker = { t -> handleTicker(t) },
            onState = { ok, msg -> handleState(MODE_WS, ok, msg) },
            onFail = { reason -> handleWsFail(reason) }
        )
        poller = RestPoller(
            onTicker = { t -> handleTicker(t) },
            onState = { ok, msg -> handleState(MODE_REST, ok, msg) },
            onFailStreak = { n -> handleRestFail(n) }
        )

        registerNetMonitor()
        registerScreenMonitor()
    }

    // ===================== 屏幕亮灭：熄屏自动降频 =====================

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val on = intent?.action == Intent.ACTION_SCREEN_ON
            try {
                poller?.setScreenOn(on)
                if (on) {
                    // 熄屏期间通知是 30 秒一更，亮屏立刻补一次，避免看到过期价格；
                    // 同时把节拍拉回 5 秒
                    refreshServiceNotification()
                    handler.removeCallbacks(notifTick)
                    handler.postDelayed(notifTick, NOTIF_PRICE_MS)
                }
            } catch (e: Exception) {
                // ignore
            }
            Log.i(TAG, "screen " + (if (on) "on" else "off"))
        }
    }

    private fun registerScreenMonitor() {
        try {
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, f)
            }
            val on = screenInteractive()
            poller?.setScreenOn(on)
        } catch (e: Exception) {
            Log.w(TAG, "register screen monitor failed", e)
        }
    }

    private fun screenInteractive(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
    } catch (e: Exception) {
        true
    }

    // ===================== 网络变化监听 =====================

    @Volatile
    private var lastNetAt = 0L

    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            val now = System.currentTimeMillis()
            // 启动瞬间也会回调一次，5 秒内不重复触发
            if (now - lastNetAt < 5000L) return
            lastNetAt = now
            if (!running) return
            // 网络切换往往意味着 VPN/代理状态变了：刷新 DoH 旁路开关，
            // 否则后台一直按旧状态走（VPN 已开还在多绕 DoH，或 VPN 已关仍直连被污染）
            try {
                (application as com.coinsentinel.oss.App).refreshNetworkMode()
            } catch (e: Exception) {
                // ignore
            }
            Log.i(TAG, "网络恢复，重新建立连接")
            try {
                // 只重连取价链路，不要走 startMonitoring()：
                // 那会重置大单档案、让大单监控进 20 秒预热盲窗，并清空规则的价格窗口。
                // 深度流自己有退避重连，这里不动它。
                handler.post { resyncSources() }
            } catch (e: Exception) {
                Log.w(TAG, "reconnect failed", e)
            }
        }
    }

    private fun registerNetMonitor() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(netCallback)
        } catch (e: Exception) {
            Log.w(TAG, "register net callback failed", e)
        }
    }

    private fun unregisterNetMonitor() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.unregisterNetworkCallback(netCallback)
        } catch (e: Exception) {
            // ignore
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        if (action == MonitorService.ACTION_STOP_ALARM || action == MonitorService.ACTION_MUTE_1H) {
            if (action == MonitorService.ACTION_STOP_ALARM) {
                Notifier.muteAndStop()
                Log.i(TAG, "通知栏点了停止响铃，自动暂停 ${Notifier.stopPauseMinutes()} 分钟（0=永不暂停）")
            } else {
                Notifier.muteForMinutes(60)
                Log.i(TAG, "通知栏点了静音 1 小时")
            }
            // 停完立刻刷一次常驻通知：「停止响铃」按钮只在响铃期间挂，
            // 留着不撤会让人以为没停掉，再去点第二遍
            refreshServiceNotification()
            // 这个 intent 可能把已死的进程重新拉起来：onCreate 已经把 running 置 true，
            // 若直接返回 START_STICKY，界面会显示「运行中」却什么都没跑，
            // 系统重启时还会以 null intent 进来把监控真的启动起来。没启动过就干净退出。
            if (!monitoring) {
                running = false
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }

        if (action == ACTION_STOP) {
            stopMonitoring()
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafe()

        if (action == ACTION_WAKE_TICK) {
            // 闹钟把 CPU 顶醒了：主线程队列里到点的消息此刻会被立刻派发，
            // 这里再补一次断连判定，避免定时器被长时间休眠推迟后一直不触发。
            if (!monitoring) {
                running = false
                cancelWakeTick()
                stopSelf()
                return START_NOT_STICKY
            }
            onConnectivityChanged(wsLive || restLive)
            // 关键补充：不能只靠 onConnectivityChanged —— 它在 disconnectScheduled 为 true
            // 时直接 return，而 Doze 里恰恰就是「已排队但计时不走」的状态。
            // 这里按 elapsedRealtime 的绝对时刻复核，到点立刻补报。
            recheckDisconnectDeadline()
            scheduleWakeTick()
            return START_STICKY
        }

        if (action == ACTION_RELOAD) {
            try {
                // 切了现货/合约：24h 成交额与价格口径都变了，丢掉旧的 5m 聚合器
                // 与量能基线，否则下一笔 tick 的差值可能是一根假放量柱。
                Store.symbols.forEach { MarketHistory.resetPriceBaseline(it) }
                resyncSources()
            } catch (e: Exception) {
                Log.w(TAG, "reload symbols failed", e)
            }
            return START_STICKY
        }

        if (action == ACTION_CONFIG) {
            // 只让新配置生效，不碰链路：规则的价格历史、行情缓存、大单去重记忆全部保留
            try {
                applyConfigOnly()
            } catch (e: Exception) {
                Log.w(TAG, "apply config failed", e)
            }
            return START_STICKY
        }

        if (action == ACTION_REFRESH) {
            engine.resetAll()
            TickerBus.prices.clear()
            // 数据源 / 中继地址变了，价格与 24h 成交额的来源可能整体切换
            Store.symbols.forEach { MarketHistory.resetPriceBaseline(it) }
            // force：这条路径的语义就是"重建链路"，必须绕过下面的幂等短路
            return if (startMonitoring(force = true)) START_STICKY else START_NOT_STICKY
        }

        // 币种被删光时 startMonitoring 会 stopSelf 并返回 false：
        // 必须跟着返回 NOT_STICKY，否则系统会反复复活一个无事可做的服务
        return if (startMonitoring()) START_STICKY else START_NOT_STICKY
    }

    private fun startForegroundSafe() {
        try {
            val text = if (TickerBus.connected) {
                "已连接 · ${Store.symbols.size} 个币种"
            } else {
                "连接中 · ${Store.symbols.size} 个币种"
            }
            val n = Notifier.serviceNotification(this, "行情哨兵监控运行中", text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Notifier.ID_SERVICE, n,
                    if (Build.VERSION.SDK_INT >= 34)
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else 0
                )
            } else {
                startForeground(Notifier.ID_SERVICE, n)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    /**
     * 用户切换了某个币种的合约/现货后重新对齐数据链路。
     *
     * 不能只调 poller.reloadSymbols()：纯现货模式下 WebSocket 成功后会主动停掉 poller，
     * 此时 reload 遇到 stopped 直接返回，切换看起来「没反应」。这里重启轮询，
     * 并在出现合约币种时停掉现货 WS，避免推送把合约价覆盖成现货价。
     */
    private fun resyncSources() {
        if (!running) return
        val list = Store.symbols.toList()
        val fut = Store.config.futures
        val hasFuturesSymbol = list.any { Store.isFutures(it, fut) }

        if (hasFuturesSymbol) {
            try {
                socket?.stop()
            } catch (e: Exception) {
                // ignore
            }
            wsLive = false
            restLive = false
        }

        // WebSocket 还活着时不要再拉起轮询：socket.start() 在目标没变时会直接返回，
        // 不会触发 onOpen/handleState，也就没人去停 poller —— 结果是两路行情长期并行，
        // 旧价会插回实时价里，穿越类规则可能被这来回抖动打出误报。
        val keepWs = !hasFuturesSymbol && !Store.config.restOnly && wsLive
        if (!keepWs) {
            try {
                poller?.start(list, fut)
            } catch (e: Exception) {
                Log.w(TAG, "resync poller failed", e)
            }
        }

        if (!hasFuturesSymbol && !Store.config.restOnly) {
            try {
                socket?.start(list, false)
            } catch (e: Exception) {
                Log.w(TAG, "resync socket failed", e)
            }
        }
        publishState(if (keepWs) "网络已恢复 · 实时" else "已切换数据源")
    }

    /**
     * 让「不算链路变更」的配置立刻生效。
     *
     * 这里做的全是「换变量 / 重排定时器」，没有一处会断开连接或清状态。
     * 分界线见 [ACTION_CONFIG] 的注释。
     */
    private fun applyConfigOnly() {
        val cfg = Store.config

    }

    /**
     * @param force true 时才允许"重建链路"。正常的 ACTION_START（开机自启、
     *   划掉最近任务后系统重投、用户重复点开始）在已监控状态下必须幂等——
     *   否则会清掉 1.2 秒合并窗口里的大单（永久丢失、不入历史）、把大单告警
     *   打进 20 秒预热盲窗、清零 60 秒响铃节流、并把持仓量窗口重置。
     * @return false 表示没有任何币种可监控、服务已 stopSelf——
     *   调用方（onStartCommand）此时必须返回 START_NOT_STICKY，
     *   否则系统会按 STICKY 语义反复把一个无事可做的服务复活。
     */
    private fun startMonitoring(force: Boolean = false): Boolean {
        if (monitoring && !force) {
            Log.i(TAG, "已在监控中，忽略重复的 start")
            return true
        }
        if (Store.symbols.isEmpty()) {
            handleState(MODE_WS, false, "请先添加币种")
            // 没有任何币种 = 没有任何工作可做。留着前台服务只会挂一条永不更新的
            // "连接中 · 0 个币种"（refreshServiceNotification 因 !monitoring 直接返回），
            // 而且 START_STICKY 还会让系统反复把它复活。
            monitoring = false
            cancelWakeTick()
            stopSelf()
            return false
        }
        wsLive = false
        restLive = false

        val list = Store.symbols.toList()
        val fut = Store.config.futures
        // 混合模式下只要有任意一个币种走合约，就不能用现货 WebSocket——
        // 否则推送会把合约价覆盖成现货价。
        val hasFuturesSymbol = list.any { Store.isFutures(it, fut) }

        // 轮询先行兜底：3 秒内必出数据，不用等 WebSocket 超时
        try {
            poller?.start(list, fut)
        } catch (e: Exception) {
            Log.e(TAG, "start poller failed", e)
        }

        // 合约模式只用 REST：fstream 在国内被墙，硬连只会不断重连、把状态刷成「连接失败」。
        val skipWs = Store.config.restOnly || hasFuturesSymbol
        if (skipWs) {
            Log.i(TAG, "跳过 WebSocket（仅轮询 / 合约行情模式）")
        } else {
            try {
                socket?.start(list, fut)
            } catch (e: Exception) {
                Log.e(TAG, "start socket failed", e)
            }
        }

        monitoring = true
        scheduleWakeTick()
        scheduleHeartbeat()
        handler.removeCallbacks(notifTick)
        handler.postDelayed(notifTick, NOTIF_PRICE_MS)
        // 资金费率变化很慢（8 小时结算一次），15 分钟补一次即可
        FundingApi.ensure(list)
        handler.removeCallbacks(fundingTask)
        handler.postDelayed(fundingTask, FUNDING_REFRESH_MS)
        return true
    }

    private val fundingTask = object : Runnable {
        override fun run() {
            try {
                FundingApi.ensure(Store.symbols.toList())
            } catch (e: Exception) {
                Log.w(TAG, "funding refresh failed", e)
            }
            handler.postDelayed(this, FUNDING_REFRESH_MS)
        }
    }

    private fun stopMonitoring() {
        monitoring = false
        cancelWakeTick()
        // 停止后不再有任何断连计时：残留的 deadline 会让下一次唤醒（或复用的实例）
        // 把很久以前的一次断连当成刚超时补报一次
        handler.removeCallbacks(disconnectTask)
        disconnectScheduled = false
        disconnectDeadlineElapsed = 0L
        // 用户主动停止：把缓冲区里最后一根 5m 也写掉
        MarketHistory.flushNow()
        // 停止前把"已装填 / 最近触发"落盘：否则 1.2 秒合并窗口里的状态会随
        // 下一行 removeCallbacks 一起消失，下次启动读回旧 armed → 条件仍在时重复推同一条。
        try {
            Store.saveRules()
        } catch (e: Exception) {
            Log.w(TAG, "save rules on stop failed", e)
        }
        // 停止即"不再实时"：清掉价格缓存，否则行情页会继续显示最后一笔价格，看起来像在刷新。
        TickerBus.prices.clear()
        // 复位成交额基线：不然几小时后再启动，第一笔 tick 会把这段时间的成交额差分进一根
        // 5m 柱，出现暴涨的假放量柱（以及跟着来的量能规则误报）。
        try {
            Store.symbols.forEach { MarketHistory.resetPriceBaseline(it) }
        } catch (e: Exception) {
            Log.w(TAG, "reset price baseline failed", e)
        }
        try {
            socket?.stop()
        } catch (e: Exception) {
            // ignore
        }
        try {
            poller?.stop()
        } catch (e: Exception) {
            // ignore
        }
        handler.removeCallbacksAndMessages(null)
        socket = null
        engine.resetAll()
        TickerBus.postState(false, "已停止")
        running = false
        Notifier.stopAlarm()
    }

    private fun handleState(source: String, ok: Boolean, msg: String) {
        if (source == MODE_WS) {
            wsLive = ok
            if (ok) {

                // 实时通道已接管，停掉轮询省流量
                try {
                    poller?.stop()
                } catch (e: Exception) {
                    // ignore
                }
                restLive = false
            }
        } else {
            // 必须在判空之后再写 restLive：WS 接管期间 poller 已停，
            // 此时一条"在途"的 REST 响应回来若把 restLive 置 true，
            // WS 随后掉线时 handleWsFail 会以为还有轮询可用而不再拉起 poller，
            // 结果是状态栏写着「轮询中」、实际两路都停了，行情彻底静默。
            if (wsLive) return
            restLive = ok
        }
        publishState(msg)
    }

    private fun publishState(extra: String) {
        val live = wsLive || restLive
        onConnectivityChanged(live)
        // 推送只走币安，源名是确定的；轮询要取实际选中的那家，
        // 否则用户永远看不出「价格到底是不是币安的」。
        // 合约源由 FundingApi 写入，这里一起拼出来实时展示。
        if (wsLive) DataSourceState.spot = "币安"
        val src = DataSourceState.summary()
        val text = when {
            wsLive -> "实时 · $src"
            restLive -> "轮询 · $src"
            else -> extra
        }
        TickerBus.detail = text
        TickerBus.postState(live, text)
        if (text != lastStateText) {
            lastStateText = text
            // ringStop 必须带上：响铃期间状态一变（断线/切源/网络恢复），
            // 这条通知就会被重建。不带参数时按钮默认消失，而常驻通知上的
            // 「停止响铃」是全屏页被折叠、告警被划走之后唯一的兜底停止入口，
            // 恰恰在响铃期间最容易发生状态变化。
            Notifier.updateServiceNotification(
                this, "行情哨兵监控运行中", text,
                ringStop = TickerBus.alarmPlaying
            )
        }
    }

    private fun handleWsFail(reason: String) {
        wsLive = false
        lastFail = reason
        Log.w(TAG, "ws fail: $reason")
        // 轮询若已停（此前 WS 成功过），立刻拉回来兜底
        if (!restLive && !Store.config.restOnly) {
            try {
                poller?.start(Store.symbols.toList(), Store.config.futures)
            } catch (e: Exception) {
                // ignore
            }
        }
        publishState("连接失败：$reason")
    }

    private fun handleRestFail(n: Int) {
        if (wsLive) return
        restLive = false
        if (n >= 4) publishState("网络受限，需开启代理才能连币安")
    }

    /**
     * 把每条规则当前的「距触发」读数写进总线，供规则列表展示。
     *
     * 只处理**这一拍对应的币种**：规则通常按币分，24 条里同一币的只有 2–3 条，
     * 不必每拍都遍历全部规则做窗口计算。
     *
     * 展示失败绝不能影响告警：这里吞掉异常，宁可这一行不显示，
     * 也不能让一条 UI 辅助信息把 onTicker 之后的推送链路带崩。
     */
    private fun publishProgress(t: Ticker, rules: List<AlertRule>) {
        val key = t.symbol.uppercase()
        for (r in rules) {
            if (!r.enabled || !r.symbol.equals(key, ignoreCase = true)) continue
            val p = try {
                engine.progress(r, t)
            } catch (e: Exception) {
                null
            }
            if (p == null) {
                TickerBus.ruleProgress.remove(r.id)
            } else {
                TickerBus.ruleProgress[r.id] = p
            }
        }
    }

    private fun handleTicker(t: Ticker) {
        // 价格聚合成 5m OHLC 落库（没有配置任何规则时也要记录）。
        // 带上 24h 累计成交额，落库层靠它差分出每根柱的成交量
        MarketHistory.onPrice(t.symbol, t.price, t.ts, t.quoteVolume)

        TickerBus.postTicker(t)

        // 顺手判断"刚消失的大单是不是被吃掉了"——价格触及那个价位就是成交

        val rules = Store.rules
        if (rules.isEmpty()) return

        val fired: List<AlertRule> = try {
            engine.onTicker(t, rules)
        } catch (e: Exception) {
            Log.w(TAG, "rule engine error", e)
            emptyList()
        }

        // 把「离触发还差多少」同步给规则页。
        //
        // 必须放在 fired 的空判断**之前**：绝大多数 tick 都没有命中，
        // 而恰恰是这些「没命中」的时刻，用户才需要看到「还差 0.8%」。
        publishProgress(t, rules)

        if (fired.isEmpty()) return

        // 同一条规则对同一个币，2 秒内只推一次。
        //
        // 实测历史里出现过同一秒、标题完全相同的两条记录（如 10-29 02:00:52 BNB 749.29）。
        // 成因是同一 tick 被两条链路各处理了一次（现货 / 合约泳道），规则本身已经 armed=false，
        // 但两次事件之间价格回撤又把它重新装填了，于是连推两条。
        //
        // 这里只挡 2 秒内的重复，不影响正常冷却：v2.3.x 曾用 60 秒节流，
        // 那会把「价格回退后重新触发」的真信号也吞掉，范围大得多。
        val nowMs = System.currentTimeMillis()
        // 超过上限整体清空：这层只是 2 秒去重，清空后最多多放行一条，
        // 而按条淘汰要额外维护顺序，不值得
        if (recentFireAt.size > 512) recentFireAt.clear()
        val fresh = fired.filter { r ->
            val k = r.id + "|" + t.symbol
            // **必须用 compute 做原子读改写**：现货与合约是两条线程，
            // 同一 tick 可能同时进到这里。先 get 再 put 的写法两边都会读到旧值、
            // 都判定"不在 2 秒内"，于是各推一条——正是这层想挡住的重复。
            var allowed = false
            recentFireAt.compute(k) { _, last ->
                if (last != null && nowMs - last < DUP_FIRE_GUARD_MS) {
                    last
                } else {
                    allowed = true
                    nowMs
                }
            }
            allowed
        }
        if (fresh.isEmpty()) return

        // 这里不再做「同币种 60 秒只推一次」的节流。
        //
        // 那层节流命中后只打一行日志，通知 / 推送 / 历史全部跳过——而规则引擎
        // 在此之前已经把 armed=false、lastFireAt=now 写进去了，所以这条告警
        // 不是延后，是彻底丢失：价格不回退，该规则就再也不会触发。
        //
        // 防刷屏靠两层，都发生在这一层之外：
        //   1. 每条规则自己的 cooldownSec + armed（穿越型触发后要价格回退才重新装填）；
        //   2. 同一 tick 里多条规则命中时由 fireMerged 合并成一条通知。
        // 因此这里只需要保证「命中了就一定推出去」。
        // 触发瞬间的上下文：动量 / 量能 / 持仓 / 距高低点。
        // 锁屏上只看到「突破 65000」是没法判断该不该动手的，这几项才是。
        // 持仓这一项必须标清来源与窗口：Gate 兜底时百分比仍可能触发规则，
        // 但用户看到「持仓 +5%」不能以为和币安是同一口径。
        // 量能必须显示「触发那条规则所用的窗口」。
        // 之前固定用 volumeRatio(300s vs 1800s)，而规则用的是按自身窗口自适应的环比，
        // 于是出现「规则要求 ≥50×、通知里写 15.6×」的自相矛盾。
        val volRule = fresh.firstOrNull { it.type == RuleType.VOLUME_SURGE }
        val volRatioShown = if (volRule != null) {
            engine.volumeSurgeRatio(t.symbol, volRule.windowSec, t.ts)
                .takeIf { it > 0.0 } ?: engine.volumeRatio(t.symbol)
        } else {
            engine.volumeRatio(t.symbol)
        }
        val snap = AlertContext.Snapshot(
            chg5mPct = engine.changePctOver(t.symbol, 300, t.price, t.ts),
            volRatio = volRatioShown,
            oiPct = Double.NaN,
            distHighPct = AlertContext.distToHigh(t.price, t.high),
            distLowPct = AlertContext.distToLow(t.price, t.low),
            // 0 表示数据缺失（中继未升级到 v5 / 该源不提供），传 NaN 让展示层跳过。
            // > 1 视作数据坏了（有的中继误传百分数），和策略层同一口径，
            // 否则通知里会出现「主动买占比 6000%」这种读数
            takerBuyPct = if (t.takerBuyRatio > 0.0 && t.takerBuyRatio <= 1.0) {
                t.takerBuyRatio * 100.0
            } else {
                Double.NaN
            },
        )

        val now = System.currentTimeMillis()
        try {
            Notifier.fireMerged(this, fresh, t, Store.config, snap)
        } catch (e: Exception) {
            Log.w(TAG, "notify failed", e)
        }
        for (r in fresh) {
            AlertHistory.add(
                AlertHistory.Rec(
                    at = now,
                    symbol = t.symbol,
                    title = "${r.type.label} · ${r.describe()}",
                    price = t.price,
                    kind = AlertHistory.Kind.RULE,
                    // 通知正文原样落库：否则历史里只剩一行标题，
                    // 当时的 24h 涨跌 / 动量 / 量能 / 持仓 / 距高低点全都看不到
                    note = Notifier.ruleBody(r, t, snap),
                    // 验证真实性用：规则类型 / 阈值 / 方向 / 窗口
                    verifyMeta = ""
                )
            )
        }
        val detail = fired.joinToString(", ") { "${it.type.name}@${it.threshold}" }
        Log.i(TAG, "ALERT ${t.symbol} ${fired.size} 条 [$detail] @ ${t.price}")

        if (!pendingSave) {
            pendingSave = true
            handler.removeCallbacks(saveTask)
            handler.postDelayed(saveTask, 1200L)
        }

        handler.post { TickerBus.postAlert() }
    }

    override fun onDestroy() {
        cancelWakeTick()
        // 系统回收时不一定走 stopMonitoring()，规则状态也要在这里补一次落盘
        try {
            Store.saveRules()
        } catch (e: Exception) {
            Log.w(TAG, "save rules on destroy failed", e)
        }
        running = false
        if (activeRef?.get() === this) activeRef = null
        unregisterNetMonitor()
        try {
            unregisterReceiver(screenReceiver)
        } catch (e: Exception) {
            // ignore
        }
        // 服务被销毁前把还没落盘的告警历史 / 行情历史写掉
        AlertHistory.flushNow()
        MarketHistory.flushNow()
        try {
            socket?.stop()
        } catch (e: Exception) {
            // ignore
        }
        try {
            poller?.stop()
        } catch (e: Exception) {
            // ignore
        }
        socket = null
        Notifier.stopAlarm()
        handler.removeCallbacksAndMessages(null)
        // 深度流已在方法开头停过（要先停再落盘幽灵表），这里不再重复
        TickerBus.postState(false, "服务已关闭")
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉后尽量保持运行
        try {
            if (Store.config.autoStart && Store.rules.any { it.enabled }) {
                val restart = Intent(applicationContext, MonitorService::class.java)
                    .setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(restart)
                }
            }
        } catch (e: Exception) {
            // Android 12+ 的后台启动限制：应用已被划到后台时 startForegroundService 会抛
            // ForegroundServiceStartNotAllowedException（部分 ROM 抛 SecurityException）。
            // 旧实现只有一行 Log.w，结果是「划掉任务后监控静默停止」：不报警、不响铃、
            // 用户还以为在监控。这里必须把完整异常写进日志，并主动推一条可见的通知。
            Log.e(TAG, "划掉任务后自启前台服务被系统拒绝，监控已停止", e)
            notifyAutoStartBlocked(e)
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * 划掉任务后自启失败的一次性提示。
     *
     * 只解决「失败要可见」：告诉用户为什么停了、点哪儿恢复，不改变自启策略本身。
     * 用 [Notifier.CH_ALERT]（IMPORTANCE_HIGH）而不是常驻服务的 CH_SERVICE（IMPORTANCE_MIN）——
     * 后者不会弹横幅，用户根本不会发现监控已经没了。
     *
     * 没有复用 `Notifier.fireStatus`：那条受 `enableLocal` 开关门控，用户关掉本地通知时
     * 这条「服务已停止」也会一起消失，而这正是最需要被看见的一条。此处就地构一条，
     * 渠道复用既有常量，不新增渠道。
     */
    private fun notifyAutoStartBlocked(cause: Throwable?) {
        try {
            val ctx = applicationContext
            val i = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val pi = PendingIntent.getActivity(ctx, REQ_AUTOSTART_BLOCKED, i, flags)
            val reason = cause?.javaClass?.simpleName ?: "系统限制"
            val text = "划掉任务后系统禁止后台自启，监控已停止，点这里恢复"
            val n = NotificationCompat.Builder(ctx, Notifier.CH_ALERT)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("监控已停止")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n原因：$reason"))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(ID_AUTOSTART_BLOCKED, n)
            Log.i(TAG, "已推送「监控已停止」提示，点击可回到 MainActivity 恢复")
        } catch (e: Exception) {
            // 通知失败不能再抛出：这里已经在 onTaskRemoved 的异常兜底路径上
            Log.w(TAG, "notify auto-start blocked failed", e)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

