package com.coinsentinel.oss.core

import android.graphics.Color

/**
 * 次级页面（事件 / 存档 / 阅读器 / 洞察 / 情绪 / 基线 / 急变 / 术语）的统一调色板。
 *
 * ## 为什么需要它
 *
 * 审计前这些页面各自硬编码颜色，一共并存**四套暗色主题**：
 *
 * | 来源 | 页面底 | 卡片 | 次文字 | 主文字 |
 * |---|---|---|---|---|
 * | 主界面 design_tokens（paper_*） | #131313 | #1B1B1D | #A5A19D | #FFFFFF |
 * | 旧 colors.xml（弹层 / 闹钟 / 遗留） | #0B0E11 | #171B21 | #848E9C | #EAECEF |
 * | GitHub 暗色（事件/存档/阅读器/背离/术语） | #0A0A0A | #161B22 | #8B949E | #E6EDF3 |
 * | 中性灰（急变页） | #161618 | #1E1E20 | #AAA39A | #EEE9E1 |
 *
 * 同一语义四种取值，改一处视觉要改七处；更麻烦的是「哪个灰是次文字」在不同页面
 * 并不一致，用户跨页会看到亮度跳变。
 *
 * ## 口径
 *
 * 次级页面统一采用**主界面 paper_* 令牌**的取值（本文件是它在代码里的唯一入口）。
 *
 * 放在 core 而不是 ui：UiKit 与 PageController（core 层）也要用，
 * 让 core 反向依赖 ui 会把分层弄反。
 * 弹层 / 闹钟仍用 `colors.xml`（它们是独立的深色浮层，语义上不属于页面体系）。
 *
 * ## 不在统一范围内
 *
 * **涨跌 / 买卖色不动**。主界面有「红涨 / 绿涨」开关（MarketAdapter.redUp，默认红涨），
 * 各页面的 C_UP / C_DOWN 还被复用为买卖方向色，语义与页面相关，贸然统一会翻转含义。
 * 这部分留作后续单独处理。
 */
object Palette {

    // ── 背景与卡片（= design_tokens 的 paper_*）────────────────────────
    /** 页面底 */
    const val BG = 0xFF131313.toInt()

    /** 卡片底 */
    const val CARD = 0xFF1B1B1D.toInt()

    /** 卡片描边 */
    const val CARD_STROKE = 0xFF2F2C28.toInt()

    /** 全屏浮层底（阅读器等需要比页面更暗的场景） */
    const val OVERLAY_BG = 0xFF0B0E11.toInt()

    // ── 文字三级（= paper_ink / paper_ink2 / paper_ink3）────────────────
    /** 主文字 */
    const val INK = 0xFFFFFFFF.toInt()

    /** 次文字 */
    const val INK2 = 0xFFA5A19D.toInt()

    /** 第三级文字 / 禁用态 */
    const val INK3 = 0xFF8A867F.toInt()

    /** 指标数值：比主文字暗一档 */
    const val VALUE = 0xFFBDB9B3.toInt()

    // ── 强调 ───────────────────────────────────────────────────────────
    /** 强调金（= brick），选中 / 徽标 / 分区标题 */
    const val ACCENT = 0xFFD4B572.toInt()

    /** 暗一档的强调金，急变页这类需要克制强调的页面用 */
    const val ACCENT_SOFT = 0xFFC9A876.toInt()

    /** 提醒 / 窗口外 / 注意 */
    const val WARN = 0xFFC08A2E.toInt()

    // ── 涨跌（= paper_down / up_green）─────────────────────────────────
    //
    // 只给「明确是涨跌语义」的地方用（如 statusText 的失败态）。
    // 各页面现有的 C_UP / C_DOWN 还被复用为买卖方向色，语义与页面相关，
    // 本次不动；统一前需要先逐页确认含义，否则会翻转红绿。
    /** 跌 / 失败 / 卖 */
    const val DOWN = 0xFFC4584F.toInt()

    /** 涨 / 成功 / 买 */
    const val UP = 0xFF4C9E74.toInt()

    /** 由强调色派生的半透明描边（急变页卡片用） */
    fun strokeOf(color: Int, alpha: Int = 77): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
