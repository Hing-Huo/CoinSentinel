package com.coinsentinel.oss.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.coinsentinel.oss.MainActivity
import com.coinsentinel.oss.R
import com.coinsentinel.oss.service.Notifier
import com.coinsentinel.oss.service.TickerBus

/**
 * 闹钟式全屏警报。
 *
 * 设计目标：像系统自带闹钟一样「浮在整个系统上面」，锁屏也直接亮屏显示，
 * 只有用户点「停止响铃」才结束；返回键不响应，避免误触把警报关掉。
 */
class AlarmActivity : AppCompatActivity() {

    private val alarmStateListener: () -> Unit = {
        runOnUiThread {
            if (!TickerBus.alarmPlaying && !isFinishing) finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_alarm)

        // 给「试一次报警」用的实证：能走到这里，说明系统确实放行了全屏 Intent。
        // 通知发出去 ≈/= 浮层会弹，Android 14 之后未授权时是静默降级的。
        Notifier.markAlarmShown()

        // 锁屏上直接显示 + 点亮屏幕
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val title = intent.getStringExtra(EXTRA_TITLE) ?: "行情哨兵警报"
        val body = intent.getStringExtra(EXTRA_BODY) ?: ""

        findViewById<TextView>(R.id.tvAlarmTitle).text = title
        findViewById<TextView>(R.id.tvAlarmBody).text = body
        findViewById<TextView>(R.id.tvAlarmTime).text =
            android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())

        findViewById<View>(R.id.btnAlarmStop).setOnClickListener {
            Notifier.muteAndStop()
            finish()
        }

        val alarmJumpUrl = intent.getStringExtra(EXTRA_BINANCE_URL)
        if (!alarmJumpUrl.isNullOrEmpty()) {
            // 跳转开启：全屏报警页的主按钮也去币安 App（与「点通知本体」同一落点）
            (findViewById<View>(R.id.btnAlarmOpen) as? TextView)?.text = "打开币安 App"
        }

        findViewById<View>(R.id.btnAlarmOpen).setOnClickListener {
            if (!alarmJumpUrl.isNullOrEmpty()) {
                // 2026-12-16 v2.11.3：优先按包名拉起币安 App 首页；没装币安才退回浏览器 URL
                if (!Notifier.openBinanceApp(this)) {
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(alarmJumpUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        )
                    } catch (e: Exception) {
                        // ignore
                    }
                }
                finish()
                return@setOnClickListener
            }
            try {
                val i = Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                // 带着规则 id 过去：用户从警报页点「查看」最想看的就是
                // 这条规则的阈值是不是设错了，而不是先落到首页再自己翻列表
                intent.getStringExtra(EXTRA_RULE_ID)?.let { i.putExtra(MainActivity.EXTRA_RULE_ID, it) }
                startActivity(i)
            } catch (e: Exception) {
                // ignore
            }
            finish()
        }

        TickerBus.addAlarmStateListener(alarmStateListener)
    }

    /** 闹铃页已在前台时又来一条警报：更新文案，不再新建页面 */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent?.getStringExtra(EXTRA_TITLE)?.let {
            findViewById<TextView>(R.id.tvAlarmTitle).text = it
        }
        intent?.getStringExtra(EXTRA_BODY)?.let {
            findViewById<TextView>(R.id.tvAlarmBody).text = it
        }
        findViewById<TextView>(R.id.tvAlarmTime).text =
            android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
    }

    /** 返回键不改状态：必须点「停止响铃」，与系统闹钟一致 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 什么都不做
    }

    /**
     * 音量键 = 停止响铃。
     *
     * 闹钟页返回键无效，锁屏/口袋里最容易被按到的就是音量键；系统闹钟也是这个约定。
     * 不拦截的话，按音量键只会调媒体音量，闹钟流（USAGE_ALARM）不受影响，用户会以为按键失灵。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            Notifier.muteAndStop()
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        TickerBus.removeAlarmStateListener(alarmStateListener)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "alarm_title"
        const val EXTRA_BODY = "alarm_body"
        const val EXTRA_RULE_ID = "alarm_rule_id"
        const val EXTRA_BINANCE_URL = "alarm_binance_url"

        fun intent(
            ctx: Context,
            title: String,
            body: String,
            ruleId: String? = null,
            binanceUrl: String? = null
        ): Intent =
            Intent(ctx, AlarmActivity::class.java).apply {
                if (!binanceUrl.isNullOrEmpty()) putExtra(EXTRA_BINANCE_URL, binanceUrl)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
                if (!ruleId.isNullOrEmpty()) putExtra(EXTRA_RULE_ID, ruleId)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
    }
}
