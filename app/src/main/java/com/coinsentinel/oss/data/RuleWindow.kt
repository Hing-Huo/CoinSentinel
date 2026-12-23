package com.coinsentinel.oss.data

/**
 * 观察窗口的夹取入口（保留这个薄壳，单测与调用方都还按 `RuleWindow.clamp` 用）。
 *
 * 真正的规则已经搬到 [RuleSpec.fixWindow]：窗口能填多大是**产品定义**，
 * 跟类型绑在一起，不该在核心代码里堆一串 `when`。加一种规则时只改它自己的 spec。
 *
 * **踩过的坑**：这里原来判「超过 24 小时」用的是 `>`，于是 86400
 * 落进「36 分钟 ~ 24 小时」那一档被改成 2100——任何 24h 涨跌规则
 * 只要在编辑框里点一次保存，就静默变成 35 分钟规则。
 */
object RuleWindow {

    /**
     * 本地价格队列能覆盖的最长窗口（秒）。
     *
     * **必须 ≤ `RuleEngine.HISTORY_WINDOW_SEC`，但不要求相等。**
     *
     * 2026-11-05 解耦：队列长度为了放量规则的基线延长到 65 分钟
     * （10 分钟窗口要取 60 分钟前的点），但用户能设的涨跌幅窗口仍是 35 分钟。
     * 两者绑成同一个数会让「把队列拉长」顺带变成「CHANGE 可以设 1 小时」——
     * 那不是需求，是副作用。
     *
     * 放在这里是为了让 data 层不反向依赖 engine——常量本身属于「界面上能填多少」的产品约束。
     */
    const val TICK_HISTORY_SEC = 35 * 60

    /** 夹取结果：[windowSec] 是真正保存的值，[hint] 非空时应当提示用户 */
    data class Fix(val windowSec: Int, val hint: String? = null)

    fun clamp(type: RuleType, raw: Int): Fix = RuleSpecs.of(type).fixWindow(raw)
}
