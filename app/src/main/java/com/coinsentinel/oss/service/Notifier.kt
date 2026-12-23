package com.coinsentinel.oss.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.AppConfig
import com.coinsentinel.oss.data.BinanceJumpType
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.Severity
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.engine.AlertContext
import com.coinsentinel.oss.engine.JumpTest
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object Notifier {

    private const val TAG = "Notifier"

    const val CH_SERVICE = "svc_channel"
    const val CH_ALERT = "alert_channel"
    /** 闹钟级通道：全屏弹出、常驻、只能手动停止 */
    const val CH_ALARM = "alarm_channel"

    const val ID_SERVICE = 1001

    /** 心跳通知的固定 ID：与告警槽位分开，别让「运行正常」顶掉真实告警 */
    const val ID_HEARTBEAT = 2100

    /** 断连告警的固定 ID：断连是一种持续状态，覆盖式更新比新增更符合语义 */
    const val ID_DISCONNECT = 2101

    /** 「试一次报警」的固定 ID：不参与告警槽位轮转，避免顶掉正在显示的真实告警 */
    const val ID_TEST_ALARM = 2102

    /**
     * 告警通知的槽位号。
     *
     * 原来固定用 1500 一个 ID，`nm.notify` 同 ID 会覆盖：几秒内接连触发两条告警时，
     * 通知栏只剩最后一条。现在在 [AlertSlot] 的 4 个槽位间轮转，最近 4 条同时可见，
     * 点任意一条的「停止响铃」会一次性清空全部槽位。
     */
    private var alarmSlot = AlertSlot.BASE

    @Synchronized
    private fun nextAlarmId(): Int {
        alarmSlot = AlertSlot.next(alarmSlot)
        return alarmSlot
    }

    private var player: MediaPlayer? = null

    /**
     * 铃声世代号：每次停声都递增。
     *
     * 用途：playAlarm 的 prepare 阶段是慢操作且不持锁，
     * 这期间用户可能点了「停止响铃」。prepare 前记下当前值，
     * 提交时不一致就丢弃这次播放——
     * 否则会出现「用户已经停了，铃声又响起来」这种最恶劣的情况。
     */
    @Volatile
    private var alarmEpoch = 0L

    /**
     * 一次铃声准备正在进行中。
     *
     * prepare 在单线程队列里要 100–500ms，期间 player 仍是 null、
     * `isPlayerPlaying()` 恒 false——告警密集时（多币种同一秒触发）每次
     * playAlarm 都会再排一个 prepare 任务，最坏情况队列里积压七八个
     * MediaPlayer 的构造与探测，首声被拖慢好几秒。已在准备中就不再重复排队；
     * 准备完成起播后铃声是循环的，后来的告警天然被覆盖。
     */
    @Volatile
    private var preparing = false
    /** 静默通知（心跳等）的轮转 ID：只占 6 个槽位，避免通知栏越积越多。
     *
     * 必须用原子分配器：showRaw 会从 OkHttp 行情线程和主线程并发进入，
     * 普通 Int 的读-改-写会算出重复 ID，而 nm.notify 同 ID 是覆盖——
     * 同一波行情里两条告警会平白丢一条（历史里有，通知栏看不到）。 */
    private val alertSeq = AlertIdSeq(2000, 6)

    /**
     * 大单**响铃**通知的独立槽位（2700–2703）。
     *
     * 大单和规则告警都是「闹钟级」通知，但原来共用 AlertSlot 的 1500–1503 四个
     * 槽位：大单连着响三堵墙就把规则告警挤出去了。用户自己设的规则优先级显然更高，
     * 不能和一堵盘的挂单抢同一排通知。
     * 2700 段与普通大单通知（2200–2699，按币种覆盖）不冲突。
     */
    private val wallAlarmSeq = AlertIdSeq(2700, 4)

    /** 响铃上限、推送重试等定时任务都挂在这里（主线程 Handler） */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 远程推送的聚合缓冲；本地通知不经过它，逐条发 */
    private val pendingRemote = ArrayList<AlertDigest.Item>()
    private var pendingSince = 0L

    private const val TAG_TELEGRAM = "telegram"
    private const val HTTP_TOO_MANY_REQUESTS = 429

    /**
     * 推送复用全局 HTTP 栈（连接池 / 调度器 / DNS 全部共享）。
     *
     * 这里原来是独立的 `OkHttpClient.Builder()`：既分裂了连接池，又绕过了
     * [com.coinsentinel.oss.net.DohResolver] —— 同一个域名，行情走 DoH 能解析，
     * 推送却按系统 DNS 走，污染网络下就会出现「推送开关开着、一条都收不到」。
     * 只覆盖推送需要的超时，`newBuilder()` 不会分裂连接池。
     */
    private val http: OkHttpClient = com.coinsentinel.oss.net.Http.derive {
        connectTimeout(10, TimeUnit.SECONDS)
        readTimeout(15, TimeUnit.SECONDS)
        // 推送接口没有总超时兜底时，一次卡死会长期占用调度线程
        callTimeout(20, TimeUnit.SECONDS)
    }

    fun initChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val svc = NotificationChannel(CH_SERVICE, "后台监控", NotificationManager.IMPORTANCE_MIN).apply {
            description = "保持行情监控运行的低优先级通知"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(svc)

        val alert = NotificationChannel(CH_ALERT, "价格警报", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "触发价格条件时的即时提醒"
            setShowBadge(true)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(alert)

        // 声音由 MediaPlayer 用 USAGE_ALARM 播放，通道本身静音，避免双份响铃
        val alarm = NotificationChannel(CH_ALARM, "闹钟级警报", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "触发规则时持续响铃并全屏弹出，需要手动停止"
            setShowBadge(true)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setBypassDnd(true)
        }
        nm.createNotificationChannel(alarm)
    }

    /**
     * 点击通知后的跳转。
     *
     * 带 [ruleId] 时直接定位到那条规则：用户收到「BTC 价格向上突破」的通知，
     * 点进去最想看的就是这条规则的阈值是不是设错了，
     * 而不是先落到首页再自己翻规则列表。
     *
     * requestCode 按 ruleId 分开，否则不同规则的 PendingIntent 会互相覆盖
     * （FLAG_UPDATE_CURRENT 会用新 Intent 覆盖旧的）。
     */
    private fun contentIntent(ctx: Context, ruleId: String? = null): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!ruleId.isNullOrEmpty()) {
                putExtra(MainActivity.EXTRA_RULE_ID, ruleId)
            }
        }
        val req = if (ruleId.isNullOrEmpty()) 0 else ruleId.hashCode()
        return PendingIntent.getActivity(ctx, req, i, piFlags())
    }

    /** 币安 App 的包名（Google Play / 官网 APK 都是这个；见 AndroidManifest 的 <queries>） */
    private const val BINANCE_PKG = "com.binance.dev"

    /**
     * 2026-12-16 v2.11.3：用户要求「能打开币安 App 就行」。
     *
     * 之前用 ACTION_VIEW 打开 https://www.binance.com/... 只是把链接交给系统，
     * 币安 App 没有把该域名注册成 App Link 时会被浏览器接走。
     * 现在直接按包名拉起币安 App 首页（不依赖 App Links）：
     *   1) getLaunchIntentForPackage("com.binance.dev")；
     *   2) Android 13+ 的包可见性可能让第 1 步拿不到显式 Activity，再用隐式
     *      MAIN/LAUNCHER + setPackage 兜底；
     *   3) 都拿不到 = 手机没装币安（或系统完全看不到）→ null，调用方退回浏览器 URL。
     */
    internal fun binanceAppIntent(ctx: Context): Intent? {
        val pm = ctx.packageManager
        val launch = try {
            pm.getLaunchIntentForPackage(BINANCE_PKG)
        } catch (e: Exception) {
            null
        }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return launch
        }
        val implicit = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(BINANCE_PKG)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return try {
            if (implicit.resolveActivity(pm) != null) implicit else null
        } catch (e: Exception) {
            null
        }
    }

    /** 从 Activity 里直接打开币安 App（AlarmActivity 用）；没装/失败返回 false，调用方退回浏览器 */
    internal fun openBinanceApp(ctx: Context): Boolean {
        val i = binanceAppIntent(ctx) ?: return false
        return try {
            ctx.startActivity(i)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 2026-12-16 用户要求：看到屏幕顶部弹出的报警通知，直接点它 → 打开币安。
     *
     * 旧版本用 ACTION_VIEW 的币安官网 URL（靠 App Links 交给币安 App）实测进了浏览器/币哨；
     * v2.11.3 起优先按包名拉起币安 App 首页，没装币安才退回浏览器 URL。
     * 全屏 Intent 不走这里：闹钟级仍由 AlarmActivity 显示，只有「点通知本体」进币安。
     */
    internal fun binanceUrl(symbol: String?): String {
        val sym = symbol?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        return if (sym != null) {
            "https://www.binance.com/zh-CN/futures/$sym"
        } else {
            "https://www.binance.com/zh-CN/futures"
        }
    }

    private fun binancePendingIntent(ctx: Context, symbol: String?): PendingIntent {
        // 2026-12-16 v2.11.3：优先按包名直接拉起币安 App 首页；没装币安才退回浏览器 URL。
        val app = binanceAppIntent(ctx)
        val i = if (app != null) {
            app
        } else {
            val url = binanceUrl(symbol)
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        // 拉起 App 的 Intent 对所有币种相同（同一个 Launcher Activity），用一个固定 requestCode；
        // 浏览器兜底 URL 随币种/有无 symbol 不同，沿用原算法区分。
        val req = if (app != null) 0x42540001
        else (0x42540000 or ((symbol?.trim()?.uppercase()?.hashCode() ?: 0) and 0xffff))
        return PendingIntent.getActivity(ctx, req, i, piFlags())
    }

    /** 总开关开 + 该报警类型被用户勾选，才把通知的 contentIntent 换成币安 */
    private fun jumpAllowed(cfg: AppConfig, key: String?): Boolean {
        if (!cfg.binanceJump || key.isNullOrEmpty()) return false
        return BinanceJumpType.keys(cfg.binanceJumpTypes).contains(key)
    }

    /** 非负 requestCode；0 留给没有 key 的通知，避免与 [buildAlarmNotification] 的默认 9201 语义混淆 */
    private fun requestCodeOf(key: String): Int {
        val c = key.hashCode() and 0x7fffffff
        return if (c == 0) 1 else c
    }

    private fun piFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    } else {
        PendingIntent.FLAG_UPDATE_CURRENT
    }

    /**
     * 「停止响铃」动作。
     *
     * requestCode 固定 9101：槽位轮转出来的 4 条告警通知共用同一个 PendingIntent，
     * 点任意一条都停掉全部——这正是用户想要的语义，不必按位置区分。
     */
    private fun stopPendingIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, MonitorService::class.java).apply {
            action = MonitorService.ACTION_STOP_ALARM
        }
        return PendingIntent.getService(ctx, 9101, i, piFlags())
    }

    /** 「静音 1 小时」：关掉的是接下来这一小时的打扰，不是当前这一条 */
    private fun mutePendingIntent(ctx: Context): PendingIntent {
        val i = Intent(ctx, MonitorService::class.java).apply {
            action = MonitorService.ACTION_MUTE_1H
        }
        return PendingIntent.getService(ctx, 9102, i, piFlags())
    }

    fun serviceNotification(ctx: Context, title: String, text: String, ringStop: Boolean = false): Notification {
        val b = NotificationCompat.Builder(ctx, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent(ctx))
        // 响铃期间的兜底停止入口：告警通知可能被系统折叠、被用户划走、
        // 或被「全屏页」挡住看不见，而这条常驻通知是**一定在**的。
        // 只在响铃期间挂按钮：平时挂着会让人以为点了能停什么。
        if (ringStop) {
            b.addAction(android.R.drawable.ic_lock_silent_mode_off, "停止响铃", stopPendingIntent(ctx))
        }
        return b.build()
    }

    fun updateServiceNotification(ctx: Context, title: String, text: String, ringStop: Boolean = false) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(ID_SERVICE, serviceNotification(ctx, title, text, ringStop))
        } catch (e: Exception) {
            Log.w(TAG, "update svc notification failed", e)
        }
    }

    fun fire(
        ctx: Context,
        rule: AlertRule,
        t: Ticker,
        cfg: AppConfig,
        snap: AlertContext.Snapshot? = null
    ) {
        val title = "${t.symbol} ${rule.type.label}"
        deliver(ctx, title, ruleBody(rule, t, snap), cfg, rule.severity, rule.id, t.symbol, t.price,
            jumpType = BinanceJumpType.fromRuleType(rule.type))
        // 灯带联动：按规则方向选色（涨绿跌红）。异步且失败静默，不影响报警本身
    }

    /**
     * 单条规则通知的正文。
     *
     * 抽成公开函数是因为**历史里要存同一份**：原来历史只存了标题，
     * 用户翻回告警详情时看不到「24h 涨跌 / 5 分钟动量 / 量能 / 持仓变化」这些
     * 判断依据。两处各写一遍必然漂移，所以共用这一个。
     */
    fun ruleBody(rule: AlertRule, t: Ticker, snap: AlertContext.Snapshot?): String =
        withContext(
            "${rule.describe()}\n现价 ${Fmt.price(t.price)}  ·  24h ${Fmt.pct(t.changePercent)}",
            snap
        )

    /**
     * 多条规则同一轮命中时合并成一条，避免同一币种刷屏。
     *
     * 打扰级别取这一批里**最吵**的那条：只要其中有一条要求响铃，就应该响，
     * 否则用户会觉得"我明明把它设成响铃了却没听见"。
     */
    fun fireMerged(
        ctx: Context,
        rules: List<AlertRule>,
        t: Ticker,
        cfg: AppConfig,
        snap: AlertContext.Snapshot? = null
    ) {
        if (rules.isEmpty()) return
        if (rules.size == 1) {
            fire(ctx, rules[0], t, cfg, snap)
            return
        }

        val title = "${t.symbol} 触发 ${rules.size} 条规则"
        val base = rules.joinToString("\n") { "· ${it.type.label}：${it.describe()}" } +
            "\n现价 ${Fmt.price(t.price)}  ·  24h ${Fmt.pct(t.changePercent)}"
        val sev = rules.minByOrNull { it.severity.ordinal }?.severity ?: Severity.RING
        // 多条规则合并时没有单一对应的规则，ruleId 传空：
        // 用户点进来落到告警页即可，具体是哪几条由列表自己显示
        // 合并告警没有 ruleId；不传 requestKey 的话两条合并通知会共用 9201，
        // FLAG_UPDATE_CURRENT 让后一条覆盖前一条的全屏 Intent（v1.82/v1.93 同类 bug）。
        deliver(
            ctx, title, withContext(base, snap), cfg, sev,
            symbol = t.symbol, price = t.price,
            requestKey = "merged:" + t.symbol + ":" + System.currentTimeMillis(),
            jumpType = rules.map { BinanceJumpType.fromRuleType(it.type) }
                .firstOrNull { jumpAllowed(cfg, it) }
        )
        // 合并告警取多数规则的方向，避免一条上涨规则被一条下跌规则带偏
        val upCount = rules.count { it.dir >= 0 }
    }

    /** 把「够不够格动手」的那几项读数接在正文后面 */
    private fun withContext(base: String, snap: AlertContext.Snapshot?): String {
        val line = snap?.let { AlertContext.line(it) }.orEmpty()
        return if (line.isEmpty()) base else base + "\n" + line
    }

    /**
     * 统一投递。三种打扰强度必须真的落在**通知形态**上，不能只控制声音：
     *
     *  - RING   → 闹钟级通知（常驻 + 全屏 + 锁屏可见）+ 响铃震动
     *  - NOTIFY → 普通通知（可划走、无全屏）+ 不响
     *  - SILENT → 不弹本地通知，只记历史 + 远程推送
     *
     * 夜间静音期把 RING 降级成 NOTIFY——只压声音、全屏照样半夜亮屏，等于没静音。
     */
    private fun deliver(
        ctx: Context,
        title: String,
        body: String,
        cfg: AppConfig,
        sev: Severity,
        ruleId: String? = null,
        symbol: String? = null,
        price: Double = 0.0,
        /** 无 ruleId 的通知（如多条规则合并）也要能区分 PendingIntent，否则「点 A 开 B」 */
        requestKey: String? = null,
        /** 2026-12-16：报警类型 key；开关开且该类型已选时，点通知本体直接开币安 */
        jumpType: String? = null
    ) {
        val quiet = NightPolicy.isQuiet(System.currentTimeMillis(), cfg)

        // 波动/尾险指标已下线，跳变降级不再计算，按普通告警处理
        val jump: JumpTest.Result? = null
        val jumpNote = JumpTest.note(jump)
        val downgraded = JumpTest.grade(jump) == JumpTest.Grade.JUMP
        val text = if (jumpNote.isEmpty()) body else body + "\n" + jumpNote

        // 能不能"真的吵人"：级别是 RING、没在夜间静音、没关通知、不在手动静音期、也不是一次性冲击
        val canAlarm = sev == Severity.RING && !quiet && cfg.enableLocal && !isMuted() && !downgraded

        if (cfg.enableLocal && sev != Severity.SILENT) {
            showRaw(ctx, title, text, alarm = canAlarm, ruleId = ruleId, requestKey = requestKey,
                jumpType = jumpType, jumpSymbol = symbol)
        }

        if (!canAlarm) {
            enqueueRemote(title, text)
            return
        }

        if (cfg.sound) playAlarm(ctx)
        if (cfg.vibrate) vibrate(ctx)
        // 震动/响铃一旦启动就必须有上限兜底：playAlarm 被静音或权限挡住时会提前返回，
        // 计时器不能只挂在它里面，否则无限震动的波形没有任何东西会停。
        // 这里无条件排（不再复判开关）：读一次 [AlarmPolicy] 的口径就够，
        // 少一处判断就少一处「两边不一致」的机会。
        armRingTimeout()

        enqueueRemote(title, text)
    }


    /**
     * 大额挂单报警：标题正文已由调用方组装好。
     *
     * silent = true 时只更新本地通知（同一个 ID 覆盖），不响铃、不震动、不推远程渠道：
     * 同一币种 60 秒内的后续大单会走这条路——既不会把前面那笔的信息冲掉，
     * 也不会因为一串挂单把手机震成马达。
     */
    fun fireWall(
        ctx: Context,
        title: String,
        body: String,
        cfg: AppConfig,
        silent: Boolean = false,
        key: String = "",
        /** 跳转币安的类型 key：大额挂单 wall / 成交大单 bigtrade / 持仓量异动 oi */
        jumpType: String? = "wall",
        /**
         * 跳转币安时用于拼兜底 URL 的币种（v2.12.0）。
         * 为空时沿用旧解析（`oi:` 前缀 / `-filled` 后缀）；成交大单的 key 带 `bt:` 前缀，
         * 不能直接当币种用，所以由调用方显式传入。
         */
        jumpSymbol: String? = null
    ) {
        // 大单/持仓量这类不是用户显式设的规则，但没有理由半夜吵人；
        // 关掉弹出通知、或处于手动静音期时同样不打扰
        val quiet = NightPolicy.isQuiet(System.currentTimeMillis(), cfg)
        val canAlarm = !quiet && cfg.enableLocal && !isMuted()

        // 闹钟通道必须保留自增 ID：那条通知带「停止响铃」按钮，用固定 ID 覆盖掉
        // 就等于把用户唯一的停止入口弄没了（静音期/无通知权限时连全屏页都没有）。
        // 只有普通通知才按币种固定 ID，保证同币种的更新是覆盖而不是新建。
        val alarm = canAlarm && !silent
        if (cfg.enableLocal) {
            showRaw(
                ctx, title, body,
                alarm = alarm,
                // 响铃走大单专属槽位，不和规则告警的 1500 段抢；静默更新按币种覆盖
                id = if (alarm) wallAlarmSeq.next() else wallNotifyId(key),
                // 大单的全屏 Intent 必须按「这一堵墙」分开。
                // 共用 requestCode 9201 时，FLAG_UPDATE_CURRENT 会用新 extras 覆盖旧的：
                // 三条墙同时响，点哪条都弹出最后一堵的内容。这和 v1.82 修的规则那条
                // 是同一个 bug，当时只给规则加了 ruleId.hashCode()，大单这条路径漏了。
                requestKey = "wall:" + key.ifEmpty { title },
                // 静默更新是"同一堵墙的后续批次"，覆盖同一条通知时不该再弹一次 heads-up
                onlyAlertOnce = silent,
                jumpType = jumpType,
                jumpSymbol = jumpSymbol
                    ?: key.substringAfter("oi:", key).removeSuffix("-filled").ifEmpty { null }
            )
        }
        if (silent) {
            // 静默更新：只刷新本地那条通知，**不再重复远程推送**。
            //
            // 原来是「本地静默、远程照发」，本意是别让 60 秒窗口内的后续大单在
            // Telegram 上丢掉。但实际频率是 WALL_UPDATE_MS（8 秒）一次 × 每个币种 —
            // 真机实测 84 秒里推了 12 条，用户看到的就是「大单一直在报」。
            // 同一币种在这个 60 秒窗口里已经推过第一次了，后面每 8 秒再推一次
            // 不是信息，是噪音。真正更大的墙会在窗口结束后正常响铃推送。
            return
        }
        if (!canAlarm) {
            // 静音期 / 通知被关：本地不打扰，但远程必须照发 ——
            // 靠 Telegram / PushPlus 看盘的用户只有这条路。
            enqueueRemote(title, body)
            return
        }

        if (cfg.sound) playAlarm(ctx)
        if (cfg.vibrate) vibrate(ctx)
        // 同上：上限口径只有 AlarmPolicy 一处，调用点不再自己判断
        armRingTimeout()

        enqueueRemote(title, body)
    }

    /**
     * 大单通知的固定 ID。
     *
     * 2200–2699 这一段专供大单：与规则告警的 2000–2005 分开，两者不会互相覆盖；
     * 同一币种（key）永远落回同一个 ID，于是"60 秒内的后续大单只更新通知"
     * 才真的成立。key 为空（老调用点）时返回 null，退回原来的自增 ID。
     */
    private fun wallNotifyId(key: String): Int? {
        if (key.isEmpty()) return null
        return 2200 + ((key.hashCode() and 0x7fffffff) % 500)
    }

    /**
     * 静默推送（心跳/系统提示用）：本地通知 + 远程渠道，但不响铃、不震动。
     *
     * 用固定 ID [ID_HEARTBEAT]：心跳走的是告警的轮转槽位（2000–2005）时，
     * 每次心跳都会顶掉一条真实告警——用户回头找「刚才那条警报」已经不在了。
     */
    fun fireQuiet(ctx: Context, title: String, body: String, cfg: AppConfig) {
        // 覆盖同 ID 时不重复 alert：心跳是状态同步，不是新事件
        if (cfg.enableLocal) showRaw(ctx, title, body, alarm = false, id = ID_HEARTBEAT, onlyAlertOnce = true)
        enqueueRemote(title, body)
    }

    /**
     * 「试一次报警」：走和真实告警完全相同的链路（通知 + 响铃 + 震动 + 全屏浮层）。
     *
     * 存在的理由：真实行情什么时候触发不可控，而用户需要立刻确认「锁屏浮层能不能弹」。
     * 有了它，权限没配对时当场就能发现，不用等到半夜漏掉一次真的报警。
     *
     * 静音期也照响——用户主动点这一下，就是现在想听；但**不能**因此把用户的
     * "暂停 8 小时"永久清掉（旧实现直接 unmute()，点一次测试等于取消了手动暂停）。
     * 这里用 playAlarm(force = true) 绕过静音判断，静音状态本身原样保留。
     *
     * @return 触发时刻，交给调用方在几秒后回查 [wasAlarmShownAfter]
     */
    fun fireTestAlarm(ctx: Context): Long {
        val ts = System.currentTimeMillis()
        showRaw(
            ctx,
            "测试警报 · 全屏提醒",
            "看到这一页盖在锁屏上，说明系统允许币哨浮在最上层。\n点下方「停止响铃」即可结束。",
            alarm = true,
            // 固定 ID：否则会落进 1500-1503 的轮转槽，把正在显示的真实告警顶掉
            id = ID_TEST_ALARM,
            // 2026-12-16 v2.11.1：用户点「试一次报警」后，若跳转开关开着，点通知也直接去币安
            // （此前测试警报没有 jumpType，点它仍打开 AlarmActivity，被误认为跳转没生效）
            forceJump = Store.config.binanceJump
        )
        playAlarm(ctx, force = true)
        vibrate(ctx)
        // 无条件排上限：上面两行不看开关就会真的响/震（测试链路走 force），
        // 若这里还按 sound || vibrate 判断，声音震动全关时就是「无限震动没人停」
        armRingTimeout()
        return ts
    }

    /**
     * 持续状态类告警（当前只有断连）：本地通知用固定 ID 覆盖式更新 + 远程推送。
     * 与 [fireQuiet] 的区别：这条走的是告警通道，标题按告警对待。
     */
    fun fireStatus(ctx: Context, id: Int, title: String, body: String, cfg: AppConfig) {
        // 断连是持续状态，同 ID 覆盖式更新，不该每次都弹一遍
        if (cfg.enableLocal) showRaw(ctx, title, body, alarm = false, id = id, onlyAlertOnce = true)
        enqueueRemote(title, body)
    }

    /** 状态恢复（如断连恢复）后撤掉对应通知：留着只会让人以为还断着 */
    fun cancelStatus(ctx: Context, id: Int) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(id)
        } catch (e: Exception) {
            Log.w(TAG, "cancel status failed", e)
        }
    }

    private fun showRaw(
        ctx: Context,
        title: String,
        body: String,
        alarm: Boolean,
        id: Int? = null,
        ruleId: String? = null,
        /** 只用于区分 PendingIntent 的 requestCode，不参与跳转（见 fireWall） */
        requestKey: String? = null,
        /**
         * 覆盖同一条通知时不要再次 alert（heads-up + 提示音）。
         *
         * 心跳、断连状态、大单静默更新都是"同 ID 反复覆盖"，通道又是 IMPORTANCE_HIGH，
         * 不加这个的话每次覆盖都会重新弹窗 —— 与"避免通知栏一直闪"的注释正好相反。
         * 真正的新告警传 false，保证该响的时候照常响。
         */
        onlyAlertOnce: Boolean = false,
        /** 2026-12-16：非空时按「开关 + 类型筛选」把点击通知改为跳币安 */
        jumpType: String? = null,
        jumpSymbol: String? = null,
        /** 测试警报没有类型：只要总开关开着就跳（用于让用户现场验证） */
        forceJump: Boolean = false
    ) {
        try {
            rememberContext(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!ruleId.isNullOrEmpty()) {
                Log.i(TAG, "notify with ruleId=$ruleId")
            }
            // 2026-12-16：开关开 且 该报警类型已勾选 → 点击通知本体直接打开币安
            val jumpPi = if (forceJump || (jumpType != null && jumpAllowed(Store.config, jumpType))) {
                binancePendingIntent(ctx, jumpSymbol)
            } else null
            if (alarm) {
                nm.notify(id ?: nextAlarmId(), buildAlarmNotification(ctx, title, body, ruleId, requestKey, jumpPi, jumpSymbol))
            } else {
                // id 显式给出时用它（大单通知按币种覆盖）；否则沿用它原来的自增序号
                val nid = id ?: alertSeq.next()
                nm.notify(nid, buildAlertNotification(ctx, title, body, ruleId, onlyAlertOnce, jumpPi))
            }
        } catch (e: Exception) {
            Log.w(TAG, "show raw failed", e)
        }
    }

    /**
     * 闹钟式警报通知：常驻、不可滑动清除、带全屏 Intent（锁屏直接亮屏弹出）。
     *
     * 停止入口有三个，全都不需要进 App：
     *   1. 通知上的「停止响铃」按钮（本条 + 轮转的其它槽位）
     *   2. 通知上的「静音 1 小时」按钮（连后面一小时的都关掉）
     *   3. 响铃期间，常驻的监控通知上也会挂一个「停止响铃」
     */
    private fun buildAlarmNotification(
        ctx: Context,
        title: String,
        body: String,
        ruleId: String? = null,
        requestKey: String? = null,
        jumpPi: PendingIntent? = null,
        jumpSymbol: String? = null
    ): android.app.Notification {
        val stopPi = stopPendingIntent(ctx)
        val mutePi = mutePendingIntent(ctx)

        // requestCode 决定两条通知是否会被系统当成同一条。
        // 规则的 requestCode 按 ruleId 分开；大单没有 ruleId，但也不能全都挤在 9201，
        // 否则「点 A 打开 B」。requestKey 就是为大单这类「无规则、但要分开」的通知准备的。
        // hashCode 可能为负；取低 31 位得到非负 requestCode。
        // 不再对 1_000_000 取模：取模会把碰撞概率从 1/2^31 放大到 1/10^6，
        // 而碰撞的后果是「点 A 打开 B」——极难复现，却会直接影响停警报。
        val code = when {
            !requestKey.isNullOrEmpty() -> requestCodeOf(requestKey)
            !ruleId.isNullOrEmpty() -> requestCodeOf(ruleId)
            else -> 9201
        }
        // 全屏页（闹钟级在锁屏/亮屏被系统放行时出现）的主按钮也跟随跳转：
        // 命中币安跳转时，AlarmActivity 的「进入币哨查看详情」改为「打开币安查看行情」并打开同一 URL。
        val alarmJumpUrl = if (jumpPi != null) binanceUrl(jumpSymbol) else null
        val fullPi = PendingIntent.getActivity(
            ctx,
            code,
            com.coinsentinel.oss.ui.AlarmActivity.intent(ctx, title, body, ruleId, alarmJumpUrl),
            piFlags()
        )

        return NotificationCompat.Builder(ctx, CH_ALARM)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            // 必须是 false：同 ID 的通知再次 notify 时，系统会跳过 fullScreenIntent，
            // 表现为「前几条都浮出来了，某一条只剩个通知」。槽位只有 4 个，
            // 一轮行情里回到同一个槽位并不罕见。声音由 MediaPlayer 控制，
            // 重放 fullScreenIntent 不会把铃声叠起来。
            .setOnlyAlertOnce(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setColor(0xFFF0B90B.toInt())
            .setContentIntent(jumpPi ?: fullPi)
            .setFullScreenIntent(fullPi, true)
            .addAction(android.R.drawable.ic_lock_silent_mode_off, "停止响铃", stopPi)
            .addAction(android.R.drawable.ic_lock_silent_mode, "静音 1 小时", mutePi)
            .setDeleteIntent(stopPi)
            .build()
    }

    /**
     * 统一构建告警通知，带「停止响铃」+「静音 1 小时」。
     * 用于不需要闹钟级打扰的场景（心跳/断连/大单的静默更新）。
     */
    private fun buildAlertNotification(
        ctx: Context,
        title: String,
        body: String,
        ruleId: String? = null,
        onlyAlertOnce: Boolean = false,
        jumpPi: PendingIntent? = null
    ): android.app.Notification {
        val stopPi = stopPendingIntent(ctx)
        val mutePi = mutePendingIntent(ctx)
        return NotificationCompat.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setColor(0xFFF0B90B.toInt())
            .setContentIntent(jumpPi ?: contentIntent(ctx, ruleId))
            .setOnlyAlertOnce(onlyAlertOnce)
            .addAction(android.R.drawable.ic_lock_silent_mode_off, "停止响铃", stopPi)
            .addAction(android.R.drawable.ic_lock_silent_mode, "静音 1 小时", mutePi)
            // 这里**不能**挂 setDeleteIntent：这条通道同时承载心跳、断连状态、大单静默更新，
            // 而 deleteIntent 指向 ACTION_STOP_ALARM → muteAndStop()。挂上的后果是
            // "随手划掉一条心跳通知 = 静音 5 分钟 + 撤掉正在响的警报"，用户毫不知情。
            // 停止入口只在闹钟级通知上（buildAlarmNotification）和常驻通知的按钮里。
            .build()
    }

    /** 用户主动停止后进入静音期，期间只发通知不响铃 */
    @Volatile
    private var muteUntil = 0L

    /**
     * 当前这段静音是不是「停止响铃」的副作用。
     *
     * 只用来区分来源：副作用可以被下一次停止清掉（用户选了「永不暂停」就该立刻生效），
     * 而用户手动选的暂停时长绝不能被一次停声顺手清掉。
     */
    @Volatile
    private var muteFromStop = false

    /** 响铃期间持有 partial wakelock，保证熄屏后还能持续响 */
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    /** 正在循环震动的马达，停止时要主动 cancel */
    private var vibrator: Vibrator? = null

    fun isMuted(): Boolean = System.currentTimeMillis() < muteUntil


    /** 最近一次浮层（AlarmActivity）真正出现在屏幕上的时刻 */
    @Volatile
    private var lastAlarmShownAt = 0L

    /**
     * 由 [com.coinsentinel.oss.ui.AlarmActivity] 启动时调用。
     *
     * 这是「系统到底放没放行全屏 Intent」唯一的实证：通知发出去不代表浮层会弹，
     * Android 14 之后未授权时系统只是静默降级成普通通知。
     */
    fun markAlarmShown() {
        lastAlarmShownAt = System.currentTimeMillis()
    }

    /** 在 [since] 之后浮层有没有出现过——没出现就是被系统拦了 */
    fun wasAlarmShownAfter(since: Long): Boolean = lastAlarmShownAt >= since

    fun muteMinutesLeft(): Int {
        val left = muteUntil - System.currentTimeMillis()
        return if (left <= 0) 0 else ((left + 59_999L) / 60_000L).toInt()
    }

    /**
     * 用户点「停止响铃」：停声，并按设置进入一段自动暂停。
     *
     * 暂停时长可配（[AlarmPolicy.STOP_PAUSE_OPTIONS]），默认 5 分钟。
     * 设成 0 就是**永不暂停**——只停当前这一声，下一条信号立刻照响。
     * 盯盘时被「停一条、静默五分钟」吃掉后续信号是最亏的事，所以要能彻底关掉。
     *
     * 取 `max(现有截止时刻, 本次截止)`：用户手动暂停了 8 小时之后又点了停止响铃，
     * 不能被他这一下缩成 5 分钟——暂停只该加长，不该被副作用改短。
     */
    @Synchronized
    fun muteAndStop() {
        val min = Store.config.stopPauseMin
        if (min <= 0) {
            // 永不暂停：只清掉上一次「停止」留下的尾巴。手动暂停不动——
            // 用户明确选了 8 小时，不该因为点了一下停止就恢复响铃
            clearStopPauseLocked()
        } else {
            val until = System.currentTimeMillis() + min * 60_000L
            if (until > muteUntil) {
                muteUntil = until
                muteFromStop = true
            }
        }
        stopAlarm()
    }

    /** 停止后的自动暂停时长（分钟），给 toast/日志用；0 = 永不暂停 */
    fun stopPauseMinutes(): Int = Store.config.stopPauseMin.coerceAtLeast(0)

    /**
     * 立刻清掉「停止响铃」留下的自动暂停。
     *
     * 用户在告警页把档位改成「永不暂停」时调用：他要的是**马上**不再被静音，
     * 而不是等下一次点停止。手动暂停（`muteFromStop=false`）一律不动——
     * 那是用户明确选的时长，不能因为改了个设置就被顺手取消。
     *
     * @return 是否真的清掉了一段自动暂停
     */
    @Synchronized
    fun clearStopPause(): Boolean {
        val had = muteFromStop && muteUntil > System.currentTimeMillis()
        clearStopPauseLocked()
        return had
    }

    /** 调用方必须已持有对象锁（或本身是 @Synchronized 函数） */
    private fun clearStopPauseLocked() {
        if (muteFromStop) {
            muteUntil = 0L
            muteFromStop = false
        }
    }

    /** 当前这段暂停是不是「停止响铃」的副作用（用于界面区分文案） */
    fun isMutedFromStop(): Boolean = muteFromStop && muteUntil > System.currentTimeMillis()

    /**
     * 用户主动「暂停告警」：这段时间内所有规则/大单只留通知、走远程推送，不响铃不震动。
     *
     * 与 [muteAndStop] 的区别只在时长：那个是「别响了」的即时反应（5 分钟），
     * 这个是「今晚先别吵我」的主动选择（30 分钟~8 小时）。
     * 两种情况下本地通知和远程推送都照常，不会漏掉行情——
     * 暂停的是打扰，不是监控。
     */
    @Synchronized
    fun muteForMinutes(minutes: Int) {
        val m = minutes.coerceIn(1, 24 * 60)
        muteUntil = System.currentTimeMillis() + m * 60_000L
        muteFromStop = false
        stopAlarm()
    }

    /** 取消暂停，立刻恢复响铃 */
    @Synchronized
    fun unmute() {
        muteUntil = 0L
        muteFromStop = false
    }

    /**
     * 起播铃声。
     *
     * ## 为什么不能整个函数加 @Synchronized
     *
     * `MediaPlayer.prepare()` 是**同步阻塞**的：自定义铃声是 `content://` URI，
     * 要走 MediaStore 查询，耗时 100–500ms 很常见。
     *
     * 旧实现把 prepare() 圈在 Notifier 的对象锁里，而这个锁同时被
     * `stopAlarm()` / `muteAndStop()` 拿着——后两者由**主线程**调用
     * （通知上的「停止响铃」按钮）。于是：
     *   - 用户点「停止响铃」→ 主线程阻塞在 Notifier 锁上 → 界面卡住，
     *     而这恰好是最需要「立刻停下来」的时刻；
     *   - 规则引擎和多路行情回调（OkHttp / WS 线程）也在这条链上，
     *     prepare 卡住 = 整批行情延迟。
     *
     * ## 现在的做法
     *
     * 拆成三段，**只有提交阶段持锁**：
     *   1. 检查（无锁，只读）
     *   2. prepare（无锁，慢）
     *   3. 提交（短临界区）
     *
     * 第 2 步和第 3 步之间用户可能已经点了停止。用**世代号** [alarmEpoch] 衔接：
     * 每次停声都递增它，prepare 前记下当前值，提交时不一致就丢弃这次播放——
     * 于是「用户停了之后铃声又响起来」这种最恶劣的情况不会发生。
     */
    fun playAlarm(ctx: Context, force: Boolean = false) {
        // 静音期内不响（force 只给「试一次报警」用：用户主动点了就是要现在听，
        // 但仍然不改动静音状态本身）
        if (!force && System.currentTimeMillis() < muteUntil) {
            Log.i(TAG, "静音期内，跳过响铃")
            return
        }
        // 通知不可见就不响：停止入口（通知按钮 / 通知拉起的全屏页）都不存在时，
        // 循环铃声等于「叫了人却停不下来」
        if (!AlarmPolicy.canRing(notificationsVisible(ctx))) {
            Log.w(TAG, "通知不可见（权限或通道被关），跳过响铃，只记历史")
            return
        }
        // 已经在响就不要重播。报警密集时每次都重播，听起来就是"一直响"
        if (isPlayerPlaying()) return
        // 已有一次准备在路上：它起播后循环铃声自然覆盖本次告警，
        // 再排一个只会让单线程队列多卡 100–500ms
        if (preparing) return

        // 记住此刻的世代号：prepare 期间用户若点了停止，世代号会变
        val epoch = alarmEpoch

        // ---- 慢操作：无锁、且不在主线程 ----
        //
        // prepare() 是同步阻塞（content:// 还要查 MediaStore，100–500ms）。
        // 大单链路 dispatchWall / wallFlushTask 跑在主 Handler 上，旧写法直接在
        // 主线程 prepare —— 而那恰好是"最需要立刻停下来"的时刻（用户点了停止响铃）。
        val appCtx = ctx.applicationContext
        preparing = true
        prepareExec.execute {
            val mp = try {
                preparePlayer(appCtx)
            } catch (t: Throwable) {
                null
            }
            // 复位放在主线程 post 里：与 commitPrepared 串行，避免
            // 「标志刚复位、旧任务还没提交」的窗口里又排进一个重复任务
            mainHandler.post {
                preparing = false
                if (mp == null) {
                    Log.w(TAG, "没有任何可用的铃声，本次只保留通知")
                    return@post
                }
                commitPrepared(appCtx, mp, epoch)
            }
        }
    }

    /** 单线程准备铃声：串行化 MediaPlayer 的构造/probe，避免并发抢音频焦点 */
    private val prepareExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "alarm-prepare").apply { isDaemon = true }
    }

    /** 提交一次已准备好的播放（主线程、短临界区） */
    private fun commitPrepared(ctx: Context, mp: MediaPlayer, epoch: Long) {
        synchronized(this) {
            // prepare 期间被停过：这次播放作废，绝不在用户停止后又响起来
            if (alarmEpoch != epoch) {
                Log.i(TAG, "准备铃声期间已被停止，放弃本次播放")
                releaseQuietly(mp)
                return
            }
            // 又在响了（并发触发）：丢弃这次的，准备好的播放器直接释放
            if (isPlayerPlaying()) {
                releaseQuietly(mp)
                return
            }
            // 只清理可能残留的旧播放器。
            //
            // **这里绝对不能调 stopRing()**（v2.3.27 及以前叫 stopSoundOnly，就是那样）：
            // 它做四件事——停播放器、cancel 震动、放 WakeLock、解除响铃上限计时。
            // 而这一段是「准备完成、马上起播」，此时：
            //   · 震动是 deliver/fireWall 在 playAlarm 之后刚启动的（无限波形），
            //     一 cancel 就再也不会重启 —— 用户开了「响铃 + 震动」，实际只剩铃声；
            //   · 响铃上限是 deliver 刚 arm 好的，一解除就再也没有任何东西会停声，
            //     连同 WakeLock 一起耗到用户手动停止（v2.3.27 时 WakeLock 还没有超时）。
            // 旧播放器在走到这里时必然是 null 或已停止（上面刚判过 isPlaying），
            // 所以只需要释放引用，不需要动全局的声/震/计时状态。
            player?.let { releaseQuietly(it) }
            player = null
            try {
                mp.start()
            } catch (e: Exception) {
                Log.w(TAG, "start failed", e)
                releaseQuietly(mp)
                return
            }
            player = mp
            acquireWakeLock(ctx)
            // 兜底：起播成功就必须有上限，**不再看声音/震动开关**。
            // 正常链路上这条是幂等的（deliver 已排过），但直接调 playAlarm 的路径
            // （试听外的非常规调用）也会起播——此时若不排，铃声会一直循环，
            // 只有 WakeLock 的 30s 余量在兜底，声音没人停。
            armRingTimeout()
            TickerBus.alarmPlaying = true
            TickerBus.postAlarmState()
        }
    }

    /** 播放器是否正在播放（可能已被释放，异常时按「没在播」处理） */
    private fun isPlayerPlaying(): Boolean = try {
        player?.isPlaying == true
    } catch (e: Exception) {
        false
    }

    /**
     * 逐个候选准备播放器；全部不可用时返回 null。
     *
     * 单独抽出来是为了让 [playAlarm] 的锁范围只覆盖「提交」——
     * prepare 慢，不能让它待在锁里。
     */
    private fun preparePlayer(ctx: Context): MediaPlayer? {
        try {
            rememberContext(ctx)
            for (uri in soundCandidates(Store.config.alarmSoundUri)) {
                val mp = MediaPlayer()
                try {
                    mp.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    mp.setDataSource(ctx, uri)
                    // 闹钟语义：一直循环，直到用户手动停止；但受 alarmMaxMin 兜底
                    mp.isLooping = true
                    mp.prepare()
                    return mp
                } catch (e: Exception) {
                    // 用户换过铃声后把那个音频删了、或卸载了提供它的应用时，
                    // 死守自定义 URI 的结果就是「报警彻底不响」，比铃声不好听严重得多
                    Log.w(TAG, "铃声不可用，换下一个候选：$uri", e)
                    releaseQuietly(mp)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "prepare alarm failed", e)
        }
        return null
    }

    /** 释放播放器，不抛异常 */
    private fun releaseQuietly(mp: MediaPlayer?) {
        try {
            mp?.release()
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * 铃声候选：用户自选的排第一，之后依次是系统闹钟 / 来电 / 通知铃声。
     *
     * 逐个试而不是「有自定义就只用自定义」，是为了让「自定义铃声失效」只影响音色，
     * 不影响「报警会不会响」这件事本身。
     */
    private fun soundCandidates(raw: String): List<Uri> {
        val out = ArrayList<Uri>(4)
        val custom = AlarmSound.normalize(raw)
        if (custom.isNotEmpty()) {
            try {
                out.add(Uri.parse(custom))
            } catch (e: Exception) {
                Log.w(TAG, "自定义铃声 URI 解析失败：$custom", e)
            }
        }
        for (type in intArrayOf(
            RingtoneManager.TYPE_ALARM,
            RingtoneManager.TYPE_RINGTONE,
            RingtoneManager.TYPE_NOTIFICATION
        )) {
            try {
                val u = RingtoneManager.getDefaultUri(type) ?: continue
                if (!out.contains(u)) out.add(u)
            } catch (e: Exception) {
                // ignore
            }
        }
        return out
    }

    /** 设置页显示用：当前铃声的可读名称。取不到就退回 URI 末段，不让用户看到空白 */
    fun soundTitle(ctx: Context, raw: String = Store.config.alarmSoundUri): String {
        val uri = AlarmSound.normalize(raw)
        if (uri.isEmpty()) return "系统默认"
        return try {
            val u = Uri.parse(uri)
            val title = RingtoneManager.getRingtone(ctx, u)?.getTitle(ctx)
            if (title.isNullOrBlank()) AlarmSound.fallbackLabel(uri) else title
        } catch (e: Exception) {
            Log.w(TAG, "读取铃声标题失败：$uri", e)
            AlarmSound.fallbackLabel(uri)
        }
    }

    /** 试听用的独立播放器：不能复用 [player]，否则试听会把正在响的警报打断 */
    private var previewPlayer: MediaPlayer? = null

    /**
     * 试听的收尾任务。
     *
     * 每次试听前必须 removeCallbacks 掉上一次的：连点三次试听会排三个停止任务，
     * 第一个到点就把刚起的那次掐掉，听起来像「试听坏了」。
     */
    private val previewStopTask = Runnable { stopPreview() }

    /**
     * 试听当前铃声 [ms] 毫秒。
     *
     * 只响一次不循环——试听是为了确认「这个铃声我听得见」，循环反而要用户再找地方关掉。
     */
    @Synchronized
    fun previewSound(ctx: Context, raw: String = Store.config.alarmSoundUri, ms: Long = 3_000L) {
        stopPreview()
        for (uri in soundCandidates(raw)) {
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                mp.setDataSource(ctx, uri)
                mp.isLooping = false
                mp.prepare()
                mp.start()
                previewPlayer = mp
                mainHandler.removeCallbacks(previewStopTask)
                mainHandler.postDelayed(previewStopTask, ms)
                return
            } catch (e: Exception) {
                Log.w(TAG, "试听失败，换下一个候选：$uri", e)
                try {
                    mp.release()
                } catch (e2: Exception) {
                    // ignore
                }
            }
        }
        Log.w(TAG, "试听：没有任何可用的铃声")
    }

    @Synchronized
    fun stopPreview() {
        mainHandler.removeCallbacks(previewStopTask)
        try {
            previewPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (e: Exception) {
            // ignore
        }
        previewPlayer = null
    }

    /**
     * 响铃/震动上限：到点只停声、保留通知。
     *
     * 不用 `stopAlarm()` 是因为那会连通知一起撤掉——用户醒来后就连
     * 「刚才响的是哪条」都看不到，等于用另一种方式丢了告警。
     *
     * 由 `deliver` 统一调用，而不是埋在 `playAlarm` 里：静音期或通知不可见时
     * `playAlarm` 会提前返回，若计时器只在它内部排程，震动就会无限跑下去。
     */
    private fun armRingTimeout() {
        // 幂等与「起播不能解除」两条语义都在 RingWatchdog 里，并有单测钉住：
        //   · 告警密集时不能每条都重排，否则上限被无限续期，铃声能响一整夜；
        //   · 起播（commitPrepared）不能解除它，否则上限从来不会到点。
        //
        // maxMs 由 AlarmPolicy 单点兜底（<=0 按 10 分钟），**永远 > 0**：
        // 「不限」档位在这里不存在，不会出现「不排计时器 → 声/震/锁三者一起无上限」。
        val maxMs = AlarmPolicy.maxRingMs(Store.config.alarmMaxMin)
        if (!ringGuard.arm(System.currentTimeMillis(), maxMs)) return
        mainHandler.removeCallbacks(ringTimeoutTask)
        mainHandler.postDelayed(ringTimeoutTask, maxMs)
    }

    /** 上限计时器的状态机（纯逻辑，见 RingWatchdog） */
    private val ringGuard = RingWatchdog()

    private val ringTimeoutTask = Runnable {
        Log.i(TAG, "到达响铃上限，停铃/停震/放锁并保留通知")
        // 声、震、WakeLock 必须一起停：少停一样的后果分别是
        // 「静音了但马达还在转」和「不响了但锁还攥着，熄屏也照样耗电」。
        stopRing()
        TickerBus.alarmPlaying = false
        TickerBus.postAlarmState()
    }

    /**
     * 通知是否真的显示得出来。
     *
     * App 级开关（`areNotificationsEnabled`）与通道级开关（`alarm_channel` 的 importance）
     * 都要看：只关通道时系统不会报错，`notify` 只是静默丢弃，最容易踩。
     */
    private fun notificationsVisible(ctx: Context): Boolean = try {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val appOn = androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        val channelOn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.getNotificationChannel(CH_ALARM)?.importance != NotificationManager.IMPORTANCE_NONE
        } else {
            true
        }
        appOn && channelOn
    } catch (e: Exception) {
        // 查不到就当可用：宁可多响一次，也别因为一次异常把报警吞了
        Log.w(TAG, "check notification visibility failed", e)
        true
    }

    /**
     * 响铃期间持有 partial wakelock，保证熄屏后还能持续响。
     *
     * **必须带超时**。历史上的写法是 `acquire()` 不设超时，理由是「闹钟语义＝一直响到
     * 用户手动停止」；可一旦上限 timer 因为主线程被卡、或用户选了「不限」而压根没排，
     * 这把 PARTIAL 锁就会一直攥着，熄屏后整机不睡，能把电耗干。
     *
     * 现在超时 = 响铃上限（含兜底）+ 30s 余量（[AlarmPolicy.wakeLockTimeoutMs]）：
     * 正常情况下我们的 [ringTimeoutTask] 会先到点、主动 [stopRing]；系统超时只是
     * 最后一道兜底，两者都不会让锁活过上限。
     */
    private fun acquireWakeLock(ctx: Context) {
        try {
            // 已持有就复用，不重复 acquire
            if (wakeLock?.isHeld == true) return
            // 字段非空但 isHeld=false：上一次的锁已被系统按超时自动回收，release 会抛
            // under-locked，直接丢引用即可
            wakeLock = null
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
            val wl = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "CoinSentinel:alarm"
            )
            // 不计数：重复 acquire 只算一次，[releaseWakeLock] 一次就能放干净
            wl.setReferenceCounted(false)
            // 必须传正数超时。上限见 AlarmPolicy：<=0 已由 effectiveMaxMin 兜到 10 分钟
            wl.acquire(AlarmPolicy.wakeLockTimeoutMs(Store.config.alarmMaxMin))
            wakeLock = wl
        } catch (e: Exception) {
            Log.w(TAG, "acquire wakelock failed", e)
        }
    }

    /**
     * 释放 WakeLock。
     *
     * **release 前必须判 `isHeld`**：锁带超时，到点后系统已自动放掉；
     * 这时再 `release()` 会抛 `RuntimeException: WakeLock under-locked`。
     * 引用先置空，异常路径也不会留下「锁还挂在字段上」的残局。
     */
    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        try {
            if (wl != null && wl.isHeld) wl.release()
        } catch (e: Exception) {
            Log.w(TAG, "release wakelock failed", e)
        }
    }

    @Synchronized
    fun stopAlarm() {
        // 世代号递增：正在 prepare 铃声的那次播放会因此作废，
        // 不会出现「用户已经点了停止，铃声又响起来」
        alarmEpoch++
        // 准备中标志一并复位：旧 prepare 完成后会因世代号不符被丢弃，
        // 不复位的话，停止之后来的新告警要等到那次丢弃之后才能开始准备
        preparing = false
        // 与「到点停铃」共用同一条停止链路，用户手停 / 通知按钮 / 全屏页都走这里
        stopRing()

        // 常驻通知也要一起撤掉，否则「停止响铃」后它还赖在通知栏
        try {
            val ctx = appContext
            if (ctx != null) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                // 槽位是轮转的，逐条撤；只撤最新那个会留下前面几条赖在通知栏。
                // 规则告警（1500–1503）和大单响铃（2700–2703）是两段，都要清。
                for (id in AlertSlot.all()) nm.cancel(id)
                for (id in 2700 until 2704) nm.cancel(id)
                // 「试一次报警」用的是固定 ID 2102，不在上面两段里。
                // 它是 onGoing + autoCancel=false 的闹钟级通知，不在这里撤掉就
                // 永远挂在通知栏上——用户点「停止响铃」后发现那条测试通知还在，
                // 而它的按钮已经不起作用（只会再进一次静音），只能杀进程清掉。
                nm.cancel(ID_TEST_ALARM)
            }
        } catch (e: Exception) {
            // ignore
        }

        TickerBus.alarmPlaying = false
        TickerBus.postAlarmState()
    }

    /**
     * 停掉整条响铃链路：铃声、震动、WakeLock、上限计时器，**不动通知**。
     *
     * 这是唯一的停止实现：上限到点、通知按钮「停止响铃」、全屏页停止、静音、
     * 停止「试一次报警」，全部收敛到这里。历史上停止逻辑散在多处，漏掉一样就是
     * 「铃声停了但马达还在转」「声音停了但 WakeLock 还攥着」这类功耗事故。
     *
     * 每一步都按「先判状态/先摘引用、再释放」写，重复调用安全、不重复 release。
     */
    @Synchronized
    private fun stopRing() {
        // 停声时也要撤掉定时器，否则「上限任务」会在下一轮响铃时才误触发
        mainHandler.removeCallbacks(ringTimeoutTask)
        ringGuard.disarm()

        // 先摘引用再释放：isPlaying 可能抛异常，不能让它把 release 一起跳过
        val mp = player
        player = null
        if (mp != null) {
            try {
                if (mp.isPlaying) mp.stop()
            } catch (e: Exception) {
                // ignore
            }
            releaseQuietly(mp)
        }

        // 无限波形（repeat=0）必须显式 cancel，否则马达会一直转到用户手动停
        val v = vibrator
        vibrator = null
        try {
            v?.cancel()
        } catch (e: Exception) {
            // ignore
        }

        releaseWakeLock()
    }

    /** 最近一次触发消息的上下文，用于停止时撤通知（Service 销毁后仍可用） */
    @Volatile
    private var appContext: Context? = null

    fun rememberContext(ctx: Context) {
        appContext = ctx.applicationContext
    }

    private fun vibrate(ctx: Context) {
        try {
            rememberContext(ctx)
            // 通知被关掉时不能震：没有通知就没有「停止响铃」入口（通知按钮 / 通知拉起的全屏页），
            // 循环波形只能等上限到点或用户手动开 App。playAlarm 早就这么判了，这里漏了。
            if (!AlarmPolicy.canRing(notificationsVisible(ctx))) {
                Log.w(TAG, "通知不可见（权限或通道被关），跳过震动")
                return
            }
            val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!v.hasVibrator()) return
            // 震动要拿同一把锁：stopRing 在主线程取消震动，
            // 而这里可能在 OkHttp 线程重新启动它。不同步的话，
            // 「停止响铃」之后马达又被重新拉起来，循环波形停不下来。
            synchronized(this) {
                vibrator = v
                val pattern = longArrayOf(0, 600, 250, 600, 250, 900)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // repeat=0 一直循环，随 stopRing 一起 cancel
                    v.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(pattern, 0)
                }
            }
            // 只有真的在响/在震才置位：静音期或关闭声音时，界面不该显示「正在响铃」
            TickerBus.alarmPlaying = true
            TickerBus.postAlarmState()
        } catch (e: Exception) {
            Log.w(TAG, "vibrate failed", e)
        }
    }

    // ---------------- 推送 ----------------

    fun sendTelegram(cfg: AppConfig, title: String, body: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (cfg.tgToken.isBlank() || cfg.tgChatId.isBlank()) {
            onResult?.invoke(false, "未填写 Token 或 Chat ID")
            return
        }
        val url = "https://api.telegram.org/bot${cfg.tgToken.trim()}/sendMessage"
        val form = FormBody.Builder()
            .add("chat_id", cfg.tgChatId.trim())
            // parse_mode=HTML：标题/正文必须转义，否则含 <、>、& 的规则名或推送内容会让 Telegram 返回 400
            .add("text", "<b>${escapeHtml(title)}</b>\n${escapeHtml(body)}")
            .add("parse_mode", "HTML")
            .add("disable_web_page_preview", "true")
            .build()
        val req = Request.Builder().url(url).post(form).build()
        dispatch("telegram", req, onResult)
    }

    /** Telegram HTML parse_mode 的文本转义（仅需处理 & < >）。 */
    internal fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    /** 传纯文本即可，换行由这里统一转成 HTML 的 <br/>（此前调用方和本函数各转一次，纯属重复） */
    fun sendPushplus(cfg: AppConfig, title: String, body: String, onResult: ((Boolean, String) -> Unit)? = null) {
        if (cfg.pushplusToken.isBlank()) {
            onResult?.invoke(false, "未填写 PushPlus Token")
            return
        }
        val json = JSONObject().apply {
            put("token", cfg.pushplusToken.trim())
            put("title", escapeHtml(title))
            put("content", escapeHtml(body).replace("\n", "<br/>"))
            put("template", "html")
        }
        val req = Request.Builder()
            .url("https://www.pushplus.plus/send")
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        dispatch("pushplus", req, onResult)
    }

    /**
     * 统一发送出口：429 退避重试 + 网络失败重试一次。
     *
     * 旧实现只有一行日志。Telegram 单聊天约 1 条/秒，行情剧烈时几条告警齐发必然撞 429，
     * 而用户那边看到的是「推送开关开着，却什么都没收到」。
     */
    private fun dispatch(
        tag: String,
        req: Request,
        onResult: ((Boolean, String) -> Unit)?,
        attempt: Int = 0
    ) {
        try {
            http.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    Log.w(TAG, "$tag push failed: ${e.message}")
                    // 熄屏刚醒、刚切网时第一次失败很常见，隔 2 秒再试一次
                    if (attempt < 1) {
                        mainHandler.postDelayed({ dispatch(tag, req, onResult, attempt + 1) }, 2_000L)
                    } else {
                        onResult?.invoke(false, e.message ?: "网络错误")
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    var code = 0
                    var text = ""
                    try {
                        response.use { r ->
                            code = r.code
                            text = try {
                                r.body?.string() ?: ""
                            } catch (e: Exception) {
                                ""
                            }
                        }
                    } catch (e: Exception) {
                        // ignore
                    }

                    if (tag == TAG_TELEGRAM && code == HTTP_TOO_MANY_REQUESTS &&
                        attempt < AlertDigest.MAX_RETRY
                    ) {
                        val waitSec = AlertDigest.retryAfterSec(text)
                        Log.w(TAG, "telegram 429，${waitSec}s 后重试（第 ${attempt + 1} 次）")
                        mainHandler.postDelayed(
                            { dispatch(tag, req, onResult, attempt + 1) },
                            waitSec * 1000L
                        )
                        return
                    }

                    val success = code in 200..299 && !looksLikeFailure(tag, text)
                    Log.i(TAG, "$tag push $code: ${text.take(160)}")
                    onResult?.invoke(
                        success,
                        if (success) "发送成功" else "HTTP $code ${text.take(80)}"
                    )
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "$tag dispatch failed: ${e.message}")
            onResult?.invoke(false, e.message ?: "发送失败")
        }
    }

    // ---------------- 远程推送：2 秒聚合 ----------------

    /** 只有开了任一远程渠道才需要聚合，否则别让定时器空转 */
    private fun anyRemoteEnabled(): Boolean {
        val c = Store.config
        return c.enableTg || c.enablePushplus
    }

    /**
     * 把一条告警放进 2 秒聚合窗口。
     *
     * 本地通知仍逐条弹（信息不丢），远程渠道压成一条：
     * 既避开 Telegram 的每秒限速，也不至于一次行情把微信推送刷成十几条。
     */
    @Synchronized
    private fun enqueueRemote(title: String, body: String) {
        if (!anyRemoteEnabled()) return
        if (pendingRemote.isEmpty()) pendingSince = System.currentTimeMillis()
        pendingRemote.add(AlertDigest.Item(title, body))
        // 窗口从第一条开始算，不能每来一条就往后顺延，否则持续有告警时永远发不出去
        val wait = (pendingSince + AlertDigest.WINDOW_MS - System.currentTimeMillis())
            .coerceAtLeast(0L)
        mainHandler.removeCallbacks(flushRemote)
        mainHandler.postDelayed(flushRemote, wait)
    }

    private val flushRemote = Runnable {
        val batch = takePending()
        if (batch.isEmpty()) return@Runnable
        val cfg = Store.config
        val merged = AlertDigest.merge(batch) ?: return@Runnable
        if (cfg.enableTg) sendTelegram(cfg, merged.first, merged.second)
        if (cfg.enablePushplus) sendPushplus(cfg, merged.first, merged.second)
        Log.i(TAG, "远程推送聚合：${batch.size} 条 → 1 条")
    }

    @Synchronized
    private fun takePending(): List<AlertDigest.Item> {
        if (pendingRemote.isEmpty()) return emptyList()
        val out = ArrayList(pendingRemote)
        pendingRemote.clear()
        return out
    }

    private fun looksLikeFailure(tag: String, text: String): Boolean {
        if (text.isBlank()) return false
        return try {
            when (tag) {
                "telegram" -> {
                    val o = JSONObject(text)
                    !o.optBoolean("ok", true)
                }

                "pushplus" -> {
                    val o = JSONObject(text)
                    o.optInt("code", 200) != 200
                }

                else -> false
            }
        } catch (e: Exception) {
            false
        }
    }
}
