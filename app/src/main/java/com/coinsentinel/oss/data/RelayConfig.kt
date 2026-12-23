package com.coinsentinel.oss.data

/**
 * 单一中继配置入口。
 *
 * 本版本不内置任何中继地址：生效地址只来自用户在设置中填写的自定义中继，留空即未配置。
 * 未配置时核心行情/K 线与告警仍可直连交易所，依赖中继的扩展能力会提示未配置。
 */
object RelayConfig {

    enum class Source { CUSTOM, NONE }

    fun effectiveBase(userBase: String): String = RelayUrl.normalize(userBase)

    fun effectiveBase(): String = effectiveBase(Store.config.relayBase)

    fun configured(): Boolean = effectiveBase().isNotEmpty()

    fun source(userBase: String): Source =
        if (RelayUrl.normalize(userBase).isNotEmpty()) Source.CUSTOM else Source.NONE

    fun source(): Source = source(Store.config.relayBase)

    /** 返回 null 表示当前没有可用中继，调用方应给出“未配置中继”的明确提示。 */
    fun requireBase(): String? = effectiveBase().takeIf { it.isNotEmpty() }

    /** 仅返回用户自定义中继的脱敏地址（scheme://host），不包含路径 token。 */
    fun redacted(userBase: String): String = RelayUrl.redact(RelayUrl.normalize(userBase))

    fun redacted(): String = redacted(Store.config.relayBase)

    /** 给界面/诊断用的来源名称。 */
    fun displayName(userBase: String): String = when (source(userBase)) {
        Source.CUSTOM -> {
            val host = redacted(userBase)
            if (host.isEmpty()) "自定义中继" else "自定义中继 · $host"
        }
        Source.NONE -> "未配置（核心功能直连）"
    }

    fun displayName(): String = displayName(Store.config.relayBase)

    /** 兼容旧调用点：本版本没有内置地址需要清理，原样返回。 */
    fun sanitize(text: String): String = text
}
