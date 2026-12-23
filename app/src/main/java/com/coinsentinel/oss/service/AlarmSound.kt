package com.coinsentinel.oss.service

import java.util.Locale

/**
 * 警报铃声的选取与校验。
 *
 * 为什么单独一个对象：铃声 URI 从系统选择器来，可能是 `content://`、`file://`
 * 或 `android.resource://`，也可能被用户清空（选「无」）。这些字符串会落盘到
 * SharedPreferences，下次启动读出来时**不保证仍然可播**（用户可能删了那个音频、
 * 卸载了提供它的应用）。所以「能不能用」必须在播放时兜底，而不是写入时假设。
 *
 * 这里只做**纯字符串**处理，不碰 `android.net.Uri`：单测跑在 JVM 上，
 * android.jar 里的方法是桩实现，一碰就抛 "Stub!"。
 */
object AlarmSound {

    /** 空字符串表示「跟随系统默认闹钟铃声」 */
    const val DEFAULT = ""

    /**
     * 允许的 URI 前缀白名单。
     *
     * 挡住的是「用户粘贴了 http://... 」或配置被手改成乱七八糟的内容：
     * MediaPlayer 遇到这种会抛异常，如果不拦，表现就是「换了铃声之后彻底不响」。
     */
    private val ALLOWED_SCHEMES = arrayOf(
        "content://",
        "file://",
        "android.resource://"
    )

    /**
     * 归一化：去空白、校验前缀，不合法一律退回默认。
     *
     * 注意**不做** URL 解码/重新编码 —— 系统给的 URI 原样存原样用，
     * 自作聪明地转义反而会让本来能播的地址播不出来。
     */
    fun normalize(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return DEFAULT
        val lower = v.lowercase(Locale.US)
        return if (ALLOWED_SCHEMES.any { lower.startsWith(it) }) v else DEFAULT
    }

    fun isDefault(uri: String?): Boolean = normalize(uri) == DEFAULT

    /**
     * 取不到真实标题时的兜底显示名。
     *
     * 用 URI 最后一段已经比「已自定义」有用得多：媒体库的 URI 末段通常是文件名或数字 ID，
     * 用户至少能看出换过没有。
     */
    fun fallbackLabel(uri: String?): String {
        val u = normalize(uri)
        if (u == DEFAULT) return "系统默认"
        val tail = u.substringAfterLast('/').substringBefore('?')
        return if (tail.isBlank()) "已自定义" else tail.take(28)
    }
}
