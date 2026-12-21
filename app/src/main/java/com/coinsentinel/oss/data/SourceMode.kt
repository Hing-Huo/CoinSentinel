package com.coinsentinel.oss.data

/**
 * 数据源取值归一化与迁移。
 *
 * 历史背景：v1.5x 之前只有一个 `futuresSource` 开关，同时决定「合约价格」和
 * 「资金费率 / 持仓量」两条链路的数据源。部署文档一直建议
 * 「价格走 Gate 直连（不占中继额度）、只让费率与持仓量走中继」，
 * 但一个开关做不到这件事——选 gate 连币安费率也一起丢了。
 *
 * v1.53 起拆成两个键：
 *   - [AppConfig.priceSource]：合约价格（RestPoller 的合约腿）
 *   - [AppConfig.metaSource] ：费率 / 持仓量 / 多空结构（FundingApi / InsightApi）
 *
 * 老用户的配置里只有 `futuresSource`，首次读取时两边都继承它，
 * 保证升级后行为完全不变，之后可以各改各的。
 */
object SourceMode {

    const val AUTO = "auto"
    const val BINANCE = "binance"
    const val GATE = "gate"

    /** 只接受三个合法值，其余（空串、脏数据、旧版本遗留）一律按 auto 处理 */
    fun normalize(v: String?): String = when (v) {
        BINANCE -> BINANCE
        GATE -> GATE
        else -> AUTO
    }

    /**
     * 解析出 (价格源, 指标源)。
     *
     * 只有**两个新键都缺失**时才启用旧键兜底——那才是真正的老配置。
     * 单键缺失只可能是配置损坏（两个键是同一次 `saveConfig` 写进同一段 JSON 的），
     * 这时若拿旧键同时补两个，会把价格源的取值"串"到指标源上：
     * 用户明明把指标切到了 Gate，一次损坏就悄悄回到 auto，重新开始吃中继额度。
     */
    fun resolve(price: String?, meta: String?, legacy: String?): Pair<String, String> {
        val priceMissing = price.isNullOrBlank()
        val metaMissing = meta.isNullOrBlank()
        if (priceMissing && metaMissing) {
            val l = normalize(legacy)
            return l to l
        }
        return normalize(price) to normalize(meta)
    }

    /** 是否允许价格链路由中继承担（auto / binance 且已配置中继地址） */
    fun priceViaRelay(priceSource: String, relayConfigured: Boolean): Boolean =
        relayConfigured && normalize(priceSource) != GATE

    /** 是否允许指标链路由中继承担 */
    fun metaViaRelay(metaSource: String, relayConfigured: Boolean): Boolean =
        relayConfigured && normalize(metaSource) != GATE

    /** 界面上展示的名字 */
    fun label(mode: String): String = when (normalize(mode)) {
        BINANCE -> "币安"
        GATE -> "Gate.io"
        else -> "自动"
    }
}
