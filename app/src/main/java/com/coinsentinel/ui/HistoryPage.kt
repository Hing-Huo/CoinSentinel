package com.coinsentinel.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.MainActivity
import com.coinsentinel.R
import com.coinsentinel.data.AlertHistory
import com.coinsentinel.data.Fmt
import com.coinsentinel.data.HistoryExport
import com.coinsentinel.engine.AlertVerifier
import com.coinsentinel.engine.Backtest
import com.coinsentinel.net.KlineApi

/**
 * 告警历史页。
 *
 * 从 MainActivity 搬出来的独立模块：原来 MainActivity 一千五百多行，
 * 光历史页就占了一百七十行，混在一起改一处要读半天。
 *
 * 这里只负责「展示 + 筛选 + 复制 + 导出 + 清空」，数据读写仍走 AlertHistory。
 */
class HistoryPage(
    private val act: MainActivity,
    private val page: View
) {
    private data class Chip(val label: String, val kind: AlertHistory.Kind?)

    private var chipViews = ArrayList<Pair<Chip, TextView>>()
    private var kind: AlertHistory.Kind? = null
    private var symbol: String? = null

    /** 列表适配器。选择模式的状态都在它身上，这里只是引用 */
    private lateinit var listAdapter: HistoryAdapter

    /**
     * 文件 IO 执行器：导入/导出的读写都在这条单线程上跑。
     *
     * 用单线程而不是每次 new Thread：连点两次导出会并行写同一个
     * `cacheDir/history-export.csv`，后写完的覆盖先写完的，SAF 拿到的内容就对不上了。
     * 线程是 daemon 的，不阻止进程退出；HistoryPage 与 MainActivity 同生命周期，
     * 这里不做 shutdown（没有可挂的生命周期回调，留一条空闲线程的代价可以忽略）。
     */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "history-file-io").apply { isDaemon = true }
    }

    /** 当前详情对话框；再点开另一条时先关旧的，避免两个叠在一起 */
    private var detailDialog: AlertDialog? = null

    /**
     * 本次进程内的验证结果缓存（key = 时间|币种|类型）。
     *
     * 用户关掉详情再点开同一条时，没必要重新跑一遍网络请求；验证结果是「历史事实」，
     * 在同一进程生命周期内不会变化。不落盘：重启后重新验证才能反映最新数据覆盖情况。
     */
    private val verifyCache = HashMap<String, AlertVerifier.Result>()

    /**
     * 详情会话号（alive 守卫的载体）：每打开一次详情 +1。
     *
     * 归因 / 回看都是异步回包，回来时用户可能已经点了另一条，或者回到了列表。
     * 回包里比对会话号，旧会话的结果直接丢弃——否则前一条的归因会追加到新对话框上。
     * 只在主线程读写（后台线程只在 runOnUiThread 里做比较），所以不必 volatile。
     */
    private var detailSession = 0

    /**
     * 系统文件保存器（SAF）。
     *
     * 用 SAF 而不是自己拼路径：Android 10 起写公共目录要 MediaStore/权限，
     * 而 SAF 让用户自己选「存到哪」，既不需要任何存储权限，也不受分区存储限制。
     *
     * **MIME 用通配类型（星号斜杠星号），而不是 `text/csv`**：后者在部分文件提供方
     * （网盘、某些厂商文件管理器）没有注册，点导出会直接「无法保存」。
     * 文件名已经带 .csv，类型不必卡死；
     * 设置页的历史导出（MainActivity）早就是这个写法，两处必须一致。
     *
     * 必须在 Activity 初始化阶段注册（HistoryPage 在 onCreate 里构造，符合），
     * 不能等点击时再注册——配置变更后就收不到回传了。
     */
    private val createDoc = act.registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        val src = pendingFile
        pendingFile = null
        if (uri == null || src == null) {
            src?.delete()
            return@registerForActivityResult
        }
        // 读临时文件 + 写 SAF 目标都可能要几百 ms（网盘、SD 卡尤甚）。
        // 原来两件事都在主线程，导出瞬间界面整个僵住，现在整体挪到 IO 线程。
        io.execute {
            val ok = try {
                val bytes = src.readBytes()
                // openOutputStream 返回可空类型：返回 null 时写入被整个跳过，
                // 旧写法仍把 ok 置 true，弹「已导出」而实际是空文件。
                val os = act.contentResolver.openOutputStream(uri)
                    ?: throw java.io.IOException("无法写入这个位置")
                os.use { it.write(bytes) }
                true
            } catch (e: Exception) {
                false
            } finally {
                src.delete()
            }
            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                act.toast(if (ok) "已导出" else "导出失败，换个位置再试")
            }
        }
    }

    fun setup() {
        val rv = page.findViewById<RecyclerView>(R.id.rvHistory)
        rv.layoutManager = LinearLayoutManager(act)
        rv.itemAnimator = null
        val adapter = HistoryAdapter(
            onClick = { rec -> showDetail(rec) },
            onSelectionChanged = { renderHeader() },
            onRequestSelect = { rec -> beginSelect(rec) }
        )
        this.listAdapter = adapter
        act.historyAdapter = adapter
        rv.adapter = adapter

        page.findViewById<View>(R.id.btnHistoryBack).setOnClickListener {
            if (listAdapter.isSelecting()) endSelect() else act.selectTab(1)
        }
        page.findViewById<View>(R.id.btnHistoryClear).setOnClickListener { confirmClear() }
        page.findViewById<View>(R.id.btnSymbolFilter).setOnClickListener { showSymbolFilter() }
        page.findViewById<View>(R.id.btnHistoryCopy).setOnClickListener {
            // 选择模式下这个位置改成「全选」——只选当前筛选结果，不会把筛掉的也勾上
            if (listAdapter.isSelecting()) {
                listAdapter.selectAll()
                act.toast("已选 ${listAdapter.chosenCount()} 条")
            } else {
                copy()
            }
        }
        page.findViewById<View>(R.id.btnHistoryExport).setOnClickListener {
            if (listAdapter.isSelecting()) exportChosen() else showExportDialog()
        }

        buildChips()
        renderHeader()
    }

    /** 进入「勾选导出」模式 */
    private fun beginSelect(initial: AlertHistory.Rec? = null) {
        listAdapter.beginSelect(initial)
        renderHeader()
    }

    private fun endSelect() {
        listAdapter.endSelect()
        renderHeader()
    }

    /**
     * 顶部这一行随模式切换：正常态是「返回 / 复制 / 导出 / 清空」，
     * 选择态是「取消 / 全选 / 导出(N)」，清空按钮藏起来——选择过程里没有它的位置。
     */
    private fun renderHeader() {
        val back = page.findViewById<TextView>(R.id.btnHistoryBack)
        val title = page.findViewById<TextView>(R.id.tvHistoryTitle)
        val copy = page.findViewById<TextView>(R.id.btnHistoryCopy)
        val export = page.findViewById<TextView>(R.id.btnHistoryExport)
        val clear = page.findViewById<TextView>(R.id.btnHistoryClear)

        if (listAdapter.isSelecting()) {
            val n = listAdapter.chosenCount()
            back.text = "取消"
            title.text = if (n == 0) "选择要导出的记录" else "已选 $n 条"
            copy.text = "全选"
            export.text = if (n == 0) "导出" else "导出($n)"
            clear.visibility = View.GONE
        } else {
            back.text = "‹ 返回"
            title.text = "告警历史"
            copy.text = "复制"
            export.text = "导出"
            clear.visibility = View.VISIBLE
        }
    }

    fun show() {
        act.pageMarket.visibility = View.GONE
        act.pageAlerts.visibility = View.GONE
        if (act.isPageSettingsReady()) act.pageSettings.visibility = View.GONE
        page.visibility = View.VISIBLE
        refresh()
    }

    fun refresh() {
        val all = AlertHistory.all()
        // 清空或删币种后，原先选中的筛选条件可能已失效，回退到全部
        if (symbol != null && all.none { it.symbol == symbol }) symbol = null

        val shown = AlertHistory.filter(all, kind, symbol)
        act.historyAdapter.submit(shown)

        page.findViewById<TextView>(R.id.btnSymbolFilter).text = symbol ?: "全部币种"
        page.findViewById<TextView>(R.id.tvHistoryCount).text = when {
            all.isEmpty() -> ""
            else -> "共 ${shown.size} 条 · 全部 ${all.size} 条 · 今日 ${AlertHistory.todayCount()} 次"
        }

        val empty = page.findViewById<TextView>(R.id.tvEmptyHistory)
        empty.text = if (all.isEmpty()) {
            "还没有触发记录\n触发告警后会记在这里，最多保留 300 条"
        } else {
            "没有符合筛选条件的记录"
        }
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        page.findViewById<View>(R.id.rvHistory).visibility =
            if (shown.isEmpty()) View.GONE else View.VISIBLE

        // 选择模式下顶部计数必须重画：记录数变了，按钮上的「导出(N)」也要跟着对
        renderHeader()
    }

    /** 按类型筛选的 chip 行：全部 / 规则 / 系统 */
    private fun buildChips() {
        val row = page.findViewById<LinearLayout>(R.id.historyChips)
        row.removeAllViews()
        chipViews.clear()

        val defs = listOf(
            Chip("全部", null),
            Chip("规则", AlertHistory.Kind.RULE),
            Chip("系统", AlertHistory.Kind.SYSTEM)
        )
        for (d in defs) {
            val tv = TextView(act).apply {
                text = d.label
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(act.px(13), act.px(7), act.px(13), act.px(7))
                setOnClickListener {
                    kind = d.kind
                    styleChips()
                    dropSelectionOnFilterChange()
                    refresh()
                }
            }
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = act.px(8)
            row.addView(tv, lp)
            chipViews.add(d to tv)
        }
        styleChips()
    }

    private fun styleChips() {
        for ((def, tv) in chipViews) {
            val active = kind == def.kind
            tv.background = ContextCompat.getDrawable(
                act,
                if (active) R.drawable.bg_btn_gold else R.drawable.bg_chip
            )
            tv.setTextColor(if (active) Color.parseColor("#0B0E11") else act.C_DIM)
        }
    }

    /**
     * 导出入口。
     *
     * 先问「导哪些」，再让系统选「存哪」：
     * 用户在历史页通常已经筛过一轮（只看大单 / 只看某个币），
     * 直接导全部会把他刚筛掉的东西又塞回文件里。
     *
     * 三档粒度：手动勾选 / 当前筛选 / 全部。
     * 选项用 `sealed class` 承载而不是按下标反推——「有没有筛选结果」这类判断
     * 一旦掺进下标运算，加一项就会点错档（暂停菜单当年就是这么错的）。
     */
    private sealed class ExportScope {
        /** 手动勾选 */
        object Pick : ExportScope()
        data class Some(val recs: List<AlertHistory.Rec>, val label: String) : ExportScope()
    }

    private fun showExportDialog() {
        val all = AlertHistory.all()
        if (all.isEmpty()) {
            act.toast("没有可导出的记录")
            return
        }
        val shown = AlertHistory.filter(all, kind, symbol)

        val scopes = ArrayList<ExportScope>()
        scopes.add(ExportScope.Pick)
        if (shown.size != all.size && shown.isNotEmpty()) {
            scopes.add(ExportScope.Some(shown, "当前筛选结果（${shown.size} 条）"))
        }
        scopes.add(ExportScope.Some(all, "全部记录（${all.size} 条）"))

        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("导出为 CSV")
            .setItems(scopes.map { describe(it) }.toTypedArray()) { _, which ->
                when (val s = scopes[which]) {
                    is ExportScope.Pick -> beginSelect()
                    is ExportScope.Some -> export(s.recs)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun describe(s: ExportScope): String = when (s) {
        is ExportScope.Pick -> "手动勾选…（想要哪几条就选哪几条）"
        is ExportScope.Some -> s.label
    }

    /** 选择模式下点「导出(N)」 */
    private fun exportChosen() {
        val recs = listAdapter.chosenList()
        if (recs.isEmpty()) {
            act.toast("还没勾选任何记录")
            return
        }
        export(recs)
        endSelect()
    }

    /**
     * 筛选条件变了，就把勾选清掉。
     *
     * 另一种做法是「勾选跨筛选保留」，但那个体验很怪：在大单里勾了 3 条，
     * 切到「规则」后顶部还写着「已选 3 条」，列表里一个勾都看不见 ——
     * 用户第一反应是坏了。宁可少一个高级用法，也不要制造这种疑惑。
     */
    private fun dropSelectionOnFilterChange() {
        if (listAdapter.isSelecting() && listAdapter.chosenCount() > 0) {
            listAdapter.beginSelect(null)
            act.toast("筛选条件变了，已清空勾选")
        }
    }

    /** 交给系统保存器；写盘在 IO 线程做，回到主线程再拉起 SAF 选择器 */
    private fun export(recs: List<AlertHistory.Rec>) {
        if (recs.isEmpty()) {
            act.toast("没有可导出的记录")
            return
        }
        val text = HistoryExport.csv(recs)
        val name = HistoryExport.fileName(System.currentTimeMillis(), recs.size)
        io.execute {
            try {
                // 写进 cacheDir：数据量最多几百条，几 MB 以内，不占用户可见存储。
                // 几百 KB 的 writeText 放主线程在低端机上足够卡一下，所以走后台。
                val f = java.io.File(act.cacheDir, "history-export.csv")
                f.writeText(text, Charsets.UTF_8)
                act.runOnUiThread {
                    // launch 必须在主线程调；Activity 已经没了就别再拉起选择器
                    if (act.isFinishing || act.isDestroyed) {
                        f.delete()
                        return@runOnUiThread
                    }
                    pendingFile = f
                    createDoc.launch(name)
                }
            } catch (e: Exception) {
                act.runOnUiThread {
                    pendingFile?.delete()
                    pendingFile = null
                    act.toast("导出准备失败：${e.message}")
                }
            }
        }
    }

    private fun showSymbolFilter() {
        val symbols = AlertHistory.symbolsOf(AlertHistory.all())
        val items = ArrayList<String>(symbols.size + 1)
        items.add("全部币种")
        items.addAll(symbols)
        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("按币种筛选")
            .setItems(items.toTypedArray()) { _, which ->
                symbol = if (which == 0) null else items[which]
                dropSelectionOnFilterChange()
                refresh()
            }
            .show()
    }

    companion object {
        /**
         * 待写 CSV 的临时文件。
         *
         * 原来存在实例字段里：SAF 选择器一打开，Activity 可能被系统回收
         * （低内存 / 旋转 / 开发者选项"不保留活动"），回来时字段是 null，
         * 回调里直接 return —— 用户点了导出、选好了位置，**什么都没发生也没有提示**。
         * 落到 cacheDir 后，实例重建、甚至进程重建都能把这次导出做完。
         */
        @Volatile
        private var pendingFile: java.io.File? = null

        /**
         * 告警详情正文。
         *
         * 抽成纯函数是为了能单测：以前这里拼的只有标题，用户点开历史看不到
         * 「24h 涨跌 / 5 分钟动量 / 量能 / 持仓变化 / 距高低点 / 主动买占比」，
         * 而这些恰恰是判断这条告警该不该处理的依据。
         *
         * @param fmt 时间格式，测试里传固定时区以便断言；生产传 null 用默认
         */
        fun detailText(r: AlertHistory.Rec, fmt: java.text.SimpleDateFormat? = null): String {
            val f = fmt ?: java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()
            )
            return buildString {
                append("时间　").append(f.format(java.util.Date(r.at))).append("\n")
                append("币种　").append(r.symbol.ifEmpty { "--" }).append("\n")
                if (r.price > 0.0) append("价格　").append(Fmt.exact(r.price)).append("\n")
                // 新记录把通知正文整段存进了 note，第一行就是这条摘要，不重复显示
                if (r.detail.isNotEmpty() && r.note.isEmpty()) {
                    append("委托　").append(r.detail).append("\n")
                }
                // 大单要能看出这笔最后怎么了：撤了还是被吃了。
                append("类型　").append(r.kind.label).append("\n")
                append("\n")
                // 正文：新记录是完整上下文；旧记录只有标题，明确说明而不是留白让人以为坏了
                if (r.note.isNotEmpty()) {
                    append(r.note)
                } else {
                    append(r.title)
                    if (r.kind == AlertHistory.Kind.RULE) {
                        append("\n\n（这条是旧版本记录的，当时只存了标题，没有上下文）")
                    }
                }
            }
        }
    }

    /** 删除单条告警：二次确认后再删，删完刷新列表 */
    private fun confirmDeleteOne(r: AlertHistory.Rec) {
        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("删除这条告警？")
            .setMessage(r.symbol + " · " + r.title)
            .setPositiveButton("删除") { _, _ ->
                if (AlertHistory.delete(r)) {
                    refresh()
                    act.toast("已删除")
                } else {
                    act.toast("这条记录已经不存在")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 页面是否仍可安全更新 UI。
     *
     * 异步回包回来时，用户可能已经按返回键、切了底部 tab，或者 Activity 被系统回收。
     * 只判 `dialog.isShowing` 不够：页面切走后对话框仍可能留在屏幕上，而那份数据
     * 已经不该再往它身上写。`isDestroyed` 是 API 17+，本项目 minSdk 24，安全。
     */
    private fun isAlive(): Boolean =
        !act.isFinishing && !act.isDestroyed && page.visibility == View.VISIBLE

    /**
     * 告警详情：正文 + 「验证真实性」+ 回看 + 事件归因。
     *
     * 2026-11-23 从 `setMessage` 改成自定义视图：AlertDialog 最多只有三个操作按钮，
     * 关闭 / 导出这条 / 删除这条已经占满，验证入口只能作为正文内的独立按钮存在。
     * 列表点击 → 详情的入口、正文内容与原有三个操作均保持不变。
     */
    private fun showDetail(r: AlertHistory.Rec) {
        val msg = detailText(r)

        // 上一条详情还没关（快速连点两条）先关掉，两个对话框不许叠在一起
        detailDialog?.takeIf { it.isShowing }?.dismiss()
        val session = ++detailSession

        val content = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(act.px(16), act.px(8), act.px(16), act.px(14))
        }
        val tvBody = TextView(act).apply {
            text = msg
            textSize = 14f
            setTextColor(act.C_TEXT)
            setLineSpacing(act.px(3).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        content.addView(tvBody, LinearLayout.LayoutParams(-1, -2))

        // 验证区：分隔线 → 按钮 → 提示 → 结果卡片（默认隐藏）
        content.addView(
            View(act).apply { setBackgroundColor(Color.parseColor("#242A33")) },
            LinearLayout.LayoutParams(-1, act.px(1)).apply { topMargin = act.px(12) }
        )
        val btnVerify = TextView(act).apply {
            text = "🛡  验证真实性"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(act.C_GOLD)
            setBackgroundResource(R.drawable.bg_chip)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        content.addView(
            btnVerify,
            LinearLayout.LayoutParams(-1, act.px(42)).apply { topMargin = act.px(12) }
        )
        val tvVerifyHint = TextView(act).apply {
            text = "回查服务器历史行情，独立核对这条报警的量化条件"
            textSize = 10.5f
            setTextColor(act.C_FAINT)
            gravity = Gravity.CENTER
            setPadding(0, act.px(5), 0, 0)
        }
        content.addView(tvVerifyHint, LinearLayout.LayoutParams(-1, -2))

        val resultBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_card)
            setPadding(act.px(13), act.px(11), act.px(13), act.px(11))
        }
        val tvStatus = TextView(act).apply {
            textSize = 11.5f
            setTextColor(act.C_DIM)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val tvHeadline = TextView(act).apply {
            textSize = 14f
            setTextColor(act.C_TEXT)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, act.px(4), 0, 0)
        }
        val tvResult = TextView(act).apply {
            textSize = 12f
            setTextColor(act.C_DIM)
            setLineSpacing(act.px(3).toFloat(), 1f)
            setPadding(0, act.px(6), 0, 0)
            setTextIsSelectable(true)
        }
        resultBox.addView(tvStatus, LinearLayout.LayoutParams(-1, -2))
        resultBox.addView(tvHeadline, LinearLayout.LayoutParams(-1, -2))
        resultBox.addView(tvResult, LinearLayout.LayoutParams(-1, -2))
        content.addView(
            resultBox,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = act.px(10) }
        )

        val progress = ProgressBar(act).apply {
            visibility = View.GONE
            isIndeterminate = true
        }
        content.addView(
            progress,
            LinearLayout.LayoutParams(act.px(22), act.px(22)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = act.px(8)
            }
        )

        val scroll = ScrollView(act).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
        val holder = FrameLayout(act)
        val h = (act.resources.displayMetrics.heightPixels * 0.62f).toInt()
            .coerceIn(act.px(300), act.px(560))
        holder.addView(scroll, FrameLayout.LayoutParams(-1, h))

        val dialog = AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("告警详情")
            .setView(holder)
            .setPositiveButton("关闭", null)
            // 单条导出：用户既然点开了这一条，最可能就是只要这一条
            .setNeutralButton("导出这条") { _, _ -> export(listOf(r)) }
            // 单条删除：不用长按/左滑，避免与「勾选导出」和滚动冲突
            .setNegativeButton("删除这条") { _, _ -> confirmDeleteOne(r) }
            .create()
        detailDialog = dialog
        dialog.show()

        // ---------- 验证真实性 ----------
        val cacheKey = r.at.toString() + "|" + r.symbol + "|" + r.kind.name

        fun statusColor(status: AlertVerifier.Status): Int = when (status) {
            AlertVerifier.Status.PASSED -> act.C_DOWN
            AlertVerifier.Status.FAILED -> act.C_UP
            AlertVerifier.Status.UNCONFIRMED -> act.C_GOLD
            AlertVerifier.Status.ERROR -> act.C_DIM
        }

        fun revealResult() {
            // 正文可能很长，验证结果在正文下方；不滚动过去用户会以为按钮没反应
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }

        fun applyResult(res: AlertVerifier.Result) {
            resultBox.visibility = View.VISIBLE
            progress.visibility = View.GONE
            btnVerify.isEnabled = true
            btnVerify.text = "🛡  重新验证"
            tvStatus.text = res.statusLabel
            tvStatus.setTextColor(statusColor(res.status))
            tvHeadline.text = res.headline
            tvResult.text = res.detail
            revealResult()
        }

        fun showRunning() {
            resultBox.visibility = View.VISIBLE
            progress.visibility = View.VISIBLE
            btnVerify.isEnabled = false
            btnVerify.text = "验证中…"
            tvStatus.text = "验证中"
            tvStatus.setTextColor(act.C_DIM)
            tvHeadline.text = "正在核对独立行情数据…"
            tvResult.text = "将回查服务器 5m 持仓与价格序列，复核这条报警的量化条件。"
            revealResult()
        }

        verifyCache[cacheKey]?.let { applyResult(it) }

        btnVerify.setOnClickListener {
            if (!btnVerify.isEnabled) return@setOnClickListener
            showRunning()
            try {
                AlertVerifier.verify(r) { res ->
                    act.runOnUiThread {
                        // 与回看/归因同一套 alive 守卫：旧会话、页面已走、对话框已关 → 丢弃
                        if (session != detailSession || !isAlive() || !dialog.isShowing) {
                            return@runOnUiThread
                        }
                        // 网络类错误不缓存：下次点开重新请求，避免一次断网把结论钉死
                        if (res.status != AlertVerifier.Status.ERROR) {
                            verifyCache[cacheKey] = res
                        }
                        applyResult(res)
                        if (res.status == AlertVerifier.Status.ERROR) {
                            act.toast("验证未完成：${res.detail}")
                        }
                    }
                }
            } catch (e: Throwable) {
                // 防御性兜底：验证器自身异常绝不能让详情页卡在「验证中…」
                applyResult(
                    AlertVerifier.Result(
                        AlertVerifier.Status.ERROR,
                        "验证未完成 · 内部错误",
                        e.message ?: "验证过程出现未知异常"
                    )
                )
                act.toast("验证未完成：${e.message ?: "未知错误"}")
            }
        }

        // 正文由三段组成：正文 + 回看 + 归因。回看等网络、归因等后台查库，
        // 谁后回来都不能用「msg + 自己那段」重设 —— 否则会抹掉先回来的另一段，
        // 所以统一走 render() 按当前两段重新拼。
        var lookback = ""
        var attribution = ""
        val render: () -> Unit = {
            if (dialog.isShowing) tvBody.text = msg + lookback + attribution
        }

        // 归因放后台：EventAttribution.line → EventStore.aroundBlocking 内部
        // latch.await(200ms)，放在主线程就是「每点一次详情卡最多 200ms」。
        val worker = Thread {
            val suffix = try {
                EventAttribution.line(r.symbol, r.at).orEmpty()
            } catch (e: Throwable) {
                // 归因只是附加信息：查库超时/抛异常都按「没有可归因的事件」处理，不弹错误
                ""
            }
            if (suffix.isNotEmpty()) {
                act.runOnUiThread {
                    // alive 守卫：会话已被新详情顶掉 / 页面已切走 / 对话框已关 → 丢弃
                    if (session != detailSession || !isAlive() || !dialog.isShowing) {
                        return@runOnUiThread
                    }
                    attribution = suffix
                    render()
                }
            }
        }
        worker.name = "history-attribution"
        worker.isDaemon = true
        worker.start()

        // 规则告警补一段「之后怎么走了」，判断这条规则值不值得留。
        val canLookback = r.kind == AlertHistory.Kind.RULE
        if (!canLookback || r.price <= 0.0 || r.symbol.isEmpty()) return
        if (System.currentTimeMillis() - r.at < 5 * 60_000L) {
            lookback = "\n\n回看　触发不满 5 分钟，暂时算不出结果"
            render()
            return
        }
        lookback = "\n\n回看　取数中…"
        render()
        KlineApi.fetchAfter(r.symbol, r.at) { rows ->
            // 与归因同一套 alive 守卫：旧会话/页面已走/对话框已关，结果直接丢
            if (session != detailSession || !isAlive() || !dialog.isShowing) return@fetchAfter
            lookback = "\n\n" + outcomeText(r, rows)
            render()
        }
    }

    /**
     * 触发后 +5 / +30 分钟的涨跌。
     *
     * 基准：告警里记录的那一时刻价格（price 本身就是触发时的现价）。
     */
    private fun outcomeText(r: AlertHistory.Rec, rows: List<Backtest.Candle>): String {
        if (rows.isEmpty()) return "回看　取不到 K 线数据"
        val base = r.price
        if (base <= 0.0) return "回看　缺触发时的现价，无法计算"
        fun at(min: Int): Double? {
            val target = r.at + min * 60_000L
            val c = rows.lastOrNull { it.t <= target } ?: return null
            return (c.close - base) / base * 100.0
        }

        val a5 = at(5)
        val a30 = at(30)
        if (a5 == null && a30 == null) return "回看　还没来得及走到这个时间点"
        return buildString {
            append("回看（相对触发价）\n")
            append("　+5 分钟　").append(a5?.let { Fmt.pct(it) } ?: "—").append("\n")
            append("　+30 分钟　").append(a30?.let { Fmt.pct(it) } ?: "—").append("\n")
            val move = a30 ?: a5 ?: return@buildString
            append("　").append(
                when {
                    move >= 1.0 -> "→ 触发后继续走高，这条规则抓到了方向"
                    move <= -1.0 -> "→ 触发后反向回落，注意是不是假信号"
                    else -> "→ 之后基本横盘，阈值可能定得太松"
                }
            )
        }
    }

    private fun copy() {
        val shown = AlertHistory.filter(AlertHistory.all(), kind, symbol)
        if (shown.isEmpty()) {
            act.toast("没有可复制的记录")
            return
        }
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
        val sb = StringBuilder()
        for (r in shown) {
            sb.append(fmt.format(java.util.Date(r.at)))
                .append("　[").append(r.kind.label).append("]　")
                .append(r.symbol)
                .append("　").append(Fmt.exact(r.price)).append("\n")
            sb.append(r.title).append("\n")
            // 正文（通知原文）才是复盘依据：24h 涨跌 / 动量 / 量能 / 持仓 / 距高低点。
            // 原来只复制 title+detail，粘到记事本里跟历史详情对不上
            if (r.note.isNotEmpty()) sb.append(r.note).append("\n")
            if (r.detail.isNotEmpty()) sb.append(r.detail).append("\n")
            sb.append("\n")
        }
        try {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("coinsentinel-history", sb.toString().trim()))
            act.toast("已复制 ${shown.size} 条")
        } catch (e: Exception) {
            act.toast("复制失败")
        }
    }

    private fun confirmClear() {
        val n = AlertHistory.all().size
        if (n == 0) {
            act.toast("没有记录可清空")
            return
        }
        AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("清空告警历史")
            .setMessage("将删除全部 $n 条记录，不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                AlertHistory.clear()
                refresh()
                act.toast("已清空")
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
