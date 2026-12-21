package com.coinsentinel.oss.core

import android.content.Context
import android.os.Build
import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.Store
import com.coinsentinel.oss.net.RelayRouter
import com.coinsentinel.oss.service.AlarmGate
import com.coinsentinel.oss.service.MonitorService
import com.coinsentinel.oss.service.TickerBus
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 进程内诊断汇总（v2.8.2）：定时上报到服务端，便于远程排查。
 *
 * 只记录「事实」：链路状态、配置口径、错误原文、失败计数；
 * 不记录凭证、不记录完整中继 URL（避免 token 落进日志）。
 *
 * 读取方是 [DiagReporter]：每 10 分钟一次，大单配置变化后 30 秒补一次。
 */
object Diag {

    private const val MAX_ERRORS = 30

    private val counters = ConcurrentHashMap<String, Int>()
    private val errors = ArrayDeque<String>(MAX_ERRORS)

    /** 进程启动时刻（object 首次加载），用于算运行时长 */
    private val startedAt = System.currentTimeMillis()

    fun inc(key: String, by: Int = 1) {
        counters[key] = (counters[key] ?: 0) + by
    }

    /** 记录一条错误：tag 标识来源（api/ws/diag/…），msg 会截断到 300 字 */
    fun error(tag: String, msg: String) {
        val line = JSONObject().apply {
            put("at", System.currentTimeMillis())
            put("tag", tag)
            put("msg", msg.take(300))
        }.toString()
        synchronized(errors) {
            if (errors.size >= MAX_ERRORS) errors.removeFirst()
            errors.addLast(line)
        }
        inc("err_$tag")
    }

    /** 整体快照：设备 / 服务 / 行情 / 数据源 / 大单 / 持仓 / 规则 / 通知 / 错误 */
    fun snapshot(ctx: Context): JSONObject {
        val cfg = Store.config
        val o = JSONObject()

        val pkg = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        } catch (e: Exception) {
            null
        }
        o.put("v", pkg?.versionName ?: "?")
        o.put(
            "vc",
            pkg?.let {
                if (Build.VERSION.SDK_INT >= 28) it.longVersionCode
                else @Suppress("DEPRECATION") it.versionCode.toLong()
            } ?: 0L
        )
        o.put("at", System.currentTimeMillis())
        o.put("upMin", (System.currentTimeMillis() - startedAt) / 60000L)
        o.put("dev", JSONObject().apply {
            put("sdk", Build.VERSION.SDK_INT)
            put("rel", Build.VERSION.RELEASE)
            put("brand", Build.BRAND)
            put("model", Build.MODEL)
        })

        o.put("net", JSONObject().apply {
            put("connected", TickerBus.connected)
            put("state", TickerBus.stateMsg)
            put("detail", TickerBus.detail)
            put("prices", TickerBus.prices.size)
        })

        o.put("src", JSONObject().apply {
            put("relay", RelayRouter.configured())
            put("price", cfg.priceSource)
            put("meta", cfg.metaSource)
            put("refreshSec", cfg.refreshSec)
        })




        o.put("rules", JSONObject().apply {
            put("count", Store.rules.size)
            put("symbols", Store.symbols.size)
        })

        val hist = AlertHistory.all()
        val dayAgo = System.currentTimeMillis() - 24 * 3600_000L
        o.put("hist", JSONObject().apply {
            put("total", hist.size)
            put("today", AlertHistory.todayCount())
            put("rule24h", hist.count { it.at >= dayAgo && it.kind == AlertHistory.Kind.RULE })
        })

        o.put("notif", JSONObject().apply {
            put("granted", androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled())
            put("fullScreen", AlarmGate.canFullScreen(ctx))
            put("batteryIgnore", ignoreBattery(ctx))
        })

        o.put("jumpCfg", JSONObject().apply {
            put("enabled", cfg.binanceJump)
            put("types", cfg.binanceJumpTypes)
            put("typeCount", com.coinsentinel.oss.data.BinanceJumpType.keys(cfg.binanceJumpTypes).size)
            // v2.11.3：声明 <queries> 后应能看到币安 App；false = 没装 或 被系统包可见性挡住
            put("binanceApp", try {
                ctx.packageManager.getLaunchIntentForPackage("com.binance.dev") != null
            } catch (e: Exception) {
                false
            })
        })

        // 服务 / 深度流 / 追踪表由 MonitorService 填充（服务未运行时只写 running=false）
        MonitorService.fillDiag(o)

        o.put("cnt", JSONObject(counters as Map<*, *>))
        o.put("errs", JSONArray().apply {
            synchronized(errors) { errors.forEach { put(it) } }
        })
        return o
    }

    private fun ignoreBattery(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }
}