package com.coinsentinel.oss.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * 本地告警历史。
 *
 * 保留最近 300 条（原先 50 条，大单监控一天就能刷满），重启不丢。
 * 每条记录带类型标签，便于按规则 / 大单 / 持仓量分开回看。
 *
 * 写盘做了合并：大单刷屏时一秒能来好几条，每条都把 300 条全量序列化一次太浪费。
 * 现在先改内存，800ms 内的新增合并成一次写；但最迟 5 秒一定落盘，
 * 避免进程被系统回收时丢掉一批记录。
 */
object AlertHistory {

    enum class Kind(val label: String) {
        RULE("规则"),
        /** 大额挂单（盘口上还没成交的限价墙）。v2.12.0 起与成交大单分开命名，避免两个「大单」混淆 */
        WALL("挂单"),
        /** 成交大单（主动买卖的真实大额成交，v2.12.0 新增） */
        TRADE("大单成交"),
        OI("持仓量"),
        SYSTEM("系统")
    }

    data class Rec(
        val at: Long,
        val symbol: String,
        val title: String,
        val price: Double,
        val kind: Kind = Kind.RULE,
        /** 一行摘要：大单报警用来记录「数量 / 金额 / 距现价」，规则类为空 */
        val detail: String = "",
        /**
         * 大单关联键（symbol|B/A|首报价位|首见时刻）。撤单后靠它找回这条记录并更新状态；
         * 非大单为空。
         *
         * 键里带首见时刻是为了区分"同一价位先后两笔互不相干的大单"——只按价位做键，
         * 后一笔的结局会把前一笔的历史状态一起改写。
         */
        val wallKey: String = "",
        /** 大单状态：[WALL_ALIVE] 还在挂 / [WALL_CANCELLED] 已撤销 / [WALL_FILLED] 已成交 / [WALL_GONE] 已消失（判不准） */
        val state: Int = WALL_ALIVE,
        /** 同一笔撤挂循环次数；0 表示没重挂过 */
        val churn: Int = 0,
        /**
         * 大单出现那一刻的现价（实时价格）。
         *
         * 大单的 [price] 存的是**挂单价**，不是现价。回看「之后价格怎么走」时拿
         * 挂单价当基准毫无意义——墙可能挂在离市价 5% 远的地方，那样一堵买单会显示成
         * 「触发后已跌 5%」，纯属误导。这个字段存触发那一刻的行情价。
         * 规则类告警的 price 本身就是现价，所以此字段留 0。
         * 放在参数末尾（带默认值）是为了不破坏既有按位置构造的调用。
         */
        val refPrice: Double = 0.0,
        /**
         * 通知正文原文（多行）。
         *
         * 通知里除了标题还有一整套上下文：24h 涨跌、5 分钟动量、量能倍数、持仓变化、
         * 距高低点、主动买占比；大单还有挂单金额/方向/存活时长；持仓量有 from→to 与解读。
         * 这些原来**只存在于通知里**，一划掉就永久消失，历史详情只剩一行标题——
         * 用户想复盘「当时到底是什么情况」根本看不到。这里原样落库。
         *
         * 旧记录没有这个字段，空串表示"当年没存"。
         * 放在参数末尾（带默认值）以免破坏既有按位置构造的调用。
         */
        val note: String = "",
        /**
         * 可验证的结构化事实（JSON 字符串）。
         *
         * 「验证真实性」不能靠解析标题里的自然语言——标题文案一改，验证就静默失效。
         * 报警产生时把可复核的原始参数一并落库：持仓类存 from→to / 窗口 / 口径，
         * 规则类存类型 / 阈值 / 方向 / 窗口，大单类存方向 / 价位 / 金额。
         *
         * 旧记录没有这个字段，空串表示"当年没存"；验证器会退回解析标题与正文，
         * 解析不出足够的量化条件时明确返回「无法确认」，绝不猜。
         * 放在参数末尾（带默认值）以兼容既有按位置构造的调用。
         */
        val verifyMeta: String = ""
    ) {
        /**
         * 详情页要显示的状态文案。
         *
         * 返回空表示"这条不该显示状态行"——非大单，或者**升级前落库的旧大单**
         * （没有 wallKey，本进程无从追踪它的去向）。旧记录一律不显示，
         * 否则存档里几十条陈年大单会齐刷刷标成"仍在挂单"，比不显示更误导。
         */
        fun wallStateText(): String = when {
            kind != Kind.WALL -> ""
            wallKey.isEmpty() -> ""
            state == WALL_CANCELLED -> "已撤销"
            state == WALL_FILLED -> "已成交"
            state == WALL_GONE -> "已消失"
            state == WALL_ALIVE -> "仍在挂单"
            else -> "未知"
        }

        /**
         * 回看（历史详情里「触发后 +5/+30 分钟涨跌」）用的基准价。
         *
         * 大单的 [price] 是挂单价，回看必须用 [refPrice]（出现那一刻的现价）；
         * 规则类告警的 [price] 本身就是触发时的现价。
         * 大单没存到现价（升级前落库的旧记录）时退回挂单价，至少还能算个数，
         * 但这类旧记录很少，且本身就已经带着「挂单价基准」的缺陷。
         */
        fun backtestBase(): Double = if (kind == Kind.WALL && refPrice > 0.0) refPrice else price
        fun toJson(): JSONObject = JSONObject().apply {
            put("at", at)
            put("symbol", symbol)
            put("title", title)
            put("price", price)
            if (refPrice > 0.0) put("refPrice", refPrice)
            put("kind", kind.name)
            put("detail", detail)
            if (note.isNotEmpty()) put("note", note)
            if (verifyMeta.isNotEmpty()) put("verifyMeta", verifyMeta)
            if (wallKey.isNotEmpty()) put("wallKey", wallKey)
            if (state != WALL_ALIVE) put("state", state)
            if (churn > 0) put("churn", churn)
        }

        companion object {
            /** 老版本记录没有 kind / detail 字段，按「规则」和空值兼容 */
            fun fromJson(o: JSONObject): Rec {
                val k = try {
                    Kind.valueOf(o.optString("kind", Kind.RULE.name))
                } catch (e: Exception) {
                    Kind.RULE
                }
                return Rec(
                    at = o.optLong("at"),
                    symbol = o.optString("symbol"),
                    title = o.optString("title"),
                    price = o.optDouble("price", 0.0),
                    refPrice = o.optDouble("refPrice", 0.0),
                    kind = k,
                    detail = o.optString("detail", ""),
                    note = o.optString("note", ""),
                    verifyMeta = o.optString("verifyMeta", ""),
                    wallKey = o.optString("wallKey", ""),
                    state = o.optInt("state", WALL_ALIVE),
                    churn = o.optInt("churn", 0)
                )
            }
        }
    }

    /** 大单状态：0 还在挂 / 1 已撤销 / 2 已成交 / 3 已消失（金额小或没行情，判不准） */
    const val WALL_ALIVE = 0
    const val WALL_CANCELLED = 1
    const val WALL_FILLED = 2
    const val WALL_GONE = 3

    internal const val MAX = 300

    /**
     * 大单最多占多少条，剩下的额度留给规则 / 持仓量 / 系统。
     *
     * 大单会刷屏（一天几十上百条），规则一天可能只有几条。不设上限的话，
     * 用户翻历史只能看到一片大单，想找「这条规则上次什么时候响的」翻不到。
     */
    internal const val MAX_WALL = 200

    /**
     * 成交大单最多占多少条。
     *
     * 成交大单比挂单更容易刷屏（8 个币 × 2 个方向 × 冷却 60 秒，理论上一分钟十几条）。
     * 不单独设配额的话，一次行情爆发就能把 300 条历史里所有的规则记录挤掉，
     * 用户回头想找「那条规则上次什么时候响的」已经翻不到了。
     */
    internal const val MAX_TRADE = 80
    private const val PREF = "coinsentinel"
    private const val KEY = "alert_history"

    /** 新增后合并多久再写盘 */
    private const val FLUSH_DELAY_MS = 800L
    /** 即便一直在刷屏，最多拖这么久也强制落盘一次 */
    private const val MAX_DEFER_MS = 5_000L

    private val list = ArrayList<Rec>()
    private var ctx: Context? = null

    @Volatile
    private var lastSaveAt = 0L

    private var flushHandler: Handler? = null

    /**
     * 写盘专用单线程。
     *
     * 序列化 300 条记录（含多行正文）是纯 CPU 开销，原来发生在调用方线程上：
     * `add` 来自 OkHttp/WebSocket 行情线程，`updateWall` 在深度流断线批量结算时
     * 会在主线程连续执行几十次全量序列化——「断线之后界面卡一下」正是这么来的。
     * 现在调用方只改内存，落盘统一投递到这里，主线程与网络线程都不再被 JSON 阻塞。
     */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "alert-history-io").apply { isDaemon = true }
    }

    /** 把一次落盘投递到 IO 线程（顺序由单线程保证） */
    private fun saveAsync() {
        io.execute {
            try {
                save()
            } catch (e: Exception) {
                // save 内部已兜异常；这里再兜一层，绝不能让 IO 线程带异常死掉
            }
        }
    }

    private val flushTask = Runnable { saveAsync() }

    fun init(c: Context) {
        ctx = c.applicationContext
        load()
        settleStaleWalls(System.currentTimeMillis())
        // 启动时收敛出的状态（仍在挂单 → 已消失）落一次盘：
        // 不写的话磁盘上永远是旧状态，每次启动都要重复收敛一遍
        saveAsync()
        lastSaveAt = System.currentTimeMillis()
    }

    @Synchronized
    fun add(rec: Rec) {
        list.add(0, rec)
        trim(list)

        val now = System.currentTimeMillis()
        if (now - lastSaveAt >= MAX_DEFER_MS) {
            // 已经拖到上限了，立刻（异步）落盘：不能把一批记录全押在进程存活上
            lastSaveAt = now
            saveAsync()
        } else {
            scheduleSave()
        }
    }

    /**
     * 裁剪到容量上限。
     *
     * 顺序很关键：**先削大单，再按总容量削其他类型**。
     * 反过来（先按总容量 FIFO）会把最旧的**规则**记录删掉、大单全都留着 ——
     * 那正是要解决的问题：大单一天几十上百条，规则一天只有几条。
     *
     * 两个上限都要满足：
     * 1. 大单 ≤ [MAX_WALL]；
     * 2. 总量 ≤ [MAX]；大单削完还不够时，才从最旧的其他记录里继续削。
     */
    internal fun trim(records: MutableList<Rec>) {
        val wallCount = records.count { it.kind == Kind.WALL }
        val tradeCount = records.count { it.kind == Kind.TRADE }
        if (records.size <= MAX && wallCount <= MAX_WALL && tradeCount <= MAX_TRADE) return

        val keep = BooleanArray(records.size) { true }
        var walls = wallCount
        var trades = tradeCount
        var total = records.size

        // 第一轮：只削两类「会刷屏」的记录（队尾最旧），各自削到配额就停。
        // 判据不能写成 `walls > MAX_WALL || total > MAX`：total 超限时它会继续删大单，
        // 一路把大单削穿配额，再拿规则记录补足总量 —— 实测「394 条记录 / 181 条大单」
        // 裁完只剩 87 条大单，与注释写的「先削到配额」正好相反。
        var i = records.size - 1
        while (i >= 0 && (walls > MAX_WALL || trades > MAX_TRADE)) {
            val k = records[i].kind
            if (k == Kind.WALL && walls > MAX_WALL) {
                keep[i] = false
                walls--
                total--
            } else if (k == Kind.TRADE && trades > MAX_TRADE) {
                keep[i] = false
                trades--
                total--
            }
            i--
        }

        // 第二轮：两类刷屏记录都削到配额了还超总量，只能从最旧的其他记录继续削
        i = records.size - 1
        while (i >= 0 && total > MAX) {
            if (keep[i]) {
                keep[i] = false
                total--
            }
            i--
        }

        // 原地压缩，保持原有顺序
        var w = 0
        for (r in records.indices) {
            if (keep[r]) {
                records[w] = records[r]
                w++
            }
        }
        while (records.size > w) records.removeAt(records.size - 1)
    }

    /**
     * 更新某笔大单的状态（撤单 / 成交 / 重挂次数）。
     *
     * 同键的**所有**记录一起改：同一堵墙在历史里可能留下多条（首报 + "已挂 3 小时"
     * 这类里程碑），只改最新的那条会让另一条永远显示"仍在挂单"，用户点开就自相矛盾。
     *
     * @return 是否真的改动了（值都没变返回 false，不触发写盘）
     */
    @Synchronized
    fun updateWall(wallKey: String, state: Int, churn: Int = -1): Boolean {
        if (wallKey.isEmpty()) return false
        var changed = false
        for (i in list.indices) {
            val old = list[i]
            if (old.kind != Kind.WALL || old.wallKey != wallKey) continue
            // 「已成交」是终态：这堵墙被吃掉之后同价位同量又挂出一笔，那是**新的一笔**，
            // 不该把已经结案的那条翻回"仍在挂单"——用户翻历史会以为自己记错了
            if (old.state == WALL_FILLED) continue
            val newChurn = if (churn >= 0) churn else old.churn
            if (old.state == state && old.churn == newChurn) continue
            list[i] = old.copy(state = state, churn = newChurn)
            changed = true
        }
        // 状态更新走 800ms 合并写盘。原来每次都同步 save()：深度流断线时
        // WallTracker 会把几十堵活跃墙批量标 GONE，6 秒后每个探针各调一次
        // updateWall，等于在主线程连续做几十次 300 条全量序列化——
        // 用户看到的正是「断线之后界面卡一下」。
        // 取舍：合并窗口内进程恰好被回收，这一批状态更新会丢；下次启动
        // settleStaleWalls 会把「仍在挂单」统一收敛成「已消失」，
        // 最坏后果是撤销/成交的区分退化为「已消失」，换来的是不再卡顿。
        if (changed) scheduleSave()
        return changed
    }

    /**
     * 把"本进程追不动"的旧大单收尾。
     *
     * 大单状态只有本进程的 WallTracker 能回写。App 一重启，上一轮还挂着的墙
     * 就再也收不到 GONE 回调了，那条记录会永远停在「仍在挂单」——用户翻到三个月前的
     * 大单，看到它"还在挂"，纯属误导。启动时统一收敛成「已消失」（我们确实不知道）。
     */
    @Synchronized
    private fun settleStaleWalls(now: Long) {
        for (i in list.indices) {
            val r = list[i]
            if (r.kind != Kind.WALL || r.state != WALL_ALIVE) continue
            if (r.wallKey.isEmpty() || r.at >= now) continue
            list[i] = r.copy(state = WALL_GONE)
        }
    }

    /**
     * 停止大单监控（或服务即将结束）时调用：本进程再也追不到这些墙了，统一结案。
     *
     * 不结案的话，用户关掉开关后翻历史，看到的还是「仍在挂单」——
     * 那堵墙可能几小时前就撤了，只是没人再告诉 App。
     */
    @Synchronized
    fun settleAliveWalls() {
        val alive = list.count { it.kind == Kind.WALL && it.state == WALL_ALIVE && it.wallKey.isNotEmpty() }
        if (alive == 0) return
        settleStaleWalls(Long.MAX_VALUE)
        save()
    }

    /** 合并写盘：连续到来时只有最后一次会真正触发（需在主线程或已有 Looper 的环境） */
    private fun scheduleSave() {
        // 单测里没有 Context，直接跳过；生产环境 ctx 一定不为 null
        if (ctx == null) return
        val h = flushHandler ?: try {
            Handler(Looper.getMainLooper())
        } catch (e: Exception) {
            null
        }
        if (h == null) {
            // 没有 Looper 可用（极端情况）：退化为异步写，宁可慢也不能丢
            saveAsync()
            return
        }
        flushHandler = h
        h.removeCallbacks(flushTask)
        h.postDelayed(flushTask, FLUSH_DELAY_MS)
    }

    /**
     * 立刻把未落盘的记录写掉（投递到 IO 线程，不等完成）。
     * App 退到后台、服务停止、清空历史这些时刻调用，避免合并窗口内被杀进程丢数据。
     */
    @Synchronized
    fun flushNow() {
        flushHandler?.removeCallbacks(flushTask)
        saveAsync()
        lastSaveAt = System.currentTimeMillis()
    }

    @Synchronized
    fun all(): List<Rec> = ArrayList(list)

    @Synchronized
    fun clear() {
        list.clear()
        // 清空必须立刻生效，不能延迟——用户点了清空转身就退出 App
        flushHandler?.removeCallbacks(flushTask)
        saveAsync()
        lastSaveAt = System.currentTimeMillis()
    }

    /**
     * 删除单条记录（用户在详情里点「删除这条」）。
     *
     * 匹配口径用「时间 + 币种 + 类型」：Rec 没有全局 id，同一时刻同一币种
     * 同一类型不可能有两条（报警是去重的），所以这三项足以唯一定位。
     * 删除后立刻落盘，行为与 [clear] 一致。
     */
    @Synchronized
    fun delete(rec: Rec): Boolean {
        val removed = list.removeAll { it.at == rec.at && it.symbol == rec.symbol && it.kind == rec.kind }
        if (!removed) return false
        flushHandler?.removeCallbacks(flushTask)
        saveAsync()
        lastSaveAt = System.currentTimeMillis()
        return true
    }

    @Synchronized
    fun todayCount(): Int {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        return list.count { it.at >= start }
    }

    /**
     * 按类型 / 币种筛选。纯函数，不碰存储，方便单测。
     * kind、symbol 传 null 表示不限。
     */
    fun filter(src: List<Rec>, kind: Kind?, symbol: String?): List<Rec> {
        if (kind == null && symbol == null) return src
        return src.filter { r ->
            (kind == null || r.kind == kind) && (symbol == null || r.symbol == symbol)
        }
    }

    /** 历史里出现过的币种，按最近出现顺序去重 */
    fun symbolsOf(src: List<Rec>): List<String> =
        src.map { it.symbol }.filter { it.isNotEmpty() }.distinct()

    fun countOf(src: List<Rec>, kind: Kind): Int = src.count { it.kind == kind }

    private fun load() {
        try {
            val sp = ctx?.getSharedPreferences(PREF, Context.MODE_PRIVATE) ?: return
            val s = sp.getString(KEY, "") ?: return
            if (s.isEmpty()) return
            val arr = JSONArray(s)
            list.clear()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(Rec.fromJson(o))
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun save() {
        try {
            val sp = ctx?.getSharedPreferences(PREF, Context.MODE_PRIVATE) ?: return
            // 先拍快照再序列化：add() 来自网络线程，直接遍历 list 可能抛
            // ConcurrentModificationException，而异常会被下面的 catch 吞掉 —— 表现为这一轮历史静默不落盘
            val snap = synchronized(this) { ArrayList(list) }
            val arr = JSONArray()
            for (r in snap) arr.put(r.toJson())
            sp.edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) {
            // ignore
        }
    }
}