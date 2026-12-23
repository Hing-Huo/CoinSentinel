package com.coinsentinel.oss.net

import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 用 DoH（DNS over HTTPS）解析币安域名，绕过运营商 DNS 污染或代理劫持。
 * 只对币安相关域名生效，其他域名走系统 DNS，避免拖慢推送等请求。
 * 解析失败自动回退系统 DNS。
 */
object DohResolver : Dns {

    private const val TAG = "DohResolver"
    private const val TTL_MS = 10 * 60 * 1000L

    /**
     * 「网络环境可能变了」时清缓存的节流窗口。
     * 触发源是 [bypassDoh] 的赋值（唯一写入点 App.refreshNetworkMode：启动、回前台、
     * ConnectivityManager 的网络恢复回调），三者可能接连发生。
     */
    private const val ENV_INVALIDATE_THROTTLE_MS = 30_000L

    private val ENDPOINTS = listOf(
        "https://223.5.5.5/resolve",
        "https://1.12.12.12/resolve"
    )

    /**
     * 内置种子 IP。
     *
     * data-api / data-stream.binance.vision 是币安官方给「只读行情」提供的公共入口，
     * 也是当前网络下唯一能稳定连上的币安域名。但它跑在境外节点，域名一旦被运营商 DNS
     * 投毒（返回 Facebook 或 Teredo 地址），App 就会判定"币安不可用"然后切到 Gate.io。
     *
     * 这几个地址是实测可用的出口，直接写进包里：即使 DNS 全挂、DoH 也被劫持，
     * 仍然有一条确定的链路能拿到币安数据。
     */
    private val SEEDS: Map<String, List<String>> = mapOf(
        "data-api.binance.vision" to listOf(
            "35.76.160.203", "35.76.86.215", "3.114.193.88", "35.73.5.169", "54.150.101.226"
        ),
        "data-stream.binance.vision" to listOf(
            "13.197.70.198", "13.113.199.92", "43.206.58.100", "18.180.21.93"
        )
    )

    private class Entry(val ips: List<InetAddress>, val at: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** 上一次 lookup 时见到的中继 host：用于在用户换中继地址时作废旧解析缓存 */
    @Volatile
    private var lastRelayHost: String = ""

    /** 上次因网络环境刷新而清缓存的时间（见 [ENV_INVALIDATE_THROTTLE_MS]） */
    @Volatile
    private var lastEnvInvalidateAt: Long = 0L

    /** 同一域名的并发解析串行化，避免预热线程和业务请求重复打 DoH */
    private val locks = ConcurrentHashMap<String, Any>()

    /** 记录系统 DNS 失败的域名，5 分钟内直接跳过，省掉每次重连的等待 */
    private val systemFailAt = ConcurrentHashMap<String, Long>()

    /**
     * 系统 DNS 用**有界**线程池：断网时每个域名的 lookup 都会阻塞，
     * `newCachedThreadPool` 会无限制地堆线程；而 InetAddress 的阻塞调用
     * 对 `Future.cancel(true)` 不敏感，线程并不会真的被中断。
     * 2–6 个工作线程 + 64 队列足够覆盖币安/中继几个域名的并发解析。
     */
    private val dnsExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 6, 60L, TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(64),
        { r -> Thread(r, "sysdns").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    )

    /** 系统 DNS 可能卡到 20 秒以上，必须加硬超时，否则首屏就被拖死 */
    private fun systemLookup(hostname: String, timeoutMs: Long = 1500): List<InetAddress> {
        // 池满 = 断网时已有 6 个线程全部卡在 InetAddress.getByName 里。
        // 这里**不能**在调用线程同步 lookup：调用线程是 OkHttp Dispatcher 线程，
        // 没有超时的阻塞会把整条请求链（Dispatcher 最多 64 个并发槽）一起拖死，
        // 表现为所有请求「无响应」。直接判解析失败，由调用方走
        // 「无系统 DNS」的降级（DoH / 内置种子 IP / Gate）。
        val f: java.util.concurrent.Future<List<InetAddress>> = try {
            dnsExecutor.submit<List<InetAddress>> { Dns.SYSTEM.lookup(hostname) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "sysdns 池满，跳过系统 DNS：${com.coinsentinel.oss.data.RelayConfig.sanitize(hostname)}")
            return emptyList()
        }
        return try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS).also {
                // 成功了就清掉失败标记，否则网络恢复后仍会白跳过系统 DNS 五分钟
                systemFailAt.remove(hostname)
            }
        } catch (e: Exception) {
            // InetAddress.getByName 是阻塞且不可中断的：cancel(true) 只清掉 Future 状态，
            // 底层线程仍会挂到系统超时（可达 20 秒）才归还池槽。所以这里做的是
            // 「放弃等待」而不是「终止线程」：
            //   1) 调用线程立刻拿回控制权；
            //   2) 记 5 分钟失败标记，后续解析不再往已饱和的池里塞同类任务；
            //   3) 池真正满时由上面的 RejectedExecutionException 分支 fail-fast。
            try {
                f.cancel(true)
            } catch (e2: Exception) {
                // ignore
            }
            systemFailAt[hostname] = System.currentTimeMillis()
            emptyList()
        }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    var lastMode: String = "未解析"
        private set

    /** 旁路开关的实际存储；对外读写走 [bypassDoh]，避免在 volatile 属性上挂自定义访问器 */
    @Volatile
    private var bypassDohValue: Boolean = false

    /** 检测到 VPN/代理已接管流量时置 true，全部交给系统 DNS，避免多绕一趟 DoH */
    var bypassDoh: Boolean
        get() = bypassDohValue
        set(value) {
            bypassDohValue = value
            // 唯一写入点是 App.refreshNetworkMode()：启动、回前台、以及
            // ConnectivityManager 的网络恢复回调都会走它 —— 每次赋值都意味着
            // 「网络环境可能需要重新解析」。顺手作废缓存与 5 分钟失败标记，
            // 否则网络已经切好了，解析还在旧结果上耗满 10 分钟 TTL。
            // 30 秒节流：onStart 与网络回调可能接连触发，避免短时间反复清缓存。
            val now = System.currentTimeMillis()
            if (now - lastEnvInvalidateAt >= ENV_INVALIDATE_THROTTLE_MS) {
                lastEnvInvalidateAt = now
                invalidateAll()
            }
        }

    // ---------------- IP 健康档案 ----------------

    /**
     * vision 域名实测间歇性丢包（约 1/3 的连接会超时 8-15 秒），但同一个域名解析出的
     * 多个 IP 里总有能用的。这里给每个 IP 记失败时间，lookup 时把近期失败的排到最后——
     * OkHttp 会按列表顺序逐个尝试，坏 IP 沉底后，好 IP 先被连，丢包就变成"慢一点"而不是"失败"。
     *
     * 失败记录只保留 WINDOW 时长，超时自动失效，避免某个 IP 被永久打入冷宫。
     */
    private const val IP_FAIL_WINDOW_MS = 120_000L
    private val ipFailAt = ConcurrentHashMap<String, Long>()

    /** OkHttp 连某个 IP 失败时由 EventListener 回调进来 */
    fun onIpFail(ip: String?) {
        if (ip.isNullOrEmpty()) return
        ipFailAt[ip] = System.currentTimeMillis()
    }

    /** 连上了就清掉记录，立刻恢复正常排序 */
    fun onIpSuccess(ip: String?) {
        if (ip.isNullOrEmpty()) return
        ipFailAt.remove(ip)
    }

    /** 按健康度排序：近期失败过的排到最后，失败越久的越靠前（先给它翻身机会） */
    internal fun sortByHealth(ips: List<InetAddress>, now: Long = System.currentTimeMillis()): List<InetAddress> {
        // 清掉过期记录，防止 ipFailAt 只增不减
        val dead = ipFailAt.filterValues { now - it > IP_FAIL_WINDOW_MS }.keys
        dead.forEach { ipFailAt.remove(it) }
        return ips.sortedWith(compareBy { addr -> ipFailAt[addr.hostAddress ?: ""] ?: Long.MIN_VALUE })
    }

    /**
     * 统一装配：DNS + IP 失败统计的 EventListener。
     * 所有走币安/vision 的 OkHttpClient 都用它，不再各自裸配 .dns()。
     */
    fun applyTo(b: OkHttpClient.Builder): OkHttpClient.Builder =
        b.dns(this).eventListener(object : okhttp3.EventListener() {
            override fun connectFailed(
                call: okhttp3.Call,
                inetSocketAddress: java.net.InetSocketAddress,
                proxy: java.net.Proxy,
                protocol: okhttp3.Protocol?,
                ioe: java.io.IOException
            ) {
                onIpFail(inetSocketAddress.address?.hostAddress)
            }

            override fun connectionAcquired(
                call: okhttp3.Call,
                connection: okhttp3.Connection
            ) {
                onIpSuccess(connection.route().socketAddress.address?.hostAddress)
            }
        })

    /**
     * 该域名是否走 DoH 快路径。
     *
     * 币安域名本来就走；**用户配置的中继也要走**，原因见 [lookup] 里的注释：
     * 中继域名以前落在「系统 DNS + 1.5 秒硬超时」这条路上，且因为是提前 return，
     * 既没有缓存也没有健康排序。刷新间隔 1 秒时等于每秒重赌一次解析。
     *
     * 抽成接受参数的纯函数，便于单测——不要在这里直接读 Store。
     */
    internal fun needsDoh(hostname: String, configuredRelayHost: String): Boolean {
        val h = hostname.lowercase()
        if (h.endsWith("binance.vision") || h.endsWith("binance.com")) return true
        if (configuredRelayHost.isNotEmpty() && h == configuredRelayHost.lowercase()) return true
        return false
    }

    /** 从生效中继（用户自定义或 cloud 内置）取 host；无中继时为空 */
    private fun relayHostOf(): String = try {
        val base = com.coinsentinel.oss.data.RelayConfig.effectiveBase()
        if (base.isEmpty()) "" else (java.net.URI(base).host ?: "")
    } catch (e: Throwable) {
        ""
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (isIpLiteral(hostname)) {
            return try {
                listOf(InetAddress.getByName(hostname))
            } catch (e: Exception) {
                emptyList()
            }
        }

        // 中继地址可能已被用户改掉：relayHostOf() 本来就要算（needsDoh 要用），
        // 顺带在这个唯一入口处作废旧 host 的解析缓存
        val relay = relayHostOf()
        dropStaleRelayCache(relay)

        // 非币安域名（Gate / Telegram / PushPlus）不走 DoH，但**必须**套同一个
        // 1.5 秒硬超时：裸 Dns.SYSTEM.lookup 在"有网但 DNS 卡死"时会挂 20 秒，
        // 而 FundingApi 的 callTimeout 只有 20 秒 —— 预算全耗在解析上，
        // 每轮采样都失败，界面只看到"取数失败"，看不出根因。
        //
        // 但**用户配置的中继必须例外**（v2.3.34）：它以前也走这条「系统 DNS + 1.5s 硬超时」，
        // 而且因为这里是提前 return，既拿不到下面的缓存、也拿不到健康排序。
        // 刷新间隔调到 1 秒时，每秒都要重新赌一次解析；移动网络 DNS 2–5 秒才回是常态，
        // 于是周期性地连不上，界面显示「中继失败」而服务端一条请求都没收到。

        if (!needsDoh(hostname, relay)) return systemLookup(hostname)

        if (bypassDoh) {
            lastMode = "系统 DNS（代理）"
            return systemLookup(hostname)
        }

        val cached = cache[hostname]
        if (cached != null && System.currentTimeMillis() - cached.at < TTL_MS) {
            // 命中缓存也要按最新健康度重排：缓存是 10 分钟前的顺序，IP 好坏可能已经变了
            lastMode = "缓存(${cached.ips.size}个候选)"
            return sortByHealth(cached.ips)
        }

        val skipSystem = systemFailAt[hostname]?.let {
            System.currentTimeMillis() - it < 300_000L
        } ?: false

        // 两个来源都拿，合并后交给 OkHttp 逐个尝试。
        // 系统 DNS 和 DoH 谁被污染无法预判，全试一遍最稳。
        // 同一域名的并发解析串行化：锁内复查缓存，等待中的线程直接命中，避免重复打 DoH
        val lock = locks.getOrPut(hostname) { Any() }
        val resolved = synchronized(lock) {
            val again = cache[hostname]
            if (again != null && System.currentTimeMillis() - again.at < TTL_MS) {
                return sortByHealth(again.ips)
            }
            val s = if (skipSystem) emptyList() else systemLookup(hostname)
            val d = resolveViaDoh(hostname)
            s to d
        }
        val system = resolved.first
        val doh = resolved.second

        // 合并三个来源，顺序按可信度：DoH（最新）→ 内置种子（确定可用）→ 系统 DNS（最可能被污染）
        val out = ArrayList<InetAddress>(8)
        (doh + seedIps(hostname) + system).forEach { a ->
            if (!isBogus(a) && out.none { it.hostAddress == a.hostAddress }) out.add(a)
        }

        // 先按历史健康度排，再做一次并行可达性竞速：
        // 把「5 个 IP 里 1-2 个是死的」从顺序重试的十几秒，压成一次 700ms 的排序
        val sorted = orderByReachability(sortByHealth(out))

        when {
            system.isNotEmpty() && doh.isNotEmpty() -> lastMode = "系统+DoH(${out.size}个候选)"
            doh.isNotEmpty() -> lastMode = "DoH(${out.size}个候选)"
            system.isNotEmpty() -> lastMode = "系统 DNS"
            out.isNotEmpty() -> lastMode = "种子 IP(${out.size}个)"
            else -> lastMode = "解析失败"
        }

        if (sorted.isNotEmpty()) {
            cache[hostname] = Entry(sorted, System.currentTimeMillis())
        }
        return sorted
    }

    /** 构建时注入的 cloud 内置中继种子；公开仓库/自建版恒为空 */
    private fun builtinSeeds(): Map<String, List<String>> {
        val host = com.coinsentinel.oss.data.RelayConfig.builtinHost
        val ip = com.coinsentinel.oss.data.RelayConfig.builtinSeedIp
        return if (host.isNotEmpty() && ip.isNotEmpty()) mapOf(host to listOf(ip)) else emptyMap()
    }

    /** 该域名的内置种子 IP（IPv4 字面量，不触发任何 DNS 查询） */
    private fun seedIps(host: String): List<InetAddress> =
        (SEEDS[host] ?: builtinSeeds()[host] ?: emptyList()).mapNotNull {
            try {
                InetAddress.getByName(it)
            } catch (e: Exception) {
                null
            }
        }

    /** 供网络诊断展示：内置种子 IP 列表 */
    fun seedsOf(host: String): List<String> = SEEDS[host] ?: builtinSeeds()[host] ?: emptyList()

    /**
     * 明显不可用的地址：Clash/mihomo 的 fake-ip 段、内网地址、以及被投毒的 Teredo 伪 IPv6。
     * 这些地址排在前面的唯一后果是每次请求白等一轮超时，直接剔掉。
     */
    internal fun isBogus(a: InetAddress): Boolean {
        val b = a.address ?: return true
        if (b.size == 16) {
            // 只剔除**实测被污染**的两段：2001::/32（Teredo，国内被当伪 AAAA 的典型）
            // 与 fe80::/10 链路本地。以前是一刀切"凡是 IPv6 全部丢弃"，
            // 在 IPv6-only + DNS64 网络（部分 5G / 校园网）里系统 DNS 只回 AAAA，
            // 全被剔 → 候选为空 → UnknownHostException，整条链路不可用。
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            if (b0 == 0x20 && b1 == 0x01) return true
            if (b0 == 0xfe && (b1 and 0xc0) == 0x80) return true
            return false
        }
        if (b.size != 4) return true
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        return when {
            b0 == 0 -> true                          // 0.0.0.0/8
            b0 == 127 -> true                        // 回环
            b0 == 10 -> true                         // 10/8
            b0 == 192 && b1 == 168 -> true           // 192.168/16
            b0 == 172 && b1 in 16..31 -> true        // 172.16/12（代理常用，之前漏了）
            b0 == 169 && b1 == 254 -> true           // 169.254/16 链路本地
            b0 == 100 && b1 in 64..127 -> true       // 100.64/10 运营商级 NAT
            b0 == 198 && (b1 == 18 || b1 == 19) -> true  // 198.18/15 代理假网段
            else -> false
        }
    }

    private val racePool = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "iprace").apply { isDaemon = true }
    }

    /**
     * 并行 TCP 竞速：同时向每个候选 IP 发起 443 连接，按握手耗时从快到慢排序，
     * 连不上的沉到队尾。DNS 返回的 IP 列表顺序本身没有意义，实测排序后能少绕好几次超时。
     */
    internal fun orderByReachability(ips: List<InetAddress>, timeoutMs: Int = 700): List<InetAddress> {
        if (ips.size < 3) return ips
        val start = System.nanoTime()
        val futures = ips.map { ip ->
            ip to racePool.submit(java.util.concurrent.Callable {
                try {
                    java.net.Socket().use { s ->
                        s.connect(java.net.InetSocketAddress(ip, 443), timeoutMs)
                    }
                    (System.nanoTime() - start) / 1_000_000
                } catch (e: Exception) {
                    Long.MAX_VALUE
                }
            })
        }
        return futures.map { (ip, f) ->
            val ms = try {
                f.get(timeoutMs + 300L, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                f.cancel(true)
                Long.MAX_VALUE
            }
            ip to ms
        }.sortedBy { it.second }.map { it.first }
    }

    /**
     * 中继地址切换时作废旧 host 的解析缓存。
     *
     * [invalidate] 以前没有任何调用点（功能性死代码）：用户把中继从 A 改成 B 再改回 A，
     * A 的解析结果会按 10 分钟 TTL 继续生效，而那条链路可能已经在别的网络下失效了。
     * 这里在每次 lookup 时比对一次（relayHostOf 本来就要算，无额外开销）。
     */
    private fun dropStaleRelayCache(relay: String) {
        if (relay == lastRelayHost) return
        val prev = lastRelayHost
        lastRelayHost = relay
        if (prev.isNotEmpty()) invalidate(prev)
        if (relay.isNotEmpty()) invalidate(relay)
    }

    fun invalidate(hostname: String) {
        cache.remove(hostname)
    }

    /**
     * 网络环境变化（VPN/代理开关、网络恢复）时清空全部解析缓存与系统 DNS 失败标记。
     *
     * 中继地址变更走 [dropStaleRelayCache] 的按 host 失效，不需要清全部。
     * 只清 cache 不够：`systemFailAt` 会让某个域名在 5 分钟内跳过系统 DNS，
     * 网络已经恢复的情况下等于白白多失败 5 分钟。
     */
    fun invalidateAll() {
        cache.clear()
        systemFailAt.clear()
    }

    /** 仅用于测试：清空健康记录与解析缓存，保证用例之间互不影响 */
    internal fun resetHealthForTest() {
        ipFailAt.clear()
        cache.clear()
        systemFailAt.clear()
        lastRelayHost = ""
        lastEnvInvalidateAt = 0L
    }

    fun dohLookupText(host: String): String {
        val ips = resolveViaDoh(host)
        return if (ips.isEmpty()) "失败" else ips.take(2).joinToString(", ") { it.hostAddress ?: "?" }
    }

    private fun isIpLiteral(h: String): Boolean =
        h.isNotEmpty() && (h[0].isDigit() || h.contains(':'))

    private fun resolveViaDoh(host: String): List<InetAddress> {
        for (ep in ENDPOINTS) {
            val ips = try {
                fetch(ep, host)
            } catch (e: Exception) {
                Log.w(TAG, "doh fail $ep ${e.message}")
                emptyList()
            }
            if (ips.isNotEmpty()) return ips
        }
        return emptyList()
    }

    private fun fetch(endpoint: String, host: String): List<InetAddress> {
        val url = "$endpoint?name=$host&type=A"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            val body = r.body?.string() ?: return emptyList()
            val arr = JSONObject(body).optJSONArray("Answer") ?: return emptyList()
            val out = ArrayList<InetAddress>(4)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optInt("type", 0) != 1) continue
                val ip = o.optString("data", "")
                if (ip.isEmpty() || ip.contains(':')) continue
                try {
                    out.add(InetAddress.getByName(ip))
                } catch (e: Exception) {
                    // skip bad entry
                }
            }
            return out
        }
    }
}
