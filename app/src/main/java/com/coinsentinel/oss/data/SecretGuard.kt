package com.coinsentinel.oss.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 敏感凭证的「保真守护」。
 *
 * ## 要防的是什么
 *
 * 推送凭证（Telegram Token 等）用 Android Keystore 加密后落盘。
 * Keystore 的密钥在以下场景会失效，但**用户数据还在**：
 *   - 换机后从备份恢复应用数据
 *   - 应用数据跨设备迁移
 *   - 厂商 ROM 重置 / 安全策略变更
 *
 * 此时解密会失败。旧实现里 `CryptoBox.decrypt` 失败返回空串，
 * 而 `Store.saveConfig` 紧接着就把 `encrypt("")` = `""` 写回磁盘——
 * **原那段还能救的密文被空串覆盖，用户的 Token 永久丢失**，
 * 而用户看到的只是「推送不工作了」。
 *
 * 另一个方向：加密失败时旧实现降级返回**明文**，
 * 于是凭证以明文躺在 SharedPreferences 里，同样没有任何提示。
 *
 * ## 三态（P0：凭证被永久清空）
 *
 * 旧实现用单个 `touched: Boolean` 表示「用户改过」。它无法区分
 * 「没读到凭证」和「用户清空成空」，于是出现过这条致命链路：
 *
 *  1. `Store.init` 里配置 JSON 解析抛异常 → 3 行 `secrets.load` 被整段跳过，
 *     `plain[field]` 为 null（`SecretGuard` 里根本没有这个字段）；
 *  2. 用户随便改一个设置 → `syncFrom(field, "")`，`null != ""` 成立 →
 *     标记 touched = true，明文写成空串；
 *  3. `persist` 命中「空 + touched」→ 返回 `""` 并落盘 →
 *     磁盘上三个 Token 的密文被 `""` 覆盖，**永久丢失**。
 *
 * 现在拆成两个布尔，互不推导：
 *  - [loaded]：该字段是否**装载成功**（load 跑过）。为 false 时内存里对它一无所知，
 *    任何情况下都不许改磁盘密文（[persist] 直接把 [storedCipher] 原样写回）。
 *  - [edited]：用户是否**真的编辑过**该字段。只有值真的变了才置位；
 *    `saveConfig` 每次保存都会对全部字段调 `syncFrom`，那不算编辑。
 *
 * 判定表（`persist` 的决策顺序）：
 *
 * | loaded | edited | 明文 | 结果 |
 * |--------|--------|------|------|
 * | false  | 任意   | 任意 | 原样写回磁盘密文（或空串），绝不覆盖 |
 * | true   | true   | 空   | `""` —— 用户主动清空 |
 * | true   | false  | 空   | 有原密文兜底 → 写回原密文；否则空 |
 * | true   | false  | 非空 | 明文没变 → 复用上次密文，不再走 Keystore |
 * | true   | true   | 非空 | 加密后写入；加密失败返回 null（不写该字段） |
 *
 * 顺带解决的性能问题：`saveConfig` 每次都要对 4 个凭证各做一次
 * Android Keystore 加密（一次 IPC，10–50ms）。而设置页里
 * 「大单阈值」这类输入框每敲一个字符就触发一次 saveConfig——
 * 主线程上连做 4 次 Keystore 加密 = 明显掉帧。
 * 这里缓存「明文 → 密文」的结果，没变就不重算。
 *
 * 本类是纯逻辑，不依赖 Android，可以在纯 JVM 单测里覆盖。
 * 实际的加解密由调用方注入。
 */
class SecretGuard {

    /** 字段名 → 原始密文。只在解密失败时写入，用户重新输入后移除。 */
    private val rawFallback = ConcurrentHashMap<String, String>()

    /** 字段名 → 当前明文值 */
    private val plain = ConcurrentHashMap<String, String>()

    /** 字段名 → 上次落盘的密文。明文没变就直接复用，不再走 Keystore */
    private val cachedCipher = ConcurrentHashMap<String, String>()

    /**
     * 字段名 → 磁盘上的原始密文**快照**（不管解密成败都记一份）。
     *
     * 作用是兜住 [loaded] 为 false 的情况：此时内存里没有该字段的明文，
     * 不能凭空生成新值，只能把磁盘原值原样写回。
     */
    private val storedCipher = ConcurrentHashMap<String, String>()

    /**
     * 三态之一：字段是否装载成功。
     *
     * 缺省为 false —— 表示 [load] 从没跑过（例如配置 JSON 在 load 之前就抛了异常）。
     * 这时候「内存里的空串」只是默认值，绝不能当成用户的编辑结果。
     */
    private val loaded = ConcurrentHashMap<String, Boolean>()

    /**
     * 三态之三：用户是否**真的编辑过**该字段。
     *
     * 只有 [set] / [syncFrom] / [clear] 中「值真的变了」才置位。
     * 这是「允许写空」的唯一凭证：没编辑过就必须保住原密文。
     */
    private val edited = ConcurrentHashMap<String, Boolean>()

    /**
     * 从磁盘读入一个凭证字段。
     *
     * 无论解密成功与否都会把该字段置为「已装载」，并记录磁盘原始密文快照；
     * 解密函数本身抛异常也按「解密失败」处理（保住原密文），不向上抛。
     *
     * @param decrypt 返回 null 表示解密失败（Keystore 失效、密文损坏等）
     */
    fun load(field: String, stored: String, decrypt: (String) -> String?) {
        // 先登记磁盘原值：即使下面的解密抛异常，persist 也能把它原样写回
        storedCipher[field] = stored
        edited.remove(field)
        if (stored.isEmpty()) {
            // 磁盘上没有该字段的值：明文就是空，且不是「解密失败」
            plain[field] = ""
            rawFallback.remove(field)
            cachedCipher.remove(field)
            loaded[field] = true
            return
        }
        val d = try {
            decrypt(stored)
        } catch (e: Exception) {
            null   // 解密器抛异常等价于解不开：走下面的保真分支
        }
        if (d == null) {
            // 解不开：保留原密文，明文置空。持久化时会写回原密文而不是空串。
            rawFallback[field] = stored
            plain[field] = ""
        } else {
            plain[field] = d
            cachedCipher[field] = stored
        }
        loaded[field] = true
    }

    /** 当前明文值（解密失败时为空串；没装载过也是空串） */
    fun value(field: String): String = plain[field] ?: ""

    /** 该字段是否装载成功。false 时 [persist] 不会改动磁盘密文 */
    fun isLoaded(field: String): Boolean = loaded[field] == true

    /**
     * 用户在界面上改了值。
     *
     * 只有真的和当前值不同才算「编辑过」——
     * [syncFrom] 每次保存都会调用全部字段，不能因此把没碰过的字段标记成编辑过。
     */
    fun set(field: String, v: String) {
        // 没装载过：不知道磁盘原值，不接受任何写入（否则空值会把密文冲掉）
        if (loaded[field] != true) return
        if (plain[field] == v) return
        plain[field] = v
        edited[field] = true
    }

    /**
     * 用外部真值同步明文（界面上改的是 config 对象，不是这里）。
     *
     * 值没变就不标记 edited——「没动过」和「主动清空成空」必须能区分开：
     * 前者要保住原密文，后者才允许写空。
     *
     * **未装载时直接忽略**：此刻 config 里的空串只是「内存默认值」，
     * 不是用户的编辑动作。这一条就是 P0「凭证被永久清空」的最后一道闸。
     */
    fun syncFrom(field: String, v: String) {
        if (loaded[field] != true) return
        if (plain[field] == v) return
        plain[field] = v
        edited[field] = true
    }

    /** 该字段当前是否处于「解密失败、等待用户重新输入」状态 */
    fun isBroken(field: String): Boolean = rawFallback.containsKey(field)

    /** 旧版明文/其他未加密存储需要下一次保存时重新加密；加密失败仍回退原值。 */
    fun markNeedsReencrypt(field: String) {
        if (loaded[field] == true && !plain[field].isNullOrEmpty()) edited[field] = true
    }

    /** 所有处于失效状态的字段名 */
    fun brokenFields(): Set<String> = rawFallback.keys.toSet()

    /**
     * 生成要落盘的值。
     *
     * @param encrypt 返回 null 表示加密失败
     * @return 该字段应当写入磁盘的字符串；null 表示**不要写**这个字段
     *   （调用方应保留磁盘上的旧值）
     */
    fun persist(field: String, encrypt: (String) -> String?): String? {
        // 三态一：未装载 → 内存里对这个字段一无所知。
        // 任何「清空 / 重新加密」都可能把还能救的密文冲掉，只能原样写回磁盘值。
        if (loaded[field] != true) {
            return storedCipher[field] ?: ""
        }
        val p = plain[field] ?: return null
        val fb = rawFallback[field]
        val userEdited = edited[field] == true
        // 用户真的编辑过 + 值为空 = 明确清空 → 写空串，不能拿密文格式的空值糊弄
        if (p.isEmpty() && userEdited) {
            rawFallback.remove(field)
            cachedCipher.remove(field)
            edited.remove(field)
            return ""
        }
        // 用户没编辑过 + 之前解密失败 → 写回原密文，保住它
        if (p.isEmpty() && fb != null) return fb
        // 明文没变 → 复用上次的密文，不重复走 Keystore
        if (!userEdited) {
            cachedCipher[field]?.let { if (it == fb || fb == null) return it }
        }
        val enc = encrypt(p)
        if (enc == null) {
            // 加密失败：不能写新明文，但 Store.saveConfig 是整份 JSON 覆盖，
            // 返回 null 会让字段从新 JSON 里消失。这里显式回退到旧密文（刚解密成功时
            // cachedCipher 里仍有旧值），没有旧值才写空；edited 保持 true，下次保存重试。
            return cachedCipher[field] ?: fb ?: ""
        }
        rawFallback.remove(field)
        cachedCipher[field] = enc
        edited.remove(field)
        return enc
    }

    /** 用户显式清空某个字段（此时不应该再写回原密文） */
    fun clear(field: String) {
        // 没装载过时连「清空」都不允许：那会把磁盘上唯一的密文抹掉。
        // UI 需要提示「凭证读取异常」而不是让用户以为清空生效了。
        if (loaded[field] != true) return
        plain[field] = ""
        edited[field] = true
        rawFallback.remove(field)
    }
}
