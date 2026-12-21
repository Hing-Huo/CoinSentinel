package com.coinsentinel.core

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.coinsentinel.MainActivity

/**
 * 页面生命周期基类（重构 P2 公共层）。
 *
 * 为什么必须有它：旧代码里 alive/dismiss/tick 是每个页面各自实现的人肉约定，
 * 旋转屏幕时 Activity 直接销毁不走 Dialog 回调，60 秒轮询与广播就永久泄漏——
 * 这类 bug 在 EventsPage/ArchivePage 上反复修过。统一收编到基类后，
 * 页面只需要实现 show()，生命周期由基类和 MainActivity.onDestroy 保证。
 *
 * 使用方式：继承并实现 [show]；可选覆盖 [onHide]（全页 tab 用）。
 * MainActivity.onDestroy 对每个页面调 [dismiss]，清理逻辑幂等。
 */
abstract class PageController(protected val act: MainActivity) {

    /** 页面是否还活着：dismiss 之后所有回调直接丢弃，不写已销毁的视图 */
    @Volatile
    protected var alive = true

    protected val ui = Handler(Looper.getMainLooper())

    /** 弹窗式页面的对话框（全页 tab 为 null）：dismiss 时统一关闭 */
    protected var dialog: AlertDialog? = null

    // 全站统一色板：取值全部指向 [Palette]，页面不再各自声明同款常量。
    // 审计前这里是第三套暗色（GitHub 暗色 #E6EDF3/#8B949E/#6E7681），
    // 与主界面 paper_* 令牌、弹层 colors.xml 并存，同一语义四种取值。
    protected val cGold = Palette.ACCENT
    protected val cText = Palette.INK
    protected val cDim = Palette.INK2
    protected val cFaint = Palette.INK3
    protected val cRed = Palette.DOWN
    protected val cGreen = Palette.UP
    protected val cBlue = Color.parseColor("#58A6FF")

    protected val density by lazy { act.resources.displayMetrics.density }
    protected fun dp(v: Int): Int = (density * v).toInt()

    /** 弹窗式页面入口：子类实现视图构建与首次数据加载；全页 tab 不需要则不用覆盖 */
    open fun show() {}

    /** Activity 销毁兜底：与 Dialog 的 OnDismissListener 走同一条清理路径（幂等） */
    open fun dismiss() {
        alive = false
        ui.removeCallbacksAndMessages(null)
        // Activity 已在销毁中时窗口 token 可能失效，dismiss 会抛 BadTokenException；
        // 窗口随 Activity 一起回收即可，清理标记已在上面置好
        try {
            dialog?.dismiss()
        } catch (e: Exception) {
            // ignore
        }
    }

    /** 全页 tab 可见性钩子：弹窗式页面无需实现 */
    open fun onShow() {}
    open fun onHide() {}

    /** 副标题行右侧的小按钮（说明 / 刷新共用样式，旧页面各写一份的收编） */
    protected fun actionLink(text: String, onClick: () -> Unit): TextView = TextView(act).apply {
        this.text = text
        textSize = 10.5f
        setTextColor(cGold)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(8), dp(2), dp(2), dp(2))
        setOnClickListener { onClick() }
    }
}