package com.coinsentinel.oss.data

/**
 * 当前实际生效的数据源，供界面实时展示。
 *
 * 现货源由 RestPoller 在每轮取价时写入（币安 / Gate.io / 中转…），
 * 合约源由 FundingApi / InsightApi 在成功拿到数据后写入（币安中继 / Gate.io）。
 * 这里记录的是「实际用了哪个」，不是「配置想用哪个」。
 */
object DataSourceState {

    /** 现货实际源，空 = 还没取到数 */
    @Volatile
    var spot: String = ""

    /** 合约实际源，空 = 还没取到数 */
    @Volatile
    var futures: String = ""

    /** 中继所在区域（如 AMS / ORD），来自扩展中继信息接口；走 Gate 或参考中继时为空 */
    @Volatile
    var futuresRegion: String = ""

    fun futuresLabel(): String {
        if (futures.isEmpty()) return "未取数"
        return if (futuresRegion.isEmpty()) futures else "$futures·$futuresRegion"
    }

    /** 状态栏/通知用的一行摘要：行情 币安合约 · 费率 币安中继·AMS */
    fun summary(): String =
        "行情 ${spot.ifEmpty { "—" }} · 费率 ${futuresLabel()}"
}
