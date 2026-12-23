package com.coinsentinel.oss

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.data.AlertCost
import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.data.DataSourceState
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.MarketHistory
import com.coinsentinel.oss.data.Numbers
import com.coinsentinel.oss.data.RelayUrl
import com.coinsentinel.oss.data.RulesFile
import com.coinsentinel.oss.data.SourceMode
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.data.Ticker
import com.coinsentinel.oss.data.TrafficEstimate
import com.coinsentinel.oss.engine.Backtest
import com.coinsentinel.oss.net.Diagnostics
import com.coinsentinel.oss.net.FundingApi
import com.coinsentinel.oss.net.KlineApi
import com.coinsentinel.oss.service.AlarmGate
import com.coinsentinel.oss.service.AlarmPolicy
import com.coinsentinel.oss.service.AlarmSound
import com.coinsentinel.oss.service.MonitorService
import com.coinsentinel.oss.service.MuteMenu
import com.coinsentinel.oss.service.NightPolicy
import com.coinsentinel.oss.service.Notifier
import com.coinsentinel.oss.service.TickerBus
import com.coinsentinel.oss.ui.AnnouncementCenter
import com.coinsentinel.oss.ui.HistoryAdapter
import com.coinsentinel.oss.ui.HistoryPage
import com.coinsentinel.oss.ui.RuleDialog
import com.coinsentinel.oss.ui.MarketAdapter
import com.coinsentinel.oss.ui.RuleAdapter
import com.coinsentinel.oss.ui.CandleView
import com.coinsentinel.oss.ui.SparkView
import java.lang.ref.WeakReference
import java.util.UUID

class MainActivity : AppCompatActivity() {

    // 以下几个由拆出去的 HistoryPage / RuleDialog 直接访问，故为 internal 而非 private
    internal lateinit var pageMarket: View
    internal lateinit var pageAlerts: View
    internal lateinit var pageSettings: View
    internal lateinit var pageHistory: View


    internal lateinit var marketAdapter: MarketAdapter

    /** MarketController 里判断 adapter 是否已初始化（lateinit 的 isInitialized 只能本类内访问） */
    internal fun isMarketAdapterReady(): Boolean = ::marketAdapter.isInitialized

    /**
     * 走势线周期变化后立即重建行情列表的迷你走势线（v2.12.0）。
     * 设置页「走势线周期」与行情卡上的周期 chip 共用这一入口。
     */
    internal fun refreshSparklines() {
        if (::marketAdapter.isInitialized) marketAdapter.onSparkIntervalChanged()
    }
    internal lateinit var ruleAdapter: RuleAdapter

    /** AlertsController 里判断 ruleAdapter 是否已初始化（lateinit 的 isInitialized 只能本类内访问） */
    internal fun isRuleAdapterReady(): Boolean = ::ruleAdapter.isInitialized

    /** SettingsController 里判断设置页是否已 inflate（lateinit 的 isInitialized 只能本类内访问） */
    internal fun isPageSettingsReady(): Boolean = ::pageSettings.isInitialized
    internal lateinit var historyAdapter: HistoryAdapter

    private lateinit var tvStatus: TextView
    private lateinit var dotStatus: View

    /** 通知权限被关时的常驻提示条 */
    private lateinit var tvPermBanner: TextView

    /**
     * 情绪 / 基准覆盖层的实例。
     *
     * 只为 onDestroy 兜底：Activity 被直接销毁时没人调 Dialog.dismiss，窗口不会自己消失
     * （会报 WindowLeaked）。这两个 Page 的弹窗由它们自己持有，所以不登记到 [liveDialogs]，
     * 直接调 dismiss() 更准确。
     */
    internal var baselinePage: com.coinsentinel.oss.ui.BaselinePage? = null

    /**
     * 秒级回测页：持有文件选择器的回包目标（REQ_IMPORT_BT_DATA），
     * 与 modelLabPage 同理必须登记，否则 Activity 销毁后回调写到已销毁的视图。
     */
    internal var secondBtPage: com.coinsentinel.oss.ui.SecondBacktestPage? = null




    /**
     * 仍在显示的 AlertDialog 弱引用表（本 Activity 自己弹出的那批）。
     *
     * 用 WeakReference 而不是强引用：这张表只是 onDestroy 的兜底，
     * 不该因为漏摘就把 Activity 钉在内存里。登记时顺手清掉已被回收的项，表不会无限增长。
     */
    private val liveDialogs = ArrayList<WeakReference<AlertDialog>>()

    /** 登记一个已创建的弹窗，供 onDestroy 兜底关闭；不改变原有 show/dismiss 逻辑 */
    internal fun trackDialog(dialog: AlertDialog) {
        liveDialogs.removeAll { it.get() == null }
        liveDialogs.add(WeakReference(dialog))
    }

    /**
     * onDestroy 兜底：关闭所有仍在显示的弹窗并清空登记。
     *
     * 必须在 super.onDestroy() 之前调用——之后 window token 已失效，
     * dismiss 会抛 BadTokenException / 触发 WindowLeaked。
     */
    private fun dismissLiveDialogs() {
        // 先取快照再清空：dismiss 回调里若又登记了新弹窗，不该被本次误关，
        // 也避免边遍历边被清理改动
        val snapshot = liveDialogs.toList()
        liveDialogs.clear()
        for (ref in snapshot) {
            val dialog = ref.get() ?: continue
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (e: Exception) {
                // Activity 已在销毁中，部分机型的 window token 已失效：窗口随 Activity 回收
            }
        }
    }

    internal val ui = Handler(Looper.getMainLooper())
    private val dirty = HashSet<String>()
    private var flushPending = false

    internal val C_GOLD = Color.parseColor("#F0B90B")
    internal val C_FAINT = Color.parseColor("#5B6673")
    internal val C_TEXT = Color.parseColor("#EAECEF")
    internal val C_DIM = Color.parseColor("#848E9C")
    internal val C_UP = Color.parseColor("#F6465D")
    internal val C_DOWN = Color.parseColor("#2EBD85")

    /**
     * 设置页读写的最新配置。
     *
     * 曾经各函数里写的是 `val cfg = Store.config`，被一堆点击/文本回调闭包捕获。
     * 那是个快照：一旦 `Store.config` 被整体替换（它是 var），所有闭包会继续操作旧对象，
     * 表现为「开关点了没反应 / 存了却像没生效」。这里用 getter，每次访问都取当前实例。
     */
    internal val cfg: com.coinsentinel.oss.data.AppConfig get() = Store.config

    /**
     * 系统铃声选择器的回调。
     *
     * 必须在属性初始化时注册（早于 onCreate），不能等到点击后才
     * `startActivityForResult` —— 那样在配置变更后会拿不到结果。
     */
    internal val ringtonePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val data = res.data
        @Suppress("DEPRECATION")
        val picked: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        } else {
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        }
        val raw = picked?.toString().orEmpty()
        val normalized = AlarmSound.normalize(raw)
        val before = cfg.alarmSoundUri
        cfg.alarmSoundUri = normalized
        Store.saveConfig()
        settingsController.renderAlarmSound()
        when {
            // 选择器里选「无」会返回 null。警报没声音是危险状态，
            // 明确回退默认而不是静默接受空值
            picked == null -> toast("没有选择铃声，已恢复系统默认")
            normalized == AlarmSound.DEFAULT -> toast("这个铃声不能用作警报，已恢复系统默认")
            normalized != before -> toast("警报铃声已更换")
        }
    }

    /** 走势数据缓存：symbol → (抓取时间戳, 快照)，避免反复点开重复请求 */
    internal val klineCache = HashMap<String, Pair<Long, KlineApi.Snapshot>>()
    internal val KLINE_TTL_MS = 90_000L

    private val d: Float get() = resources.displayMetrics.density
    internal fun px(v: Int): Int = (v * d).toInt()

    private val tickerListener: (Ticker) -> Unit = { t ->
        ui.post {
            dirty.add(t.symbol)
            if (!flushPending) {
                flushPending = true
                ui.postDelayed(flushRunnable, 320L)
            }
        }
    }

    private val flushRunnable = Runnable {
        flushPending = false
        // 走势线采样与可见性、与「这一拍有没有价格变化」都无关：
        // 冷门币几分钟没成交也要把当前价写进这一桶，否则曲线上会多一段空槽。
        // 10 个币就是 10 次 map 写入，比一次 populate 便宜。
        if (::marketAdapter.isInitialized) marketAdapter.samplePrices()
        if (dirty.isEmpty()) return@Runnable
        val snapshot = ArrayList(dirty)
        dirty.clear()
        if (Store.config.marketSort != 0) {
            // 排序模式下价格变化会改变名次，但只有名次真的变了才整表重排；
            // 绝大多数时候顺序不变，走局部刷新即可。
            val target = marketController.sortedSymbols()
            if (!marketAdapter.sameOrder(target)) marketAdapter.submit(target)
        }
        for (s in snapshot) marketAdapter.notifyPrice(s)
        // 规则页开着时，同一批行情也要驱动「冷却 / 距触发」。
        // 只在页面真的可见时做：切到别的 tab 或历史覆盖层时那几行文案没人看，
        // 没必要每 320ms 重绑一次。
        if (::ruleAdapter.isInitialized && pageAlerts.visibility == View.VISIBLE) {
            ruleAdapter.refreshSymbols(snapshot)
        }
    }

    private val stateListener: (Boolean, String) -> Unit = { ok, msg ->
        ui.post { updateStatus(ok, msg) }
    }

    /** 公告检查延迟任务：onStart 后约 1 秒触发，节流/去重由 AnnouncementCenter 负责 */
    private val announcementCheck = Runnable {
        if (!isFinishing && !isDestroyed) AnnouncementCenter.onAppForeground(this)
    }

    /**
     * 有新告警时刷新界面。
     *
     * 大单密集时一秒能来好几条，之前每条都整表重建（规则列表 + 行情列表 + 历史），
     * 一次爆发就能把主线程压满。现在 400ms 内的告警合并成一次刷新。
     */
    private var alertRefreshPending = false

    private val alertRefreshTask = Runnable {
        alertRefreshPending = false
        refreshRules()
        // 这里**不要**整表刷新行情列表。
        // MarketAdapter 专门实现了 payload 局部刷新（notifyPrice），
        // 就是为了避开「每秒三次刷屏就是卡顿主因」这个问题；
        // 告警路径却调了无 payload 的 notifyDataSetChanged()，
        // 把 payload 优化彻底废掉——所有 ViewHolder 全量重绑 + 全量格式化。
        // 行情价格本来就由自己的刷新链路更新（notifyPrice），告警不影响它。
        refreshHistoryIfOpen()
    }

    private val alertListener: () -> Unit = {
        ui.post {
            if (alertRefreshPending) return@post
            alertRefreshPending = true
            ui.postDelayed(alertRefreshTask, 400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        dotStatus = findViewById(R.id.dotStatus)

        // 通知权限被关 → 报警只会静默写历史。必须让用户一眼看到，而不是自己去翻日志
        tvPermBanner = findViewById(R.id.tvPermBanner)
        tvPermBanner.setOnClickListener {
            if (!hasNotifPermission()) requestNotifPermission() else openAppNotificationSettings()
        }
        updatePermBanner()

        val content = findViewById<FrameLayout>(R.id.content)
        val inflater = LayoutInflater.from(this)
        pageMarket = inflater.inflate(R.layout.view_market, content, false)
        pageAlerts = inflater.inflate(R.layout.view_alerts, content, false)
        pageHistory = inflater.inflate(R.layout.view_history, content, false)
        content.addView(pageMarket)
        content.addView(pageAlerts)

        // 历史页最后加入，作为覆盖层盖在三个 tab 之上
        content.addView(pageHistory)

        setupMarket()
        setupAlerts()
        // 设置页是 995 行、230+ 个 View 的大页：冷启动时它一定是 GONE，先不 inflate、
        // 不绑定监听。第一次点「设置」时由 ensureSettingsPage() 一次性创建。
        // 这也是启动速度优化里收益最大的一处：省掉一次完整 inflate + 160 次 findViewById。
        historyPage = HistoryPage(this, pageHistory)
        historyPage.setup()

        findViewById<View>(R.id.tabMarket).setOnClickListener { selectTab(0) }
        findViewById<View>(R.id.tabAlert).setOnClickListener { selectTab(1) }
        findViewById<View>(R.id.tabSetting).setOnClickListener { selectTab(2) }

        selectTab(0)
        requestNotifPermission()
        marketController.warnLoadFailuresOnce()

        // 通知点进来时可能带了规则 id（见 EXTRA_RULE_ID）：
        // 切到告警页并定位到那条规则。
        // 单实例模式下 onCreate 只跑一次，App 已在后台时走 onNewIntent，
        // 两条路径都要处理。
        handleRuleIntent(intent)

        // 打开即开始拉行情，无需先建规则
        if (Store.symbols.isNotEmpty() && !MonitorService.running) {
            try {
                MonitorService.start(this)
            } catch (e: Exception) {
                // 前台服务启动受限时静默失败，用户可在设置页手动启动
            }
        }
    }

    /**
     * 处理「从通知直达某条规则」。
     *
     * 收到带 ruleId 的 intent 时：切到告警页、滚动到那条规则、打开它的编辑框。
     * 用户收到「BTC 价格向上突破」的通知后最想确认的是
     * 「阈值是不是设错了」——直接跳到那条规则的编辑框，比落到首页再自己翻列表快得多。
     *
     * 规则可能已被删除（用户刚删过），此时只切到告警页，不报错。
     */
    private fun handleRuleIntent(intent: Intent?) {
        val ruleId = intent?.getStringExtra(EXTRA_RULE_ID)?.takeIf { it.isNotEmpty() } ?: return
        // 清掉 extra：配置变更导致 Activity 重建时会再次触发，不清会重复跳
        intent.removeExtra(EXTRA_RULE_ID)
        android.util.Log.i("MainActivity", "rule intent: $ruleId")

        selectTab(1)
        // 规则列表可能还没加载完，滚动要在布局完成后做
        ui.post {
            val rule = Store.rules.firstOrNull { it.id == ruleId }
            if (rule == null) {
                // 规则可能已被删除（用户刚删过）：只切到告警页，不报错
                refreshRules()
                toast("这条规则已不存在")
                return@post
            }
            refreshRules()
            val idx = Store.rules.indexOfFirst { it.id == ruleId }
            if (idx >= 0) {
                pageAlerts.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvRules)
                    ?.let { rv ->
                        (rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                            ?.scrollToPositionWithOffset(idx, 0)
                    }
            }
            // 打开编辑框：让用户直接看到并修改这条规则
            RuleDialog.show(this, rule.symbol, rule)
        }
    }

    /** 单实例模式下 App 已在后台时，通知点击走这里 */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRuleIntent(intent)
    }

    /**
     * 设置页分组折叠。
     *
     * 设置页有 8 个分区、40 多行，一屏放不下，用户要滚四五屏才找得到「多大算大单」。
     * 这里把分区标题本身变成开关：点一下收起或展开这一组，只把最常改的几组默认展开。
     *
     * 刻意不动布局结构：标题是 ScrollView 内容容器的直接子 View，
     * 每组成员就是「这个标题之后、下一个标题之前」的所有 View。
     * 因此所有 findViewById（etWallMin / swWall / etFuturesApi …）都不用改 ——
     * 收起只是 GONE，控件本身还在。
     */
    /** 分区折叠与重排只做一次；延迟到第一次进设置页，避免冷启动白搬 160 个 View */
    internal var settingsSectionsReady = false

    private val settingsController by lazy { com.coinsentinel.oss.feature.settings.SettingsController(this) }

    private fun ensureSettingsSections() = settingsController.ensureSettingsSections()

    private fun setupCollapsibleSettings() = settingsController.setupCollapsibleSettings()

    internal fun renderStopPause() = settingsController.renderStopPause()

    override fun onStart() {
        super.onStart()
        // 注意：v1.38 起不再「打开 App 自动停响」——响铃只能由用户点停止关闭，
        // 避免用户只是想看一眼行情就把警报静音掉。
        try {
            (application as App).refreshNetworkMode()
        } catch (e: Exception) {
            // ignore
        }
        TickerBus.addTickerListener(tickerListener)
        TickerBus.addStateListener(stateListener)
        TickerBus.addAlertListener(alertListener)
        TickerBus.addAlarmStateListener(alarmStateListener)
        marketController.updateAlarmBanner()
        updatePermBanner()
        settingsController.renderFullScreenState()
        updateStatus(TickerBus.connected, TickerBus.stateMsg)
        runCatching { marketAdapter.notifyDataSetChanged() }
        refreshRules()
        // 延迟约 1 秒检查公告，避开启动高峰；onStart 多次触发由 Center 节流
        ui.removeCallbacks(announcementCheck)
        ui.postDelayed(announcementCheck, 1000L)
    }

    /**
     * 系统权限框关掉后要立刻刷新顶部提示条。
     *
     * 授权框不是 Activity 跳转，不会触发 onStop/onStart —— 用户点了「允许」，
     * 红色「通知权限未开启」横幅还挂在那儿，看起来像没生效，只能重启 App 才消失。
     */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) updatePermBanner()
    }

    override fun onStop() {
        super.onStop()
        TickerBus.removeTickerListener(tickerListener)
        TickerBus.removeStateListener(stateListener)
        TickerBus.removeAlertListener(alertListener)
        TickerBus.removeAlarmStateListener(alarmStateListener)
        // 暂停倒计时只为「当前正在看的告警页」服务，退到后台就该停：
        // 留着会让 Handler 每 30 秒唤醒一次界面线程（onStart 会重新刷新）
        ui.removeCallbacks(muteTick)
        ui.removeCallbacks(announcementCheck)
    }

    override fun onPause() {
        super.onPause()
        // 退到后台时把合并窗口里没落盘的告警历史写掉，防止进程被回收丢记录
        AlertHistory.flushNow()
    }

    override fun onDestroy() {
        // 先兜底关闭弹窗与弹层：必须在 super 之前，super 之后 window token 失效，
        // dismiss 会抛 BadTokenException / 触发 WindowLeaked。
        dismissLiveDialogs()
        // 基准页自己持有弹窗（没登记到 liveDialogs）：直接关掉，让其 alive 置 false
        baselinePage?.dismiss()
        secondBtPage?.dismiss()

        super.onDestroy()
        AlertHistory.flushNow()
        ui.removeCallbacksAndMessages(null)
    }

    /** 历史页是覆盖层，返回键先关它，而不是直接退出 App */
    @Deprecated("Deprecated in API 33")
    override fun onBackPressed() {
        if (::pageHistory.isInitialized && pageHistory.visibility == View.VISIBLE) {
            // 返回键退出历史页时，如果还停在「勾选导出」模式，先把选择状态清掉。
            // 不清的话下次点进历史页还是勾选模式，且勾选的是「上次」那批记录——
            // 用户以为的退出其实没退，勾选计数和界面都对不上。
            if (::historyAdapter.isInitialized && historyAdapter.isSelecting()) {
                historyAdapter.endSelect()
            }
            selectTab(1)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ================= 通用 UI =================

    internal fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    internal fun selectTab(index: Int) {
        pageHistory.visibility = View.GONE
        pageMarket.visibility = if (index == 0) View.VISIBLE else View.GONE
        pageAlerts.visibility = if (index == 1) View.VISIBLE else View.GONE
        if (index == 2) ensureSettingsPage()
        if (isPageSettingsReady()) {
            pageSettings.visibility = if (index == 2) View.VISIBLE else View.GONE
        }

        tintTab(R.id.icMarket, R.id.lbMarket, index == 0)
        tintTab(R.id.icAlert, R.id.lbAlert, index == 1)
        tintTab(R.id.icSetting, R.id.lbSetting, index == 2)

        if (index == 1) refreshRules()
        if (index == 2) {
            // 先排好再显示，避免第一眼看到未重排的顺序
            ensureSettingsSections()
            refreshSettingsState()
        }
    }

    /**
     * 懒加载设置页。
     *
     * view_settings 有 995 行、230+ 个 View；在冷启动时它一定不可见，提前 inflate
     * 只是白花 150–300ms 和一批内存。这里只做一次：inflate → 插到历史覆盖层之前 →
     * 绑定监听 → 初始化分区折叠/推送 tab。
     */
    internal fun ensureSettingsPage() {
        if (::pageSettings.isInitialized) return
        val content = findViewById<FrameLayout>(R.id.content)
        pageSettings = LayoutInflater.from(this).inflate(R.layout.view_settings, content, false)
        pageSettings.visibility = View.GONE
        // 历史页是最后加入的覆盖层；设置页必须插在它之前，否则会盖住历史页
        content.addView(pageSettings, (content.childCount - 1).coerceAtLeast(0))
        setupSettings()
    }

    private fun tintTab(iconId: Int, labelId: Int, active: Boolean) {
        // 融合方案：底栏选中用金色、未选中用第三级灰。
        val color = getColor(if (active) R.color.fusion_gold else R.color.fusion_t3)
        findViewById<ImageView>(iconId).setColorFilter(color)
        findViewById<TextView>(labelId).setTextColor(color)
    }

    /** 上一次已应用的状态，避免重复 setText / setBackgroundResource 触发无谓的重绘 */
    private var lastStatusOk: Boolean? = null
    private var lastStatusMsg: String? = null
    private var lastStatusRunning: Boolean? = null

    /**
     * 从状态文案里取出行情源，统一成短名。
     * 推送是「已连接 · 币安 · 4 个币种」，轮询是「轮询中 · Binance · 4/4 · 可用源 5/5」，
     * 两种格式都认，取不到就返回 null（不显示源）。
     */
    // 数据源直接取 DataSourceState，不再从状态文案里反解析

    private fun updateStatus(ok: Boolean, msg: String) {
        val running = MonitorService.running
        if (lastStatusOk == ok && lastStatusMsg == msg && lastStatusRunning == running) return
        lastStatusOk = ok
        lastStatusMsg = msg
        lastStatusRunning = running

        tvStatus.text = when {
            !ok -> msg
            else -> {
                val s = DataSourceState.spot
                if (s.isEmpty()) "运行中" else "运行中 · $s"
            }
        }
        dotStatus.setBackgroundResource(if (ok) R.drawable.dot_on else R.drawable.dot_off)

        if (!isPageSettingsReady()) return
        pageSettings.findViewById<View>(R.id.vRunDot)
            .setBackgroundResource(if (ok) R.drawable.dot_on else R.drawable.dot_off)
        pageSettings.findViewById<TextView>(R.id.tvRunState).text =
            if (ok) "运行中" else "未连接"
        pageSettings.findViewById<TextView>(R.id.tvRunDetail).text =
            "监控 ${Store.symbols.size} 个币种 · ${Store.rules.size} 条规则 · $msg"
        pageSettings.findViewById<TextView>(R.id.btnToggleService).text =
            if (running) "停止" else "启动"
    }

    internal fun showDiagnostics() {
        val tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(C_TEXT)
            setPadding(px(16), px(14), px(16), px(12))
            text = "正在检测，约需 10–30 秒…\n\n会依次检查：\n  DNS 解析\n  TCP 端口\n  TLS 握手\n  REST 接口\n  WebSocket 升级"
        }
        val sv = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
        }
        sv.addView(tv, ViewGroup.LayoutParams(-1, -2))

        val holder = FrameLayout(this)
        holder.addView(sv, FrameLayout.LayoutParams(-1, px(440)))

        val dialog = AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("网络诊断")
            .setView(holder)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制结果") { _, _ ->
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("coinsentinel-diag", tv.text))
                    toast("诊断结果已复制")
                } catch (e: Exception) {
                    toast("复制失败")
                }
            }
            .create()
        trackDialog(dialog)

        dialog.show()
        Diagnostics.run { report ->
            ui.post {
                if (dialog.isShowing) tv.text = report
            }
        }
    }

    // ================= 行情页 =================

    private val marketController by lazy { com.coinsentinel.oss.feature.market.MarketController(this) }

    private fun setupMarket() = marketController.setupMarket()

    private val alarmStateListener: () -> Unit = {
        runOnUiThread { marketController.updateAlarmBanner() }
    }

    internal val wallRefreshTask = Runnable {
        try {
            MonitorService.applyConfig(this)
        } catch (e: Exception) {
        }
    }

    internal val guardRefreshTask = Runnable {
        try {
            MonitorService.applyConfig(this)
        } catch (e: Exception) {
        }
    }

    internal fun confirmRemoveSymbol(sym: String) {        AlertDialog.Builder(this, R.style.DialogTheme)
            .setTitle("移除币种")
            .setMessage("不再监控 $sym ？\n该币种的告警规则会被一并删除。")
            .setPositiveButton("移除") { _, _ ->
                Store.removeSymbol(sym)
                // 顺手清掉该币种的行情缓存：否则重新添加时会先闪一下旧价格，
                // 已移除的币种也会一直挂在内存里
                TickerBus.prices.remove(sym)
                // 24h 走势快照也要清：只清 prices 时它会永久驻留（含整条 closes 序列），
                // 90 秒内重新添加还会命中旧快照、先显示移除前的价格。
                klineCache.remove(sym)
                // 市场记忆（现货/合约哪一侧有 K 线）一起清：同名重新添加后按新配置重新判断
                KlineApi.invalidateMarket(sym)
                val toRemove = Store.rules.filter { it.symbol.equals(sym, true) }.map { it.id }
                toRemove.forEach { Store.removeRule(it) }
                marketController.resubmitMarket()
                marketController.updateMarketEmpty()
                refreshRules()
                MonitorService.refresh(this)
                toast("已移除 $sym")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ================= 告警页 =================

    private val alertsController by lazy { com.coinsentinel.oss.feature.alerts.AlertsController(this) }

    private fun setupAlerts() = alertsController.setupAlerts()

    internal fun refreshRules() = alertsController.refreshRules()

    private fun showMuteDialog() = alertsController.showMuteDialog()

    private fun refreshMuteButton() = alertsController.refreshMuteButton()

    private val muteTick = Runnable { alertsController.refreshMuteButton() }

    private fun confirmRemoveRule(r: AlertRule) = alertsController.confirmRemoveRule(r)

    // ================= 告警历史 =================
    // 整页逻辑在 ui/HistoryPage.kt，这里只持有实例并转发
    private lateinit var historyPage: HistoryPage

    internal fun showHistory() = historyPage.show()

    private fun refreshHistoryIfOpen() {
        if (::historyPage.isInitialized && pageHistory.visibility == View.VISIBLE) {
            historyPage.refresh()
        }
    }

    private val symbolDialogs by lazy { com.coinsentinel.oss.feature.market.SymbolDialogs(this) }

    internal fun showSymbolMenu(symbol: String) = symbolDialogs.showSymbolMenu(symbol)

    internal fun showCostExplain() = symbolDialogs.showCostExplain()

    private fun showModePicker(symbol: String) = symbolDialogs.showModePicker(symbol)

    /** 切换某币种的合约/现货，并立即让轮询引擎重新分组 */
    internal fun applySymbolMode(symbol: String, mode: String) {
        Store.setMode(symbol, mode)
        if (::marketAdapter.isInitialized) marketAdapter.notifyDataSetChanged()
        MonitorService.reload(this)
        toast("$symbol 已切换为${if (mode == "futures") "合约" else "现货"}行情")
    }

    /**
     * 走势弹窗：24h 分时线 / K 线两种视图。
     *
     * K 线只做「看」这件事：蜡烛图 + 横向拖动看历史。
     * 不做双指缩放和十字光标——那会把弹窗手势和 ScrollView 的纵向滚动搅在一起，
     * 收益不如成本。数据走 [KlineApi.fetchCandles]（现货，已有分页与缓存），
     * 与分时线同源，避免「图上价格和行情页对不上」。
     */
    internal val trendDialog by lazy { com.coinsentinel.oss.feature.market.TrendDialog(this) }

    private fun showTrend(symbol: String) = trendDialog.show(symbol)


    internal fun pctText(v: Double): String = Fmt.f("%+.2f%%", v)

    /** 告警规则快捷模板：一键填充常用条件 */

    /**
     * 行情详情：卡片式。
     *
     * 布局参考主流行情 App 的币种详情：顶部一行大字价格，下面是 2×2 的指标卡片网格，
     * 再一条多空力量横条，最后是通往盘口页的入口。
     *
     * 为什么用卡片而不是一段文本：文本里所有数字同一个视觉重量，
     * 「持仓量 105.8 亿」和「距低 +2.5%」长得一样重要；卡片把每个数字框起来，
     * 一眼能数清有几项、每项是多少。
     *
     * 低频内容（逐档盘口、挂单区间、最厚一档）不在这里，也不折叠 ——
     * 直接搬到独立的盘口页。
     */
    internal val insightDialog by lazy { com.coinsentinel.oss.feature.market.InsightDialog(this) }

    private fun showInsight(symbol: String) = insightDialog.show(symbol)


    internal fun colorOfChange(v: Double, redUp: Boolean): Int = when {
        v > 0 -> if (redUp) C_UP else C_DOWN
        v < 0 -> if (redUp) C_DOWN else C_UP
        else -> C_DIM
    }

    internal fun fmtUsd(v: Double): String = when {
        v >= 1e8 -> Fmt.f("%.2f 亿美元", v / 1e8)
        v >= 1e4 -> Fmt.f("%.0f 万美元", v / 1e4)
        v >= 1 -> Fmt.f("%.0f 美元", v)
        // 窄区间 + 微盘币会让金额落到 1 美元以下，直接 "%.0f" 会显示「0 美元」，
        // 和「这个区间没有任何挂单」看起来一样
        else -> Fmt.f("%.2f 美元", v)
    }

    internal fun appendGold(sb: android.text.SpannableStringBuilder, text: String) {
        val s = sb.length
        sb.append(text)
        sb.setSpan(
            android.text.style.ForegroundColorSpan(C_GOLD), s, sb.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    internal fun appendColor(sb: android.text.SpannableStringBuilder, text: String, color: Int) {
        val s = sb.length
        sb.append(text)
        sb.setSpan(
            android.text.style.ForegroundColorSpan(color), s, sb.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    /** 用方块字符画一条按比例的长度条，比纯数字直观 */
    internal fun appendBar(
        sb: android.text.SpannableStringBuilder,
        ratio: Double,
        color: Int,
        width: Int = 7
    ) {
        val n = Math.round(ratio.coerceIn(0.0, 1.0) * width).toInt().coerceIn(0, width)
        if (n <= 0) return
        val s = sb.length
        sb.append("█".repeat(n))
        sb.setSpan(
            android.text.style.ForegroundColorSpan(color), s, sb.length,
            android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    /** 资金费率文案：Gate 有真实结算间隔；币安只给下次结算时间 */
    internal fun fundingText(f: com.coinsentinel.oss.net.FundingApi.Info): String = when {
        f.intervalSec > 0 ->
            Fmt.f("资金费率 %+.4f%% / %dh", f.ratePct, f.intervalSec / 3600)

        f.nextApplySec > 0 -> {
            val leftH = (f.nextApplySec - System.currentTimeMillis() / 1000)
                .coerceAtLeast(0) / 3600.0
            Fmt.f("资金费率 %+.4f%% · 距下次 %.1fh", f.ratePct, leftH)
        }

        else -> Fmt.f("资金费率 %+.4f%%", f.ratePct)
    }

    /**
     * 界面上的价格。逐档价位、区间上下界这些数字用户是要拿去和盘口对账的，
     * 固定 4 位小数会让 PEPE（0.0000123）整列显示成 0.0000，所以走自适应精度。
     */
    internal fun fmtNum(v: Double): String = Fmt.priceSmart(v)

    internal fun fmtQty(v: Double): String = Fmt.qtySmart(v)

    /**
     * 盘口页的数量。
     *
     * 不用 [Fmt.qtySmart] 的千分位：12.5sp 字号下「15,588」和「15.588」几乎分不开，
     * 而这两个数差 1000 倍；这个页面上每一行都是钱，误读一次代价太大。
     * 换成中文单位后长度也稳定，六档能对齐。
     */
    internal fun fmtDepthQty(v: Double): String = when {
        !v.isFinite() -> "--"
        v <= 0.0 -> "0"
        v >= 1e8 -> Fmt.f("%.2f 亿", v / 1e8)
        v >= 1e4 -> Fmt.f("%.2f 万", v / 1e4)
        else -> Fmt.qtySmart(v)
    }

    /** 弹窗标题里的交易对写法：HYPEUSDT → HYPE/USDT */
    internal fun pairText(symbol: String): String = symbol
        .replace("USDT", "/USDT").replace("BUSD", "/BUSD").replace("USDC", "/USDC")

    /** 盘口页首行的时间戳，锁 Locale：时间格式里的数字不能跟着系统语言变 */
    internal fun clockText(at: Long): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(at))

    /** 时间跨度的人话（洞察页「对比 N 前」用） */
    internal fun ageText(sec: Long): String = when {
        sec >= 3600 -> Fmt.f("%.1f 小时", sec / 3600.0)
        sec >= 60 -> "${sec / 60} 分钟"
        else -> "${sec} 秒"
    }

    // ================= 设置页 =================

    private fun setupSettings() = settingsController.setupSettings()

    internal fun refreshSettingsState() {
        if (!isPageSettingsReady()) return
        val detail = TickerBus.detail
        val connected = TickerBus.connected
        // 懒加载后设置页可能在 updateStatus() 之后才创建：那时 updateStatus 的
        // 「未启动/运行中」那一行已经因为页面不存在被跳过，必须在这里补一次，
        // 否则会出现顶部写「运行中」、设置页写「未启动」的自相矛盾。
        pageSettings.findViewById<View>(R.id.vRunDot)
            .setBackgroundResource(if (connected) R.drawable.dot_on else R.drawable.dot_off)
        pageSettings.findViewById<TextView>(R.id.tvRunState).text =
            if (connected) "运行中" else "未连接"
        pageSettings.findViewById<TextView>(R.id.tvRunDetail).text = buildString {
            append("监控 ${Store.symbols.size} 个币种 · ${Store.rules.size} 条规则")
            if (detail.isNotEmpty()) append(" · ").append(detail)
        }
        pageSettings.findViewById<TextView>(R.id.btnToggleService).text =
            if (MonitorService.running) "停止" else "启动"
        // 用户可能刚在系统设置里开了「全屏通知」，切回来自动反映回来
        settingsController.renderFullScreenState()
        refreshSettingsStats()
    }

    /**
     * 「告警频率与成本」和「本地已保存」两行的刷新。
     *
     * 原来这两个块长在 setupSettings() 里：App 启动时算一次，之后永不更新。
     * 监控跑了一下午后进设置页，看到的还是启动那一刻的空数据——同一屏上
     * 分区行写着「近 7 天还没有告警记录」，点开说明弹窗却是「近 7 天告警 56 条」。
     * 挪进 refreshSettingsState()（进设置页、开关切换、载入预设都会触发）。
     *
     * 两个查询都走 IO：历史库统计里有 COUNT(*)，几十万行时不能压主线程。
     * in-flight 守卫挡重复：连续拨几个开关会连续触发本方法，统计没必要跟着算
     * 那么多次；算完这次，开关触发的下一次自然拿到新值。
     */
    @Volatile
    private var statsRefreshInFlight = false

    private fun refreshSettingsStats() {
        if (statsRefreshInFlight) return
        statsRefreshInFlight = true
        runOnIo {
            var statsText: String? = null
            try {
                val s = MarketHistory.stats()
                statsText = if (s.startsWith("快照")) "本地已保存：$s" else "历史库：$s"
            } catch (e: Exception) {
            }
            val s = statsText
            ui.post {
                statsRefreshInFlight = false
                if (s != null) pageSettings.findViewById<TextView>(R.id.tvHistoryStats)?.text = s
            }
        }
    }

    /** 凭证输入防抖：每敲一个字符就 saveConfig，会对 4 个凭证各做一次 Keystore 加密 */
    internal val credSaveTask = Runnable {
        try {
            Store.saveConfig()
        } catch (e: Exception) {
            // ignore
        }
    }

    internal fun saveConfigSoon() {
        ui.removeCallbacks(credSaveTask)
        ui.postDelayed(credSaveTask, 700L)
    }

    // ---------------- 规则备份 ----------------

    companion object {
        /** 读取失败提示每个进程只弹一次 */
        @Volatile
        internal var loadFailureWarned = false

        const val REQ_EXPORT_RULES = 7101
        const val REQ_IMPORT_RULES = 7102
        const val REQ_EXPORT_HISTORY = 7103
        const val REQ_IMPORT_LAB = 7104

        /** 秒级回测页导入 1 秒 K 线（JSON / CSV）：格式解析在 SecondData */
        const val REQ_IMPORT_BT_DATA = 7105

        /** 通知点击时携带的规则 id：点进来直达那条规则的编辑框。
         *  Notifier 也要用，所以不能是 private。 */
        const val EXTRA_RULE_ID = "rule_id"
    }
    /** 预设规则在 assets 里的路径；须与 rules/coinsentinel-preset.json 保持一致（单测校验） */
    internal val PRESET_RULES_ASSET = "coinsentinel-preset.json"

    internal fun exportRules() {
        if (Store.rules.isEmpty()) {
            toast("还没有规则可导出")
            return
        }
        try {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "coinsentinel-rules.json")
                },
                REQ_EXPORT_RULES
            )
        } catch (e: Exception) {
            toast("打不开文件选择器")
        }
    }

    /** 导出本地历史数据：CSV 可直接并入 PC 端 data/bars.db */
    internal fun exportHistory() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // text/csv 不是所有文件提供方都认；与导入同理，用 */* + 显式 MIME 列表，
                    // 否则部分机型的选择器里根本存不了
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf(
                            "text/csv",
                            "text/comma-separated-values",
                            "text/plain",
                            "application/octet-stream"
                        )
                    )
                    putExtra(Intent.EXTRA_TITLE, "coinsentinel-history.csv")
                },
                REQ_EXPORT_HISTORY
            )
        } catch (e: Exception) {
            toast("打不开文件选择器")
        }
    }

    internal fun importRules() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // 只写 application/json 时，部分文件管理器把 .json 认成 text/plain，
                    // 用户在选择器里根本看不到自己的备份文件
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
                },
                REQ_IMPORT_RULES
            )
        } catch (e: Exception) {
            toast("打不开文件选择器")
        }
    }

    /**
     * 模型测试页的「导入文件」：选 JSONL / CSV / TXT 测试集。
     *
     * 只负责把字节读成字符串，格式解析交给 [com.coinsentinel.oss.ui.LabFileParser]（纯函数、可单测）。
     * 上限 512 KB：测试集是文本，超过这个体量基本是选错了文件（APK / 日志 / 数据库）。
     */
    internal fun importLabFile() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // 不写死单一 mime：手机文件管理器对 .jsonl / .txt 的类型判断各不相同
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("application/json", "text/plain", "text/csv", "application/octet-stream")
                    )
                },
                REQ_IMPORT_LAB
            )
        } catch (e: Exception) {
            toast("打不开文件选择器")
        }
    }


    /**
     * 秒级回测页的「导入文件」：选 1 秒 K 线的 JSON / CSV。
     *
     * 解析交给 [com.coinsentinel.oss.engine.SecondData]（纯 JVM、可单测），这里只负责读字节。
     * 上限 8 MB 字符：内置 3 小时数据集约 0.6 MB，正常自采一天的 1 秒数据约 5 MB；
     * 再大就先把整份文件转成字符数组，2 GB 堆的低端机上会直接 OOM。
     */
    internal fun importSecondData() {
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // 各家文件管理器对 .json / .csv 的 MIME 判定不一致，用 */* + 白名单
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("application/json", "text/csv", "text/plain", "application/octet-stream")
                    )
                },
                REQ_IMPORT_BT_DATA
            )
        } catch (e: Exception) {
            toast("打不开文件选择器")
        }
    }

    /**
     * 载入内置的预设规则。
     *
     * 与「从规则文件导入」的区别只是数据来源：预设文件打包在 assets 里，
     * 用户不用先把 json 拷到手机、也不用过文件选择器。
     *
     * 合并语义与文件导入一致（同 id 以现有为准），
     * 所以重复点这个按钮不会把用户改过的规则覆盖掉。
     */
    internal fun loadPresetRules() {
        runOnIo {
            val text = try {
                assets.open(PRESET_RULES_ASSET).bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "read preset rules failed", e)
                null
            }
            if (text == null) {
                ui.post { toast("预设规则读取失败") }
                return@runOnIo
            }
            val parsed = RulesFile.parse(text)
            ui.post {
                if (parsed == null || parsed.isEmpty()) {
                    toast("预设规则文件坏了")
                    return@post
                }
                // 预设里有当前没监控的币 → 补上，否则那些规则会「已启用但永远不触发」
                val missing = parsed.map { it.symbol.uppercase() }
                    .filter { it.isNotBlank() && !Store.symbols.contains(it) }
                    .distinct()
                missing.forEach { Store.addSymbol(it) }
                if (missing.isNotEmpty()) marketController.resubmitMarket()

                // 预设走「整组替换」：同 id 用预设值刷新，且旧预设里已被移除的
                // 条目（v2.3.18 删掉的 cs-link-* / 接近高点）会一并清掉。
                // 用户自建规则（UUID id）不受影响。
                val merged = RulesFile.replacePresetSubset(Store.rules.toList(), parsed)
                Store.rules.clear()
                Store.rules.addAll(merged.rules)
                Store.saveRules()
                refreshRules()
                refreshSettingsState()
                // 只重算分组，别用 refresh()：那会清空大单档案并进 20 秒预热盲窗
                MonitorService.reload(this)
                toast(
                    when {
                        merged.added > 0 && merged.updated > 0 ->
                            "已载入预设：新增 ${merged.added} 条 · 更新 ${merged.updated} 条（以预设为准）"
                        merged.added > 0 -> "已载入预设规则，新增 ${merged.added} 条"
                        merged.updated > 0 ->
                            "预设已刷新 ${merged.updated} 条（自定义过的参数会被预设值覆盖）"
                        else -> "预设规则都已存在，没有变化"
                    } + if (merged.removed > 0) " · 清掉旧预设 ${merged.removed} 条" else ""
                )
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_RULES -> runOnIo {
                val text = RulesFile.export(Store.rules.toList())
                // 写不进去必须报错：静默成功会让用户以为备份好了，换机时才发现是空文件
                val os = contentResolver.openOutputStream(uri)
                    ?: throw java.io.IOException("无法写入这个位置")
                os.use { it.write(text.toByteArray()) }
                ui.post { toast("已导出 ${Store.rules.size} 条规则") }
            }

            REQ_EXPORT_HISTORY -> runOnIo {
                try {
                    val os = contentResolver.openOutputStream(uri)
                        ?: throw java.io.IOException("无法写入这个位置")
                    val n = os.use { MarketHistory.exportCsv(it, 0L, System.currentTimeMillis()) }
                    ui.post {
                        if (n > 0) toast("已导出 $n 行历史数据")
                        // 空库/未初始化时不能说“已导出 0 行”，那看起来像成功
                        else toast("还没有可导出的历史数据")
                    }
                } catch (e: Exception) {
                    ui.post { toast("导出失败：${e.message}") }
                }
            }

            REQ_IMPORT_RULES -> runOnIo {
                // 外层 use 显式关流：只靠 bufferedReader().use 的话，
                // 一旦包装阶段抛异常流就漏了（lint Recycle 报的正是这个）。
                val text = (contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("无法读取这个文件")).use { ins ->
                    ins.bufferedReader().use { r ->
                        // 读取逻辑见 RulesFile.readAllLimited：`read(char[])` 不保证读满，
                        // 旧写法只读一次 → 大文件被截断 → 报「不是规则备份」（误导）。
                        RulesFile.readAllLimited(r)
                    }
                }
                if (text == null) {
                    ui.post { toast("文件过大，不像是规则备份") }
                    return@runOnIo
                }
                val parsed = RulesFile.parse(text)
                ui.post {
                    if (parsed == null) {
                        toast("这个文件不是币哨的规则备份")
                        return@post
                    }
                    if (parsed.isEmpty()) {
                        toast("文件里没有可用的规则")
                        return@post
                    }
                    // 备份里可能有当前没在监控的币种：不补上，这些规则会显示"已启用"却永远不触发
                    val missing = parsed.map { it.symbol.uppercase() }
                        .filter { it.isNotBlank() && !Store.symbols.contains(it) }
                        .distinct()
                    missing.forEach { Store.addSymbol(it) }
                    if (missing.isNotEmpty()) marketController.resubmitMarket()

                    val before = Store.rules.size
                    val merged = RulesFile.merge(Store.rules.toList(), parsed)
                    Store.rules.clear()
                    Store.rules.addAll(merged)
                    Store.saveRules()
                    refreshRules()
                    refreshSettingsState()
                    // 只重算分组，不要用 refresh()：那会清空大单档案并进 20 秒预热盲窗
                    MonitorService.reload(this)
                    val added = merged.size - before
                    val skipped = parsed.size - added
                    toast(
                        buildString {
                            append("导入完成：新增 ").append(added).append(" 条")
                            if (skipped > 0) append("，跳过 ").append(skipped).append(" 条重复")
                            if (missing.isNotEmpty()) append("，补加 ").append(missing.size).append(" 个币种")
                        }
                    )
                }
            }

            REQ_IMPORT_LAB -> runOnIo {
                // 读满而不是只 read 一次：`read(char[])` 不保证读满，大测试集会静默截断
                val text = try {
                    (contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException("无法读取这个文件")).use { ins ->
                        ins.bufferedReader(Charsets.UTF_8).use { r ->
                            val cap = 512 * 1024
                            val buf = CharArray(cap + 1)
                            var n = 0
                            while (n < buf.size) {
                                val k = r.read(buf, n, buf.size - n)
                                if (k <= 0) break
                                n += k
                            }
                            if (n > cap) null else String(buf, 0, n)
                        }
                    }
                } catch (e: Exception) {
                    null
                }
                ui.post {
                    if (text == null) {
                        toast("读取失败，或文件超过 512 KB")
                    } else {
                        toast("当前版本不支持模型测试")
                    }
                }
            }

            REQ_IMPORT_BT_DATA -> runOnIo {
                // 读满而不是只 read 一次：大文件一次 read 会静默截断，回测样本会少一截却看不出来
                val text = try {
                    (contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException("无法读取这个文件")).use { ins ->
                        ins.bufferedReader(Charsets.UTF_8).use { r ->
                            val cap = 8 * 1024 * 1024
                            val buf = CharArray(cap + 1)
                            var n = 0
                            while (n < buf.size) {
                                val k = r.read(buf, n, buf.size - n)
                                if (k <= 0) break
                                n += k
                            }
                            if (n > cap) null else String(buf, 0, n)
                        }
                    }
                } catch (e: Exception) {
                    null
                }
                ui.post {
                    if (text == null) {
                        toast("读取失败，或文件超过 8 MB")
                    } else {
                        val page = secondBtPage
                        if (page == null) toast("回测页已关闭，请重新打开后再导入")
                        else page.onFileText(text, uri.lastPathSegment ?: "导入文件")
                    }
                }
            }
        }
    }

    /** 文件读写不要放主线程 */
    private fun runOnIo(block: () -> Unit) {
        Thread {
            try {
                block()
            } catch (e: Exception) {
                ui.post { toast("文件读写失败：${e.message ?: e.javaClass.simpleName}") }
            }
        }.start()
    }

    /**
     * 刷新顶部「收不到报警」提示条。
     *
     * 两种都会让报警变成只写历史、不出声不弹窗：
     *   1. 系统没给 POST_NOTIFICATIONS（Android 13 起）——还能弹授权框；
     *   2. 权限给了，但用户在系统里把币哨的通知整个关了——只能跳设置页。
     * 以前这两种情况都只在日志里降级，界面上毫无提示，用户会以为软件坏了。
     */
    private fun updatePermBanner() {
        if (!::tvPermBanner.isInitialized) return
        val noPerm = !hasNotifPermission()
        val turnedOff = !noPerm && notificationsTurnedOff()
        when {
            noPerm -> {
                tvPermBanner.text = "⚠ 通知权限未开启 · 报警不会响，点这里开启"
                tvPermBanner.visibility = View.VISIBLE
            }
            turnedOff -> {
                tvPermBanner.text = "⚠ 系统里已关闭币哨的通知 · 报警不会响，点这里去打开"
                tvPermBanner.visibility = View.VISIBLE
            }
            else -> tvPermBanner.visibility = View.GONE
        }
    }

    internal fun hasNotifPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * 权限给了但用户在系统里把币哨的通知整个关掉，也等于收不到报警。
     * 这种情况和「没给权限」的处理方式不同：权限请求弹不出来，只能跳系统设置。
     */
    internal fun notificationsTurnedOff(): Boolean = try {
        !androidx.core.app.NotificationManagerCompat.from(this).areNotificationsEnabled()
    } catch (e: Exception) {
        false
    }

    internal fun openAppNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                })
            } catch (e2: Exception) {
                toast("请手动到系统设置 → 通知 里开启")
            }
        }
    }

    internal fun requestNotifPermission() {
        if (!hasNotifPermission()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    internal fun requestIgnoreBattery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                toast("已关闭电池优化")
                return
            }
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (e2: Exception) {
                    toast("请手动到系统设置中允许后台运行")
                }
            }
        }
    }

    internal fun ensureServiceRunning() {
        if (MonitorService.running) return
        try {
            MonitorService.start(this)
            toast("监控已启动")
        } catch (e: Exception) {
            toast("启动失败：${e.message}")
        }
    }
}
