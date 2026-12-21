package com.coinsentinel.engine

import com.coinsentinel.data.AlertRule
import com.coinsentinel.data.BarWindow
import com.coinsentinel.data.ExtraCond
import com.coinsentinel.data.LinkCond
import com.coinsentinel.data.RuleType
import com.coinsentinel.data.Store
import com.coinsentinel.data.Ticker
import com.coinsentinel.engine.strategy.MarketView
import com.coinsentinel.engine.strategy.StrategyRegistry
import com.coinsentinel.net.FundingApi
import com.coinsentinel.service.TickerBus
import java.util.ArrayDeque

/**
 * 规则引擎：维护价…成交量历史、判断穿越、处…armed 状态、冷却、重复提醒…
 * 生效时段、附加条件与联动条件…
 */
class RuleEngine {
    /**
     * 量能倍数的分母下限（USDT / 单个窗口）…
     *
     * 低于这个量说明「平时」几乎没有成交，比值没有意义…
     * 不设下限时实测出现过 60,157×，用户完全无法据此判断…
     */
    private val MIN_BASE_QV = 50.0


    companion object {
        /**
         * 价格历史保留时长。
         *
         * 2026-11-05 从 35 分钟延长到 65 分钟：放量窗口提到 10 分钟（600 秒）后，
         * `volumeSurgeRatio` 的基线要取「前 5 个等长窗口」，也就是 600 + 3000 = 60 分钟前。
         * 队列只留 65 分钟的话 `q.first().ts > baseFrom` 恒成立，函数直接返回 0，
         * 界面上就是「放量永远不触发」——比阈值定高更难查。
         *
         * 注意区分两件事：
         *  - 这个常量是**本地报价队列**的长度，决定能回溯多久
         *  - [com.coinsentinel.data.RuleWindow.TICK_HISTORY_SEC] 是**规则窗口**的上限（仍是 35 分钟），
         *    也就是 CHANGE / 插针这类规则用户最多能设多长。两者不联动：
         *    队列变长不会让用户忽然能设 1 小时的涨跌幅窗口。
         *
         * 内存代价：每币点数约 1.86 倍（35→65 分钟），8 币量级仍是几百 KB。
         */
        const val HISTORY_WINDOW_SEC = 65 * 60

        /**
         * 穿越类规则重新装填所需…*最小回退幅度**（占阈值的比例）…
         *
         * 0.15% 这个数是从「阈值设得越准越吵」反推的：BTC 80000 对应 120 USDT…
         * 山寨…0.5 对应 0.00075，两个量级都刚好盖过正常报价抖动，又不至于漏掉真回撤…
         * 调大会漏报（价格小幅回落又冲上去不再提醒），调小则回到抖动噪音…
         */
        const val CROSS_REARM_PCT = 0.0015
    }

    /** 一个采样点。带…quoteVolume 是为了算「量能倍数」—…4h 累计成交额只能靠差分 */
    private data class Pt(val ts: Long, val price: Double, val qv: Double)

    /**
     * 从队尾往前找第一…`ts >= target` 的点…
     *
     * 队列按时间升序（`onTicker` 会丢弃时间回退的点），所以「窗口内第一个点…
     * 从尾部倒着找就…O(窗口内点…，而不是从头扫 O(35 分钟全部点数)…
     *
     * 这个差别不小：每笔行情都要给每条规则算一次窗口，8 …× 3 ……× 每条规则…
     * 从头扫是 2100 个点起，倒着扫对一…60 秒窗口只…60 个点…
     */
    private fun ArrayDeque<Pt>.firstAtOrAfter(target: Long): Pt? {
        var hit: Pt? = null
        val it = descendingIterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.ts < target) break
            hit = p
        }
        return hit
    }

    private val history = HashMap<String, ArrayDeque<Pt>>()

    /** 30 分钟量能基线 + 余量；再长的历史对报警没有意…*/
    private val MAX_KEEP_MS = HISTORY_WINDOW_SEC * 1000L
    /** 联动币行情超过这么久没更新，就当…没有数据"放行 */
    private val LINK_TTL_MS = 120_000L

    fun resetSymbol(symbol: String) {
        synchronized(this) { history.remove(symbol.uppercase()) }
    }

    fun resetAll() {
        synchronized(this) { history.clear() }
    }

    /**
     * 展示用的「距触发」读数：当前值离阈值还差多少。
     *
     * 刻意做成只读：不改 armed、不碰 lastFireAt、不写历史。它会被每条规则每个 tick
     * 调一次（24 条规则 × 每秒），任何副作用都会把告警状态搅乱。
     *
     * 口径复用判定层的同一批函数（[changePctOver] / [volumeSurgeRatio]），
     * 不在这里另算一遍——两边一旦分叉，界面就会给出「差 0.1%」却永远不响的假象。
     *
     * 只覆盖穿越/涨跌/放量三类。唐奇安要收盘柱、插针看振幅、极值看 24h 高低点，
     * 口径不同且更容易给出误导性的数，先不做。
     */
    @Synchronized
    fun progress(r: AlertRule, t: Ticker): RuleProgress.Info? {
        if (!r.enabled) return null
        val key = r.symbol.uppercase()
        val q = history[key] ?: return null
        if (q.isEmpty()) return null
        // 与 onTicker 的窗口终点同口径：时钟回拨时仍以队列里最新的行情为准
        val winNow = maxOf(t.ts, q.last().ts)
        return when (r.type) {
            RuleType.CROSS -> RuleProgress.cross(t.price, r.dir, r.threshold)

            RuleType.CHANGE -> {
                val v = if (r.windowSec >= RuleType.DAY_SEC) {
                    t.changePercent
                } else {
                    changePctOver(key, r.windowSec, t.price, winNow)
                }
                RuleProgress.change(v, r.dir, r.threshold)
            }

            RuleType.VOLUME_SURGE -> {
                RuleProgress.surge(
                    volumeSurgeRatio(key, r.windowSec, winNow),
                    changePctOver(key, r.windowSec, t.price, winNow),
                    r.threshold
                )
            }

            else -> null
        }
    }

    /**
     * 接收一…ticker，返回本次需要触发的规则（已更新 armed / lastFireAt 状态）…
     *
     * [hourOfDay] 只给单测用；生产环境按本地时间取当前小时…
     *
     * 注意：调用方来自多个 OkHttp / WebSocket 线程（现货批量、合约批量、深度流），
     * …history 是普…HashMap，必须整体加锁——否则并…put 可能损坏哈希表，
     * 表现为行情时有时无、规则偶发不触发…
     */
    @Synchronized
    fun onTicker(
        t: Ticker,
        rules: List<AlertRule>,
        hourOfDay: Int = AlertSchedule.hourOf(System.currentTimeMillis())
    ): List<AlertRule> {
        // 非有限/非正的价格一律不处理，也不进历史队列。
        // 让它进队列的后果比「这一拍不判」严重得多：NaN 会留在队里 65 分钟，
        // 之后所有窗口都以它为基准，`base <= 0` 对 NaN 是 false（NaN 的比较恒 false），
        // 于是涨跌幅、振幅、放量全部变成 NaN，规则静默失效且没有任何日志。
        if (!t.price.isFinite() || t.price <= 0.0) return emptyList()
        val key = t.symbol.uppercase()
        val q = history.getOrPut(key) { ArrayDeque() }
        if (q.isNotEmpty() && q.last().ts == t.ts && q.last().price == t.price) {
            // 同一时刻重复数据，跳过写入但仍继续判…
        } else if (q.isNotEmpty() && t.ts < q.last().ts) {
            // 时间戳回退：REST …WS 双通道并存时两路的行情时间戳可能差几百毫秒…
            // 晚到…REST 数据带着更早…ts 就会插到队尾…
            //
            // 而所有窗口计算都…*…ts 升序线性扫…*的：
            //   windowChangePct 取「第一…p.ts >= from」当基准…
            //   volumeSurgeRatio …qvAt 也靠这个扫描…
            //   并且它还…q.last().qv 当作「现在」…
            // 一旦队列被插乱，基准点会错位——表现为急涨急跌/放量的数字忽大忽小，
            // 甚至把早已过去的行情算进当前窗口…
            //
            // 丢弃这个点，…*继续判定**：当前价格对穿越类规则仍然有效…
        } else {
            // 成交额也可能是 NaN/Infinity（解析失败的数据源）。
            //
            // 以前存 0.0，但这个 0 会在队列里留满 65 分钟：期间任何
            // `recent = qvNow - qvShort` 都取到负号，volumeSurgeRatio 直接返回 0，
            // 放量规则静默哑火一小时——不崩、不报错、只是再也不提醒，最难查。
            //
            // 24h 累计成交额是单调递增的，沿用上一个有效值最安全：这一拍的
            // 差分变成 0（等价于「这一拍没成交」），不会污染后面的窗口。
            val qv = if (t.quoteVolume.isFinite()) {
                t.quoteVolume
            } else {
                q.lastOrNull()?.qv ?: 0.0
            }
            q.addLast(Pt(t.ts, t.price, qv))
        }
        // 裁剪基准必须用**队列自己的最新时间**，不能用这一拍的 t.ts。
        // 系统时钟往前跳时 t.ts 突然变大，cutoff 跟着变大，会把整个队列清空；
        // 之后所有窗口都取不到基准，规则集体失效。正常路径下 q.last().ts == t.ts，
        // 与原来的行为完全一致；只有时钟异常时才体现差别。
        val cutoff = (q.lastOrNull()?.ts ?: t.ts) - MAX_KEEP_MS
        while (q.isNotEmpty() && q.first().ts < cutoff) q.removeFirst()

        // 窗口终点取「队列里真实最大的 ts」，不能用回拨后的 t.ts。
        //
        // 上面把时间戳回退的点丢掉了（不入队），但队列里全是**比这一拍更新**的行情。
        // 如果拿回拨后的 t.ts 当窗口终点，`now - 60s` 会落到队首之前，
        // firstAtOrAfter 直接返回队首（最多 65 分钟前的那个价），
        // 于是把一段长趋势算成「60 秒急涨 1.63%」，凭空多报一条。
        //
        // 反过来用 maxOf 是安全的：正常路径上 t.ts 已经入队，两者相等；
        // 只有「这一拍被判定为回退」时才会取队列最新时刻，
        // 而那时正是需要沿用最近行情、而不是退回过去的场景。
        val winNow = if (q.isEmpty()) t.ts else maxOf(t.ts, q.last().ts)

        val fired = ArrayList<AlertRule>(2)
        val now = System.currentTimeMillis()

        for (r in rules) {
            if (!r.enabled) continue
            if (!r.symbol.equals(key, ignoreCase = true)) continue
            // 生效时段：不在窗口内的规则直接跳过，不消…armed 也不更新 lastFireAt
            if (!AlertSchedule.inWindow(hourOfDay, r.activeFromHour, r.activeToHour)) continue

            // 重复提醒模式下用 repeatMin 当节流，否则沿用规则自己的冷却。
            // 「插针冷却至少一个窗口」这类类型私有的规则由策略自己加，不再堆在这里。
            val baseGap = if (r.repeatMin > 0) r.repeatMin * 60_000L else r.cooldownSec * 1000L
            val strat = StrategyRegistry.of(r.type)
            val gap = strat.gapMs(r, baseGap)
            // 时钟回拨保护：系统时间被往回改过时 lastFireAt 会落到「未来」，
            // 继续按它算冷却会让规则静默失效好几分钟。检测到就清掉，让它重新生效
            if (r.lastFireAt - now > 5_000L) r.lastFireAt = 0L
            // 冷却期只是「不允许再推」，不能直接 continue：
            // 那样价格在冷却期里回退又上穿时，armed 不会重新装填，规则就永久哑火了
            val canFire = now - r.lastFireAt >= gap

            // repeatMin > 0：只要还在阈值外，到点就再提一次，不再依赖 armed
            val repeat = r.repeatMin > 0

            // 事件型（放量/插针）**没有 armed 语义**：它们只靠冷却限流。
            // 这里必须问策略而不是一律判 armed——mark() 会把 armed 置 false，
            // 而事件型没有任何分支会把它置回 true，误用一次就永久哑火
            // （v2.3.21 统一分发时正是这么回归的）。
            val needsArmed = strat.usesArmed

            // 唯一的分发点：类型的判定差异全部在策略里，引擎只负责
            // 「能不能推」（冷却/重复/附加条件/联动）和「要不要重新装填」
            val v = strat.evaluate(view.bind(t, key, winNow), r)
            if (v.hit && canFire && (repeat || !needsArmed || r.armed) &&
                extraMet(t, r) && linkMet(r)
            ) {
                // 按柱判定的策略把「已判过这根柱」交给引擎落地：
                // 只有真的推出去才记账，被冷却/附加条件挡下的那次不消耗这根柱，
                // 条件在几秒后满足时还能补报（见 Verdict.barTs）
                mark(r, now, fired, killArmed = needsArmed, barTs = v.barTs)
            } else if (!v.hit && v.rearm && !r.armed) {
                r.armed = true
            }
        }
        return fired
    }

    /**
     * 当前 tick 的只读视图。整体复用同一个实例：`onTicker` 是同步方法，
     * 一次调用内不会并发，也没有地方会把它缓存下来。
     */
    private val view = View()

    private inner class View : MarketView {
        private var tick: Ticker? = null
        private var key: String = ""
        private var now: Long = 0L

        fun bind(t: Ticker, symbolKey: String, nowMs: Long): View {
            tick = t
            key = symbolKey
            now = nowMs
            return this
        }

        override val price: Double get() = tick?.price ?: 0.0
        override val ts: Long get() = tick?.ts ?: 0L
        override val changePercent: Double get() = tick?.changePercent ?: 0.0
        override val high24h: Double get() = tick?.high ?: 0.0
        override val low24h: Double get() = tick?.low ?: 0.0
        override val takerBuyRatio: Double get() = tick?.takerBuyRatio ?: 0.0

        override fun changePct(windowSec: Int): Double {
            val cur = tick ?: return 0.0
            // 24h 直接用行情源自带的累计值：本地队列只留 65 分钟，算不出跨日涨跌
            return if (windowSec >= RuleType.DAY_SEC) {
                cur.changePercent
            } else {
                windowChangePct(key, windowSec, cur.price, now)
            }
        }

        override fun amplitudePct(windowSec: Int): Double =
            windowAmplitudePct(key, windowSec, now)

        override fun volumeSurgeRatio(windowSec: Int): Double =
            this@RuleEngine.volumeSurgeRatio(key, windowSec, now)

        override fun barsClosed(count: Int): List<BarWindow.Bar>? =
            BarWindow.recent(key, count)
    }

    private fun mark(
        r: AlertRule,
        now: Long,
        fired: MutableList<AlertRule>,
        killArmed: Boolean = true,
        barTs: Long = 0L
    ) {
        // 事件型规则不参与 armed 语义，保持 true（列表里也就不会显示
        // 「待回落后重新装填」这种对它们没有意义的文案）
        r.armed = !killArmed
        r.lastFireAt = now
        // 只在真正推送后记账：被挡下的那一次不消耗柱子
        if (barTs > r.lastBarTs) r.lastBarTs = barTs
        fired.add(r)
    }

    /**
     * 附加条件是否满足…
     *
     * 资金费率等条件取不到数据时**放行**而不是拦住报警。
     */
    private fun extraMet(t: Ticker, r: AlertRule): Boolean {
        val v = r.extraValue
        val up = r.extraDir >= 0
        return when (r.extra) {
            ExtraCond.NONE -> true
            ExtraCond.PRICE_ABOVE -> t.price >= v
            ExtraCond.PRICE_BELOW -> t.price <= v && t.price > 0.0
            ExtraCond.CHANGE -> if (up) t.changePercent >= v else t.changePercent <= -v
            ExtraCond.FUNDING -> {
                // 费率拿不到时放行：告警类应用漏报比多报更危险
                val rate = FundingApi.get(t.symbol)?.ratePct ?: return true
                if (up) rate >= v else rate <= -v
            }
        }
    }

    /**
     * 联动条件：另一个币种此刻是否也处在预期状态…
     *
     * 联动币不在监控列表、或还没收到过行情时**放行**——理由同附加条件…
     * 不能因为「另一个币暂时没数据」把主报警吞掉…
     */
    private fun linkMet(r: AlertRule): Boolean {
        if (r.linkCond == LinkCond.NONE || r.linkSymbol.isBlank()) return true
        val other = TickerBus.prices[r.linkSymbol.uppercase()] ?: return true
        if (other.price <= 0.0) return true
        // 联动币行情太旧（被移出监…/ 该腿断流）时不能拿它当判据，
        // 否则条件可能长期恒假，把主规则永久拦…
        if (System.currentTimeMillis() - other.ts > LINK_TTL_MS) return true
        val v = r.linkValue
        return when (r.linkCond) {
            LinkCond.NONE -> true
            LinkCond.CHANGE_UP -> other.changePercent >= v
            LinkCond.CHANGE_DOWN -> other.changePercent <= -v
            LinkCond.PRICE_ABOVE -> other.price >= v
            LinkCond.PRICE_BELOW -> other.price <= v
            // 历史不足…changePctOver 返回 NaN，…NaN 比较恒为 false…
            // 会把报警直接拦死，所以这里按「数据不足放行」处理（与附加条件同口径…
            LinkCond.SPIKE_UP -> {
                val p = changePctOver(r.linkSymbol, 900, other.price, other.ts)
                p.isNaN() || p >= v
            }
            LinkCond.SPIKE_DOWN -> {
                val p = changePctOver(r.linkSymbol, 900, other.price, other.ts)
                p.isNaN() || p <= -v
            }
        }
    }

    /**
     * 返回 windowSec 秒内相对最早价格的变化百分比（正为涨，负为跌）…
     * now 统一用行情时间戳 t.ts，与 history 队列同源，避免系统时钟与行情时间不一致导致窗口算错…
     *
     * **取舍：历史不足一个完整窗口时，用「窗口内最早那个点」当基准，照常判定…*
     * 换句话说，刚启动 / 刚加币时只有 10 秒数据，10 秒涨 2% 也会按…0 秒内急涨 2%」报出来…
     * 这是有意的：告警类应用漏报比多报危险得多（同 `extraMet` 的处理）…
     * 用户刚加完币最需要的恰恰是别错过第一波行情…
     * 曾经试过加「历史未覆盖窗口就返…0」的守卫，被
     * `窗口计算用行情时间戳而不是系统时钟_旧行情不会误判` 等用例挡下来了—…
     * 那个守卫会让加币后的第一分钟完全不报警…
     */
    private fun windowChangePct(symbol: String, windowSec: Int, current: Double, now: Long): Double {
        val q = history[symbol] ?: return 0.0
        if (q.size < 2) return 0.0
        val base = q.firstAtOrAfter(now - windowSec * 1000L)?.price ?: return 0.0
        if (base <= 0.0) return 0.0
        return (current - base) / base * 100.0
    }

    /**
     * 窗口内振幅（%）：最高价与最低价之差相对最低价…
     *
     * …[windowChangePct] 的差别是**不看首尾**。急跌 1% 又拉回来…
     * 首尾几乎没变，但振幅是实打实…1%——插针就藏在这种形态里…
     *
     * 数据不足（窗口内不到 2 个点）返…0，不误报…
     */
    private fun windowAmplitudePct(symbol: String, windowSec: Int, now: Long): Double {
        val q = history[symbol] ?: return 0.0
        if (q.size < 2) return 0.0
        val from = now - windowSec * 1000L
        var hi = 0.0
        var lo = Double.MAX_VALUE
        var n = 0
        // 倒着扫到窗口外就停：窗口 30 分钟时只…30 分钟的点…
        // 不是每次都把 65 分钟的队列从头翻一…
        val it = q.descendingIterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.ts < from) break
            if (p.price <= 0.0) continue
            if (p.price > hi) hi = p.price
            if (p.price < lo) lo = p.price
            n++
        }
        if (n < 2 || lo == Double.MAX_VALUE || lo <= 0.0) return 0.0
        return (hi - lo) / lo * 100.0
    }

    /**
     * 放量倍数：最近 [windowSec] 秒的成交额 ÷ 之前 5 个等长窗口的平均成交额。
     *
     * 为什么用「环比」而不是 [volumeRatio] 那种固定 30 分钟基线：
     * 那个函数是给洞察页看的慢变量（5 分钟 vs 30 分钟），而规则窗口可能只有 60 秒，
     * 拿 60 秒去比 30 分钟均值，比率会被摊平，几乎永远到不了 3 倍。
     * 这里按窗口自身的长度取基线，60 秒窗口就问「比前 5 分钟的平均每分钟强多少倍」。
     *
     * 窗口夹在 10–600 秒（10 分钟）。上限不再是 300：
     * 5 分钟窗口会把一次持续几十分钟的抛售切成很多段，每段都「不够放量」；
     * 10 分钟才能看出「这一段时间的成交确实异常」。
     *
     * 代价是基线要往前取到 `w + 5w = 60` 分钟，所以 [HISTORY_WINDOW_SEC]
     * 同步延长到 65 分钟——否则 `q.first().ts > baseFrom` 恒成立，
     * 这个函数永远返回 0，表现为「放量规则从来不响」。
     *
     * 历史不足、或 24h 累计成交额发生回卷（差值为负）时返回 0 ——「无从判断」而非「没放量」。
     *
     * **必须加锁**：这个方法既在 `onTicker`（已持锁）里被调用，也在
     * `MonitorService` 拼通知文案时被**另一条线程**调用。`history` 是普通
     * HashMap + ArrayDeque，只由行情线程在锁内写，无锁读会读到损坏的桶结构，
     * 表现为偶发的死循环或读数乱跳——正是引擎开头那段注释警告过的情况。
     */
    @Synchronized
    fun volumeSurgeRatio(symbol: String, windowSec: Int, now: Long): Double {
        val q = history[symbol.uppercase()] ?: return 0.0
        if (q.size < 3) return 0.0
        val w = windowSec.coerceIn(10, 600)
        val baseSpan = w * 5L
        val shortFrom = now - w * 1000L
        val baseFrom = now - (w + baseSpan) * 1000L
        if (q.first().ts > baseFrom) return 0.0

        fun qvAt(ts: Long): Double? = q.firstAtOrAfter(ts)?.qv

        val qvNow = q.last().qv
        val qvShort = qvAt(shortFrom) ?: return 0.0
        val qvBase = qvAt(baseFrom) ?: return 0.0
        val recent = qvNow - qvShort
        val baseTotal = qvShort - qvBase
        if (recent <= 0.0 || baseTotal <= 0.0) return 0.0
        val basePer = baseTotal / 5.0
        // 分母下限：基线窗口几乎没有成交时，任何一笔都能算出天文数字…
        // 实测出现…60,157×（BNB）——那只是"平时"被算成了几美元，
        // 这种倍数既不能用于判断，也不该出现在通知里…
        if (basePer < MIN_BASE_QV) return 0.0
        val ratio = recent / basePer
        // 差分可能溢出成 Infinity（极端值或损坏的累计量），
        // 同样不能当成「放量」——NaN/Inf 的比值没有任何信息
        return if (ratio.isFinite()) ratio else 0.0
    }

    /** 供报警上下文用：某币种最…windowSec 秒的涨跌幅；数据不足返回 NaN */
    fun changePctOver(symbol: String, windowSec: Int, current: Double, now: Long): Double {        synchronized(this) {
            val q = history[symbol.uppercase()] ?: return Double.NaN
            if (q.size < 2 || q.first().ts > now - windowSec * 1000L) return Double.NaN
            val base = q.firstAtOrAfter(now - windowSec * 1000L)?.price ?: return Double.NaN
            if (base <= 0.0) return Double.NaN
            return (current - base) / base * 100.0
        }
    }

    /**
     * 量能倍数：最…[windowSec] 秒的成交…÷ 此前 [baseSec] 秒的平均水平…
     *
     * 24h 成交额是滚动累计值，只能靠差分得到区间成交额。历史不…
     * [baseSec] + [windowSec] 时返…0（表示「无从判断」而不是「放…0 倍」）…
     */
    fun volumeRatio(symbol: String, windowSec: Int = 300, baseSec: Int = 1800): Double {
        synchronized(this) {
            val q = history[symbol.uppercase()] ?: return 0.0
            if (q.size < 3) return 0.0
            val now = q.last().ts
            val shortFrom = now - windowSec * 1000L
            val baseFrom = now - baseSec * 1000L
            if (q.first().ts > baseFrom) return 0.0

            fun qvAt(ts: Long): Double? = q.firstAtOrAfter(ts)?.qv

            val qvNow = q.last().qv
            val qvShort = qvAt(shortFrom) ?: return 0.0
            val qvBase = qvAt(baseFrom) ?: return 0.0
            val recent = qvNow - qvShort
            val baseTotal = qvShort - qvBase
            val baseSpanSec = (shortFrom - baseFrom) / 1000.0
            if (recent <= 0.0 || baseTotal <= 0.0 || baseSpanSec <= 0.0) return 0.0
            val basePerShort = baseTotal * (windowSec / baseSpanSec)
            if (basePerShort < MIN_BASE_QV) return 0.0
            return recent / basePerShort
        }
    }
}
