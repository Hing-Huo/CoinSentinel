package com.coinsentinel.oss.data

import com.coinsentinel.oss.BuildConfig

/**
 * 单一中继配置入口。
 *
 * 生效地址优先级：用户自定义 > 构建时内置（仅 cloud flavor）> 未配置。
 * 默认地址不会写入用户配置；selfhosted 构建的 [builtinBase] 恒为空。
 */
object RelayConfig {

    enum class Source { CUSTOM, BUILTIN, NONE }

    /** 构建时注入的内置中继；selfhosted 恒为空串 */
    val builtinBase: String
        get() = RelayUrl.normalize(BuildConfig.DEFAULT_RELAY_BASE)

    /** 构建时可选注入的内置中继种子 IP；公开仓库不含真实值 */
    val builtinSeedIp: String
        get() = BuildConfig.DEFAULT_RELAY_SEED_IP.trim()

    /** 内置中继 host（无内置或解析失败时为空串） */
    val builtinHost: String
        get() = try {
            (java.net.URI(builtinBase).host ?: "").lowercase()
        } catch (e: Exception) {
            ""
        }

    fun hasBuiltin(): Boolean = builtinBase.isNotEmpty()

    fun effectiveBase(userBase: String): String =
        RelayUrl.normalize(userBase).ifEmpty { builtinBase }

    fun effectiveBase(): String = effectiveBase(Store.config.relayBase)

    fun configured(): Boolean = effectiveBase().isNotEmpty()

    fun source(userBase: String): Source = when {
        RelayUrl.normalize(userBase).isNotEmpty() -> Source.CUSTOM
        builtinBase.isNotEmpty() -> Source.BUILTIN
        else -> Source.NONE
    }

    fun source(): Source = source(Store.config.relayBase)

    /** 返回 null 表示当前没有可用中继，调用方应给出“未配置中继”的明确提示。 */
    fun requireBase(): String? = effectiveBase().takeIf { it.isNotEmpty() }

    fun redacted(): String = RelayUrl.redact(effectiveBase())
}
