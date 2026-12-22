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

    /**
     * 仅返回用户自定义中继的脱敏地址（scheme://host）。
     *
     * 内置默认服务的地址不在界面、日志或诊断中展示；调用方需要显示“当前用什么”
     * 时用 [displayName]，不要直接读 [builtinBase]。
     */
    fun redacted(userBase: String): String = RelayUrl.redact(RelayUrl.normalize(userBase))

    fun redacted(): String = redacted(Store.config.relayBase)

    /** 给界面/诊断用的来源名称：内置地址只显示“默认服务”，不暴露主机。 */
    fun displayName(userBase: String): String = when (source(userBase)) {
        Source.CUSTOM -> {
            val host = redacted(userBase)
            if (host.isEmpty()) "自定义中继" else "自定义中继 · $host"
        }
        Source.BUILTIN -> "默认服务"
        Source.NONE -> "未配置（核心功能直连）"
    }

    fun displayName(): String = displayName(Store.config.relayBase)

    /** 清理可能混入文案的内置服务地址/主机名，避免在状态、错误、诊断中泄露。 */
    fun sanitize(text: String): String {
        if (text.isEmpty() || !hasBuiltin()) return text
        var out = text
        val base = builtinBase
        if (base.isNotEmpty()) out = out.replace(base, "默认服务")
        val host = builtinHost
        if (host.isNotEmpty()) out = out.replace(host, "默认服务")
        return out
    }
}
