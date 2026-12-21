package com.coinsentinel.oss.net

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全进程共用的 HTTP 栈。
 *
 * 之前每个网络模块各自 `OkHttpClient.Builder()` 建一个客户端，一共 9 个：
 * 每个客户端自带一个 Dispatcher（线程池）和一个 ConnectionPool（默认留 5 条空闲连接 5 分钟）。
 * 后果是同一个域名（`data-api.binance.vision` / 中继）在不同模块里各握一份连接，
 * 重复 TCP + TLS 握手；空闲时最多挂 45 条 socket，进程内存和移动网络下的电量都白花。
 *
 * 现在统一到一个 base：**连接池、调度器、DNS/EventListener 全部共享**，
 * 各模块只按需覆盖超时（`Http.derive { readTimeout(...) }`）。
 * 覆盖超时不会分裂连接池——OkHttp 的 `newBuilder()` 复用同一个 pool 与 dispatcher。
 *
 * 并发上限：原来是 9 个 Dispatcher，等于同一个 host 最多 9×5 个并发；
 * 收成一个后必须把 per-host 放宽，否则启动瞬间（8 个币的深度快照 + 现货批量 + K 线）
 * 会排队，反而更慢。16 是实测够用的值，同时对单个服务端仍算克制。
 */
object Http {

    private const val MAX_IDLE_CONNECTIONS = 8
    private const val KEEP_ALIVE_MIN = 5L

    /**
     * 全进程统一的 User-Agent。
     *
     * 此前 18 处请求各自硬编码，已经漂移成四个版本（1.0 / 2.3.8 / 2.3.13 / 2.4.0），
     * 服务端日志里根本分不清是哪个版本的 App 在打接口，排查线上问题时只能靠猜。
     * 现在只留这一处，版本号由 [initUserAgent] 在 App 启动时注入。
     */
    @Volatile
    private var userAgent: String = "CoinSentinel/android"

    val USER_AGENT: String get() = userAgent

    /** App 启动时注入真实版本号；失败时保持默认值，不影响任何请求。 */
    fun initUserAgent(versionName: String) {
        val v = versionName.trim()
        if (v.isNotEmpty()) userAgent = "CoinSentinel/$v"
    }

    private val dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }

    private val pool = ConnectionPool(MAX_IDLE_CONNECTIONS, KEEP_ALIVE_MIN, TimeUnit.MINUTES)

    /** 默认客户端：超时沿用 OkHttp 默认（连接 10s / 读 10s / 写 10s） */
    val base: OkHttpClient by lazy {
        DohResolver.applyTo(OkHttpClient.Builder())
            .dispatcher(dispatcher)
            .connectionPool(pool)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 派生客户端：共享连接池与调度器，只覆盖需要的参数 */
    fun derive(block: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient =
        base.newBuilder().apply(block).build()
}
