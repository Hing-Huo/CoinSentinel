package com.coinsentinel.oss.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.coinsentinel.oss.data.Store

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        // 开机自启 + 覆盖安装后自恢复：装完新包不重新拉起监控，用户会以为还在跑
        val replaced = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" && !replaced
        ) {
            return
        }

        try {
            Store.init(context)
        } catch (e: Exception) {
            Log.w("BootReceiver", "init store failed", e)
            return
        }

        if (!Store.config.autoStart) return
        val hasWork = Store.rules.any { it.enabled }
        if (!replaced && !hasWork) return
        if (Store.symbols.isEmpty()) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(
                    Intent(context, MonitorService::class.java).setAction(MonitorService.ACTION_START)
                )
            } else {
                context.startService(
                    Intent(context, MonitorService::class.java).setAction(MonitorService.ACTION_START)
                )
            }
        } catch (e: Exception) {
            Log.w("BootReceiver", "auto start failed", e)
        }
    }
}
