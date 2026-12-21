package com.coinsentinel.oss.service

/**
 * 告警页「暂停」菜单的档位。
 *
 * 单独抽出来是因为原来菜单项是**按下标算**的：
 * `mins[which - if (left > 0) 1 else 0]`。只要在某处多插一项，
 * 「暂停 2 小时」就会静默变成「暂停 30 分钟」——用户点错档还看不出来。
 * 现在菜单项是数据，点哪项就是哪项，不再有下标偏移。
 */
object MuteMenu {

    /** 主动暂停的档位（分钟）。不含「永不暂停」，那个是常驻配置不是一次性时长 */
    val PAUSE_MINUTES = intArrayOf(30, 120, 480)

    sealed class Item {
        /** 结束当前静音，立刻恢复响铃 */
        data class Resume(val fromStop: Boolean) : Item()

        /** 暂停指定分钟数 */
        data class Pause(val minutes: Int) : Item()

        /**
         * 「永不暂停」：把「停止响铃后的自动暂停」永久关掉。
         *
         * 这一项和上面两类不是一回事：上面是「**现在**安静多久」，
         * 这一项是「**以后每次**点停止响铃要不要顺带静音」。
         * 放在同一个菜单里，是因为用户被「停一条、后面三条全被吃掉」坑到时，
         * 一定是在这个按钮上找出路，不会想到去设置页翻。
         *
         * 语义唯一的红线：这里的「永不暂停」= **不再自动暂停**，
         * 与「永久暂停（一直静音到手动恢复）」差一个字、意思相反。
         * 因此菜单里**不存在**永久静音档，且本项文案必须带「停止响铃后」的限定语，
         * 不能只写三个字——否则用户会把它读成「一直静音」。
         */
        data class StopPauseForever(val currentMinutes: Int) : Item()
    }

    /**
     * 生成菜单。
     *
     * @param leftMinutes      当前剩余静音分钟数，0 = 没在暂停
     * @param fromStop         当前静音是否由「停止响铃」自动产生
     * @param stopPauseMinutes 当前的「停止后暂停」配置，0 = 永不暂停
     */
    fun items(leftMinutes: Int, fromStop: Boolean, stopPauseMinutes: Int): List<Item> {
        val out = ArrayList<Item>(PAUSE_MINUTES.size + 2)
        if (leftMinutes > 0) out.add(Item.Resume(fromStop))
        for (m in PAUSE_MINUTES) out.add(Item.Pause(m))
        out.add(Item.StopPauseForever(stopPauseMinutes))
        return out
    }

    fun label(item: Item): String = when (item) {
        is Item.Resume ->
            // 自动暂停和手动暂停的结束方式说清楚：前者是「这次到此为止」，后者是用户主动改主意
            if (item.fromStop) "立即恢复响铃（结束这次自动暂停）" else "取消暂停（现在恢复响铃）"
        is Item.Pause ->
            if (item.minutes >= 60) "暂停 ${item.minutes / 60} 小时" else "暂停 ${item.minutes} 分钟"
        is Item.StopPauseForever ->
            if (item.currentMinutes <= 0) {
                // 已关闭：再点一下回到默认档。不留「关掉就在这个入口回不去」的死角
                "永不暂停 ✓（再点一下改回：停止后静音 ${AlarmPolicy.DEFAULT_STOP_PAUSE_MIN} 分钟）"
            } else {
                // 必须带「停止响铃后」的限定语。只写「永不暂停」会被读成「永远静音」，
                // 与「永久暂停」差一个字、意思相反——菜单里既然没有永久静音档，
                // 就不能留一句可以被那样读的文案
                "永不暂停（停止响铃后不再静音 · 现 ${AlarmPolicy.stopPauseLabel(item.currentMinutes)}）"
            }
    }

    /**
     * 点「永不暂停」之后该写入的值。
     *
     * 0 = 永不暂停（默认档之前一直是 5 分钟）。已经是 0 时再点一下**改回默认档**：
     * 这一项在菜单里是唯一的开关，只能关不能开等于把用户堵在里面。
     */
    fun toggleTarget(currentMinutes: Int): Int =
        if (currentMinutes <= 0) AlarmPolicy.DEFAULT_STOP_PAUSE_MIN else 0

    fun labels(items: List<Item>): Array<String> = items.map { label(it) }.toTypedArray()
}
