package com.coinsentinel.oss.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 币安合约的交易对别名。
 *
 * 币安合约对 meme 币普遍使用 1000 前缀（现货 PEPEUSDT → 合约 1000PEPEUSDT）。
 * 用户按现货习惯添加 PEPEUSDT 时，合约价/费率/持仓量都会查不到。
 *
 * 这里维护一份「需要 1000 前缀」的符号表：
 * - RestPoller 在批量取价发现缺失时学习并写入；
 * - FundingApi / InsightApi 读取，保证费率与洞察走同一个合约。
 *
 * 学习结果通过 [attachPersistence] 注入的钩子持久化（由 Store 接线）。
 * 不注入钩子时（单测环境）行为与原来完全一致：只在内存里记。
 * 不持久化的代价是重启后 meme 币要重新「两轮失败」才认出前缀，
 * 期间该币的合约价、费率、持仓全部为空。
 *
 * 纯 Kotlin、无 Android 依赖，方便单测。
 */
object SymbolAlias {

    private val need1000 = ConcurrentHashMap.newKeySet<String>()

    /** 由宿主注入的落盘钩子；null = 不持久化（单测） */
    @Volatile
    private var persistHook: ((Set<String>) -> Unit)? = null

    /**
     * 接上持久化。attach 时先把当前内容写一次——
     * 万一内存里已有学习成果（早于 attach 的调用），不能等下一次变更才落盘。
     */
    @Synchronized
    fun attachPersistence(persist: (Set<String>) -> Unit) {
        persistHook = persist
        persist(need1000.toSet())
    }

    fun markNeeds1000(symbol: String) {
        val s = symbol.trim().uppercase()
        // add 返回 false 表示已存在：不为重复标记白白写一次盘
        if (s.isNotEmpty() && need1000.add(s)) {
            persistHook?.invoke(need1000.toSet())
        }
    }

    /**
     * 撤销「需要 1000 前缀」的判断。
     *
     * 学习是单向的（只加不减），一旦因为某轮网络抖动把正常币种误判成需要前缀，
     * 之后就会一直用一个不存在的符号去请求，该币的合约价永久为空、且没有任何提示。
     * RestPoller 在「加了前缀仍然拿不到数据」时会调这里回滚。
     */
    fun unmark(symbol: String) {
        val s = symbol.trim().uppercase()
        if (s.isNotEmpty() && need1000.remove(s)) {
            persistHook?.invoke(need1000.toSet())
        }
    }

    fun has(symbol: String): Boolean = need1000.contains(symbol.trim().uppercase())

    /** 返回实际请求币安 fapi 时该用的符号 */
    fun futures(symbol: String): String {
        val s = symbol.trim().uppercase()
        return if (need1000.contains(s)) "1000$s" else s
    }

    /** 把交易所返回的符号还原成用户输入的符号（1000PEPEUSDT → PEPEUSDT） */
    fun toUserSymbol(exchangeSymbol: String): String {
        val s = exchangeSymbol.trim().uppercase()
        if (!s.startsWith("1000")) return s
        val stripped = s.removePrefix("1000")
        // 只有「剥掉 1000 后仍在关注列表里」才还原，避免误伤 1000SATS 这类原生名字
        return if (need1000.contains(stripped)) stripped else s
    }

    /** 单测与进程退出时用：既清内存也断开钩子 */
    @Synchronized
    fun clear() {
        persistHook = null
        need1000.clear()
    }
}
