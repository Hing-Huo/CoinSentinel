package com.coinsentinel.oss.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.Announcement
import com.coinsentinel.oss.data.AnnouncementPolicy
import com.coinsentinel.oss.data.RelayConfig
import com.coinsentinel.oss.data.decodeSeen
import com.coinsentinel.oss.data.encodeSeen
import com.coinsentinel.oss.data.markSeen
import com.coinsentinel.oss.data.unread
import com.coinsentinel.oss.net.AnnouncementApi

/**
 * 公告中心：前台时按节流拉取未读公告，并用现有 DialogTheme 的 AlertDialog 展示。
 *
 * 只读 SharedPreferences 保存已读 id；不改任何布局 XML。
 */
object AnnouncementCenter {
    private const val PREF_NAME = "announcements"
    // v2：值是带内容版本的 seenKey；旧 seen_ids 不再读取（升级后最多重显一次未过期公告）。
    private const val KEY_SEEN = "seen_keys_v2"
    private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var lastCheckAt = 0L

    @Volatile
    private var showing = false

    private var currentDialog: AlertDialog? = null

    /** 由 MainActivity.onStart 延迟调用；节流、去重与生命周期校验都在这里完成。 */
    fun onAppForeground(act: MainActivity) {
        if (RelayConfig.effectiveBase().isEmpty()) return
        if (!isForeground(act)) return
        if (!claimCheck()) return

        AnnouncementApi.fetch { list ->
            main.post {
                // 回调到主线程时 Activity 可能已销毁/退后台：丢弃且不标记已读，允许下次前台重试
                if (!isForeground(act)) {
                    resetCheck()
                    return@post
                }
                if (list.isEmpty()) return@post
                showIfUnread(act, list)
            }
        }
    }

    private fun isForeground(act: MainActivity): Boolean =
        !act.isFinishing && !act.isDestroyed &&
            act.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    @Synchronized
    private fun resetCheck() {
        lastCheckAt = 0L
    }

    /** 同一进程 10 分钟内最多检查一次；弹窗显示期间不再检查 */
    @Synchronized
    private fun claimCheck(): Boolean {
        if (showing) return false
        val now = SystemClock.elapsedRealtime()
        if (lastCheckAt != 0L && now - lastCheckAt < CHECK_INTERVAL_MS) return false
        lastCheckAt = now
        return true
    }

    private fun showIfUnread(act: MainActivity, list: List<Announcement>) {
        val appCtx = act.applicationContext
        val pending = unread(list, readSeen(appCtx))
        if (pending.isEmpty()) return
        if (!isForeground(act)) {
            resetCheck()
            return
        }

        val render = AnnouncementPolicy.renderDialog(pending)
        val message = render.message
        if (message.isEmpty()) return

        var confirmed = false
        val dialog = AlertDialog.Builder(act, R.style.DialogTheme)
            .setTitle("公告 · ${RelayConfig.displayName()}")
            .setMessage(message)
            .setPositiveButton("知道了") { d, _ ->
                // 只在用户明确点「知道了」时标记本批已读；Activity 销毁兜底 dismiss 不记已读
                confirmed = true
                writeSeen(appCtx, markSeen(readSeen(appCtx), render.included))
                d.dismiss()
            }
            .setCancelable(false)
            .create()
            .apply { setCanceledOnTouchOutside(false) }

        dialog.setOnDismissListener {
            if (currentDialog === dialog) currentDialog = null
            showing = false
            // 生命周期兜底关闭不是用户确认：释放节流，下次回到前台允许立即重显。
            if (!confirmed) resetCheck()
        }
        currentDialog = dialog
        showing = true
        act.trackDialog(dialog)
        try {
            dialog.show()
        } catch (e: Exception) {
            // 展示失败（窗口 token 失效等）：不标记已读，释放状态以便下次重试
            currentDialog = null
            showing = false
            resetCheck()
        }
    }

    private fun readSeen(ctx: Context): LinkedHashSet<String> = decodeSeen(
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_SEEN, "")
    )

    private fun writeSeen(ctx: Context, ids: Set<String>) {
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SEEN, encodeSeen(ids))
                .apply()
        } catch (e: Exception) {
            // 写失败不影响展示，下次最多再弹一次
        }
    }
}
