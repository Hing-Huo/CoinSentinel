package com.coinsentinel.oss.service

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * 锁屏浮层（闹钟式全屏提醒）到底能不能弹出来。
 *
 * 这是 v1.70 之后最容易「看着配好了、实际不生效」的一环，原因不在应用里：
 *
 * 1. **Android 14（API 34）起，`USE_FULL_SCREEN_INTENT` 从普通权限变成了需要用户手动开的
 *    特殊权限**。只有闹钟/来电类应用默认授予，其余应用必须去「设置 → 通知 → 全屏通知」
 *    里打开。没开的时候系统**不报错、不崩溃**，只是把 fullScreenIntent 降级成一条
 *    普通通知——表现就是「报警响了，但浮层没出来」。
 * 2. **国产 ROM 还有第二道闸**：「后台弹出界面」「锁屏显示」这类厂商权限，默认关闭，
 *    而且没有统一的检测 API。只能给用户明确的路径，让他自己去开。
 *
 * 所以这里的策略是：**能查到的就查，查不到的就把话说清楚**，绝不让用户对着
 * 「明明设了闹钟式提醒却不弹」猜原因。
 */
object AlarmGate {

    private const val TAG = "AlarmGate"

    /**
     * 系统是否允许使用全屏通知。
     *
     * 走反射而不是直接调 `NotificationManager.canUseFullScreenIntent()`：
     * 那个方法 API 34 才存在，而本工程 compileSdk 还是 33，直接写编译不过。
     * 低版本没有这个方法 → 反射失败 → 返回 true（低版本本来就不需要授权）。
     */
    fun canFullScreen(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT < 34) {
            true
        } else {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val m = NotificationManager::class.java.getMethod("canUseFullScreenIntent")
            (m.invoke(nm) as? Boolean) ?: true
        }
    } catch (e: Exception) {
        // 查不到就当可用：宁可多弹一次，也别因为一次异常把报警浮层关掉
        Log.w(TAG, "check full screen intent failed", e)
        true
    }

    /**
     * 跳到系统的「全屏通知」授权页。
     *
     * 三级回退：全屏通知页 → 应用详情 → 应用通知设置。
     * 老系统没有第一页，很多国产 ROM 会把第二页改得面目全非，所以每级都单独 try。
     *
     * @return true 表示成功打开了某个系统页面
     */
    fun openSettings(ctx: Context): Boolean {
        // Android 14+ 的「全屏通知」授权页
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                ctx.startActivity(newTaskIfNeeded(ctx, Intent(MANAGE_FULL_SCREEN).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                }))
                return true
            } catch (e: Exception) {
                Log.w(TAG, "open full screen settings failed", e)
            }
        }
        try {
            ctx.startActivity(newTaskIfNeeded(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:" + ctx.packageName)
            }))
            return true
        } catch (e: Exception) {
            Log.w(TAG, "open app details failed", e)
        }
        return try {
            ctx.startActivity(newTaskIfNeeded(ctx, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            }))
            true
        } catch (e: Exception) {
            Log.w(TAG, "open notification settings failed", e)
            false
        }
    }

    /** 从 Activity 启动时不要加 NEW_TASK（会另开一个任务栈），非 Activity 才需要 */
    private fun newTaskIfNeeded(ctx: Context, i: Intent): Intent {
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return i
    }

    /**
     * 浮层没弹出来时的排查清单。
     *
     * 按「先系统后厂商」排序：先排除 Android 自己那关，再说各家 ROM 的额外开关。
     * 最后一句必须写清楚——浮层被拦不等于报警丢了，通知栏里照样能停。
     */
    fun helpText(): String = buildString {
        append("浮层没有弹出来，通常是下面几项之一：\n\n")
        append("· Android 14 及以上：设置 → 通知 → 全屏通知 → 允许行情哨兵\n")
        append("· 小米 / 红米：应用权限 → 后台弹出界面 → 允许\n")
        append("· OPPO / realme / 一加：应用权限 → 后台弹出界面、锁屏显示 → 允许\n")
        append("· 华为 / 荣耀：应用启动管理 → 手动管理 → 允许后台弹出\n")
        append("· 通知权限必须开着，否则连通知都不会出现\n\n")
        append("以上都开了还是不行，多半是系统把「全屏通知」整体关了。")
        append("即便如此，报警也不会漏：通知栏里始终有「停止响铃」，铃声照常响。")
    }

    /** 系统常量 API 34 才有，这里写字面量，避免 compileSdk 33 编译不过 */
    private const val MANAGE_FULL_SCREEN = "android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT"
}
