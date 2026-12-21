package com.coinsentinel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.coinsentinel.data.Store
import com.coinsentinel.net.DohResolver
import com.coinsentinel.service.Notifier

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // User-Agent 的版本号只在这里注入一次（Http.USER_AGENT），
        // 避免 18 处硬编码各自漂移成多个版本。
        try {
            val v = packageManager.getPackageInfo(packageName, 0).versionName
            com.coinsentinel.net.Http.initUserAgent(v ?: "")
        } catch (e: Exception) {
            // 拿不到版本号就用默认 UA，不影响任何请求
        }
        Store.init(this)
        com.coinsentinel.data.AlertHistory.init(this)
        // 本地历史数据仓：把行情/持仓/多空/费率持久化，重启不丢
        com.coinsentinel.data.MarketHistory.init(this)
        com.coinsentinel.data.EventStore.init(this)
        com.coinsentinel.net.KlineCache.init(this)
        // 翻译缓存（事件标题/原文英译中）：异步装载，不阻塞启动
        com.coinsentinel.net.TranslateApi.init(this)

        Notifier.initChannels(this)
        // VPN 检测要走 ConnectivityManager 的 binder（allNetworks + 每个网络的 capabilities），
        // 冷启动时在主线程做等于白等几毫秒。它只写一个 volatile 开关，晚一点生效没有影响。
        Thread({
            try {
                refreshNetworkMode()
            } catch (e: Exception) {
                // 检测失败就保持默认（走 DoH），不影响启动
            }
        }, "net-mode").apply { isDaemon = true }.start()
    }

    /** VPN/代理接管流量时，DNS 已经是干净的，不需要再走 DoH 多绕一圈 */
    fun refreshNetworkMode() {
        DohResolver.bypassDoh = isVpnActive(this)
    }

    private fun isVpnActive(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (e: Exception) {
            false
        }
    }
}
