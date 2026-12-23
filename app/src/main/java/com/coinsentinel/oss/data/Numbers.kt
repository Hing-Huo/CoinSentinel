package com.coinsentinel.oss.data

/**
 * 用户输入与落盘数字的统一防线。
 *
 * 起因是一个能一路走到底的真实故障链：
 *
 * ```
 * 粘贴 "NaN" → toDoubleOrNull() 返回 NaN（不是 null）
 *            → 校验写成 `if (v <= 0) return`，而 NaN <= 0 是 false，校验通过
 *            → 存进 AppConfig / AlertRule
 *            → JSONObject.put(name, NaN) 抛 JSONException（AOSP 明确禁止）
 *            → saveConfig()/saveRules() 没有 try/catch，异常逃到主线程 → 闪退
 * ```
 *
 * 更麻烦的是那些「不崩、但静默失效」的分支：
 *  - `wallMaxDistPct` 变成 NaN → `dist <= NaN` 恒 false → 所有墙被过滤，大单监控不再有任何输出；
 *  - 规则 `threshold` 变成 NaN → `price >= NaN` 恒 false → 规则永久静默；
 *  - `wallMinUsd` 变成 NaN → `price * qty < NaN` 恒 false → 每一档都算大单。
 *
 * 三种表现完全不同，根因是同一个：**`Double` 的非法值能穿过 `<=` / `>=` 形式的校验**。
 * 所以校验不能靠调用方各自记得写，必须从解析这一层就掐掉。
 *
 * 软键盘打不出 "NaN"，但粘贴可以；"Infinity" 同样能过。这两个值不是「用户输错了」，
 * 而是「永远不该存在的配置」，所以这里直接当作无效输入处理，而不是钳位成某个边界值——
 * 钳位会让用户看到自己没输过的数字，反而更难理解。
 */
object Numbers {

    /**
     * 解析用户输入。
     *
     * @return 有效有限数；空串、非数字、NaN、±Infinity 一律返回 null
     */
    fun parse(text: CharSequence?): Double? =
        text?.toString()?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }

    /**
     * 落盘前兜底。
     *
     * 用于「已经进了内存的老配置」和「从 JSON 读回来的值」——那些不经过 [parse] 的路径。
     * 非法值退回 [def] 而不是 0.0：0 在多数阈值字段上是一个有语义的值
     * （0 距离 = 不限距离、0 阈值 = 永远满足），拿它兜底等于换一种方式静默出错。
     */
    fun sanitize(v: Double, def: Double): Double = if (v.isFinite()) v else def
}
