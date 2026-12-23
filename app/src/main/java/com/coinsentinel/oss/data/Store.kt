package com.coinsentinel.oss.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CopyOnWriteArrayList

object Store {
    private const val PREF_NAME = "coinsentinel"
    private const val K_SYMBOLS = "symbols"
    private const val K_RULES = "rules"
    private const val K_CONFIG = "config"
    private const val K_SYMBOL_MODES = "symbolModes"
    private const val K_SYMBOL_ALIAS = "symbolAlias1000"

    /** 首次运行时刻：告警成本估算要知道"数据从什么时候开始覆盖"，否则会把 2 小时样本当 7 天 */
    private const val K_FIRST_RUN = "firstRunAt"

    /**
     * 凭证原串备份键。
     *
     * 配置 JSON 解析失败时（磁盘损坏、手工改坏、跨版本结构变化），
     * 旧实现是 `catch { // ignore }` 静默回落到默认值——
     * 而内存里已经是默认值了，下一次任意一次 saveConfig 就会把默认值写回磁盘，
     * **用户的真实配置被永久覆盖**。这里把原始串挪到这个键里保住，
     * 解析失败时至少还能捞回来。
     */
    private const val K_CONFIG_BACKUP = "config_raw_backup"

    /** 开源版一次性迁移标记：清空旧版遗留的私有中继字段与已删除功能配置 */
    private const val K_OPEN_SOURCE_MIGRATED = "openSourceRelayMigratedV1"

    /** 规则串解析失败时把原文挪到这里：磁盘数据还在，不至于"一次损坏全丢" */
    private const val K_RULES_BACKUP = "rules_raw_backup"

    private var sp: SharedPreferences? = null

    /** 首次运行时刻（毫秒）。成本估算用它判断"数据实际覆盖了多久" */
    @Volatile
    var firstRunAt: Long = 0L
        private set

    /** 凭证保真守护：解密失败时保住原密文，不让空串覆盖它 */
    private val secrets = SecretGuard()

    /**
     * 三个凭证字段是否都装载完成。
     *
     * false 表示 [init] 里的 [loadSecrets] 没跑成功（理论上不会发生，
     * 但配置解析异常链路上曾因此清空过用户 Token）。为 false 时
     * `saveConfig` 只会在磁盘原值上原样写回，不会改动任何密文；
     * UI 可以据此提示「凭证读取异常」，而不是让用户以为他清空了设置。
     */
    val secretsLoaded: Boolean
        get() = secrets.isLoaded(F_TG_TOKEN) &&
            secrets.isLoaded(F_TG_CHAT) &&
            secrets.isLoaded(F_PP_TOKEN)

    /** 配置解析是否失败过（true 表示内存里的是默认值，磁盘上可能有原始数据） */
    @Volatile
    var configLoadFailed = false
        private set

    /**
     * 规则读取是否出过问题（整串或某一条解析失败）。
     *
     * 原文已备份到 `rules_raw_backup`；UI 只需要提示用户一次"规则可能不全"，
     * 而不是让他以为规则是自己消失的。
     */
    @Volatile
    var rulesLoadFailed = false
        private set

    val symbols = CopyOnWriteArrayList<String>()
    val rules = CopyOnWriteArrayList<AlertRule>()

    /** 凭证字段名（SecretGuard 的键） */
    const val F_TG_TOKEN = "tgToken"
    const val F_TG_CHAT = "tgChatId"
    const val F_PP_TOKEN = "pushplusToken"

    /** 每个币种单独的数据源模式：futures=合约 / spot=现货。未设置则跟随全局开关 */
    val symbolModes = java.util.concurrent.ConcurrentHashMap<String, String>()
    var config: AppConfig = AppConfig()
        private set

    /**
     * 配置 JSON 解析失败时，磁盘上那份原始串的备份。
     *
     * 解析失败意味着内存里现在是默认值，一旦有任何一次 saveConfig 就会把默认值写回去。
     * 这里留一份原始串，让 [recoverConfigBackup] 能把它捞回来。
     */
    @Volatile
    private var configBackupRaw: String? = null

    /**
     * 从备份恢复配置。
     *
     * 返回 true 表示恢复成功（config 已更新），false 表示备份也解析不了。
     * 供 UI 在检测到 [configLoadFailed] 时提示用户「配置读取异常，已尝试恢复」。
     */
    fun recoverConfigBackup(): Boolean {
        val raw = configBackupRaw ?: return false
        return try {
            val o = JSONObject(raw)
            // 只做一次轻量校验：能解析成对象、且至少含一个我们认识的键
            if (o.length() == 0) return false
            configLoadFailed = false
            configBackupRaw = null
            // 让下一次 init 走完整解析流程重建 config；备份键一并清掉，
            // 否则下次启动 init 又会把这份已恢复的原文读回 configBackupRaw
            sp?.edit()?.putString(K_CONFIG, raw)?.remove(K_CONFIG_BACKUP)?.apply()
            true
        } catch (e: Exception) {
            false
        }
    }

    val DEFAULT_SYMBOLS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "BNBUSDT")

    /**
     * 解析磁盘上的自选币种串。
     *
     * - null（从未保存过）→ 默认自选
     * - **合法的空数组 → 保持为空**。用户删光币种是明确意图；
     *   旧实现在这里补回默认 4 个币，用户看到的就是「删掉的币重启后自己回来了」。
     * - 串损坏（写坏/截断/空串）→ 默认自选，至少有行情可看
     */
    internal fun parseSymbols(raw: String?): List<String> {
        if (raw == null) return ArrayList(DEFAULT_SYMBOLS)
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "")
                if (s.isNotEmpty()) out.add(s)
            }
            out
        } catch (e: Exception) {
            ArrayList(DEFAULT_SYMBOLS)
        }
    }
    val POPULAR = listOf(
        "BTCUSDT", "ETHUSDT", "BNBUSDT", "SOLUSDT", "XRPUSDT", "DOGEUSDT",
        "ADAUSDT", "AVAXUSDT", "LINKUSDT", "TONUSDT", "SUIUSDT", "PEPEUSDT"
    )

    fun init(ctx: Context) {
        if (sp != null) return
        val p = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        sp = p
        // 首次运行时刻只写一次。老版本升上来时这里是"升级后第一次启动"，
        // 于是接下来两天成本估算会显示"样本不足"——这是诚实的，总比拿 2 小时样本
        // 外推全年（低估 84 倍）好。
        firstRunAt = p.getLong(K_FIRST_RUN, 0L).takeIf { it > 0L } ?: run {
            val t = System.currentTimeMillis()
            p.edit()?.putLong(K_FIRST_RUN, t)?.apply()
            t
        }

        val symRaw = p.getString(K_SYMBOLS, null)
        symbols.addAll(parseSymbols(symRaw))

        // 每币种数据源模式
        val modeRaw = p.getString(K_SYMBOL_MODES, null)
        if (!modeRaw.isNullOrEmpty()) {
            try {
                val o = JSONObject(modeRaw)
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = o.optString(k, "")
                    if (v == "futures" || v == "spot") symbolModes[k] = v
                }
            } catch (e: Exception) {
                // ignore
            }
        }

        val ruleRaw = p.getString(K_RULES, null)
        if (!ruleRaw.isNullOrEmpty()) {
            try {
                val arr = JSONArray(ruleRaw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    // 单条坏掉只丢这一条：整循环共用一个 catch 的话，
                    // 第 3 条字段损坏会让后面所有规则一起消失
                    try {
                        rules.add(AlertRule.fromJson(o))
                    } catch (e: Exception) {
                        rulesLoadFailed = true
                        android.util.Log.e("Store", "rule #$i parse failed, skipped", e)
                    }
                }
            } catch (e: Exception) {
                // 整串解析失败（写坏 / 截断 / 旧版本结构）：把原文备份下来，
                // 至少还能用 adb 捞出来手工修复。旧实现只 ignore —— 内存里是空表，
                // 用户下一次新增规则 saveRules() 就用"只有一条"覆盖磁盘，全部规则永久消失。
                rulesLoadFailed = true
                android.util.Log.e("Store", "rules parse failed, raw backed up", e)
                try {
                    p.edit()?.putString(K_RULES_BACKUP, ruleRaw)?.apply()
                } catch (e2: Exception) {
                    // ignore
                }
            }
        }

        // 上一次进程解析失败时留下的原文备份：读回内存。
        // 原来 configBackupRaw 只在解析失败的那个进程里活着，一重启就丢，
        // recoverConfigBackup() 从此永远返回 false——备份躺在磁盘上却没人能取。
        try {
            if (configBackupRaw == null) {
                p.getString(K_CONFIG_BACKUP, null)?.let { configBackupRaw = it }
            }
        } catch (e: Exception) {
            // ignore
        }

        val cfgRaw = p.getString(K_CONFIG, null)

        // 凭证装载必须独立于配置解析，并且在解析**之前**完成。
        //
        // 旧实现把 secrets.load 写在 JSONObject(cfgRaw) 的 try 块中间：一旦解析抛异常
        // （磁盘损坏、手工改坏、跨版本结构变化），这三行被整段跳过，SecretGuard 里
        // 连 plain[field] 都不存在。随后用户随便改一次设置 → saveConfig →
        // syncFrom(field, 默认空串) 把「null != ""」判成「用户改过」→ persist 写 ""，
        // 磁盘上三个 Token 的密文被空串覆盖，永久丢失。
        //
        // 这里把它提到 try 之外，内部自己兜异常（decrypt 抛异常也当解密失败处理），
        // 效果等价于 try/finally：无论 JSONObject 成功还是抛异常，凭证都照常装载。
        val legacySecrets = loadSecrets(cfgRaw)

        if (!cfgRaw.isNullOrEmpty()) {
            try {
                val o = JSONObject(cfgRaw)
                // 价格源 / 指标源：新键优先，缺失时继承旧的单一 futuresSource
                val (resolvedPrice, resolvedMeta) = SourceMode.resolve(
                    optStringOrNull(o, "priceSource"),
                    optStringOrNull(o, "metaSource"),
                    optStringOrNull(o, "futuresSource")
                )
                // 敏感凭证已在上面 loadSecrets(cfgRaw) 中装载（解密失败时原密文已由
                // SecretGuard 保住）；这里只取明文值构造 config，绝不在这里重做 load，
                // 否则解析异常时又会漏掉装载。
                config = AppConfig(
                    tgToken = secrets.value(F_TG_TOKEN),
                    tgChatId = secrets.value(F_TG_CHAT),
                    pushplusToken = secrets.value(F_PP_TOKEN),
                    enableLocal = o.optBoolean("enableLocal", true),
                    alarmMaxMin = o.optInt(
                        "alarmMaxMin",
                        com.coinsentinel.oss.service.AlarmPolicy.DEFAULT_MAX_MIN
                    ),
                    stopPauseMin = o.optInt(
                        "stopPauseMin",
                        com.coinsentinel.oss.service.AlarmPolicy.DEFAULT_STOP_PAUSE_MIN
                    ),
                    nightQuiet = o.optBoolean("nightQuiet", false),
                    nightFromHour = o.optInt(
                        "nightFromHour",
                        com.coinsentinel.oss.service.NightPolicy.DEFAULT_FROM
                    ),
                    nightToHour = o.optInt(
                        "nightToHour",
                        com.coinsentinel.oss.service.NightPolicy.DEFAULT_TO
                    ),
                    enableTg = o.optBoolean("enableTg", false),
                    enablePushplus = o.optBoolean("enablePushplus", false),
                    redUp = o.optBoolean("redUp", true),
                    sound = o.optBoolean("sound", true),
                    alarmSoundUri = com.coinsentinel.oss.service.AlarmSound.normalize(
                        o.optString("alarmSoundUri", "")
                    ),
                    vibrate = o.optBoolean("vibrate", true),
                    jumpDowngrade = o.optBoolean("jumpDowngrade", true),
                    futures = o.optBoolean("futures", true),
                    priceModeMigrated = o.optBoolean("priceModeMigrated", false),
                    autoStart = o.optBoolean("autoStart", true),
                    restOnly = o.optBoolean("restOnly", false),
                    relayBase = o.optString("relayBase", ""),
                    priceSource = resolvedPrice,
                    metaSource = resolvedMeta,
                    sourceSplitMigrated = o.optBoolean("sourceSplitMigrated", false),
                    refreshSec = o.optInt("refreshSec", 1),
                    refreshMigrated = o.optBoolean("refreshMigrated", false),
                    sparkIntervalSec = SparkInterval.normalize(o.optInt("sparkIntervalSec", SparkInterval.DEFAULT)),
                    disconnectAlertMin = o.optInt("disconnectAlertMin", 5),
                    heartbeatHours = o.optInt("heartbeatHours", 0),
                    marketSort = o.optInt("marketSort", 0),
                    binanceJump = o.optBoolean("binanceJump", true),
                    binanceJumpTypes = o.optString("binanceJumpTypes", BinanceJumpType.ALL_KEYS)
                )
                // 三个一次性迁移合并成一次落盘：每次 saveConfig 都要对 4 个凭证
                // 走一遍 Android Keystore 加密，极老配置首启会连做三遍
                var migrated = false
                // v1.36 起默认合约行情：老配置只在首次升级时迁移一次
                if (!o.optBoolean("priceModeMigrated", false)) {
                    config.futures = true
                    config.priceModeMigrated = true
                    migrated = true
                }
                // v1.38 起默认 1 秒刷新：老配置只在首次升级时迁移一次
                if (!o.optBoolean("refreshMigrated", false)) {
                    config.refreshSec = 1
                    config.refreshMigrated = true
                    migrated = true
                }
                // v1.53 把单一 futuresSource 拆成 priceSource + metaSource：
                // 首次升级时两边都继承旧值（行为不变），随后用户可以单独把价格切到 Gate 省额度
                if (!o.optBoolean("sourceSplitMigrated", false)) {
                    config.sourceSplitMigrated = true
                    migrated = true
                }
                if (migrated || legacySecrets) saveConfig()
                if (healConfig() && !migrated && !legacySecrets) saveConfig()
            } catch (e: Exception) {
                // 配置 JSON 解析失败：内存里现在还是默认值（AppConfig()），
                // 而磁盘上那串数据还在。旧实现直接 ignore，
                // 于是下一次任意 saveConfig 就把默认值写回去覆盖掉——
                // 用户的真实配置（费率源、阈值、Token…）永久丢失，还没有任何提示。
                //
                // 修法：把原始串挪到备份键保住，标记 configLoadFailed，
                // 并**不**立刻用默认值覆盖磁盘。
                //
                // 凭证不在这条链路上受损：loadSecrets(cfgRaw) 已在本 try 之前执行，
                // 原密文/明文都已进 SecretGuard（解不开时走 rawFallback 兜底），
                // 后续 saveConfig 只会原样写回，不会再出现「默认空串覆盖密文」。
                android.util.Log.w("Store", "config parse failed, keep raw backup", e)
                configLoadFailed = true
                configBackupRaw = cfgRaw
                // 凭证已由 loadSecrets 装载，这里回填进 config：
                // 既让设置页继续显示已存的 Token（而不是默认空串），
                // 也保证内存里 config 与 SecretGuard 的明文一致。
                config.tgToken = secrets.value(F_TG_TOKEN)
                config.tgChatId = secrets.value(F_TG_CHAT)
                config.pushplusToken = secrets.value(F_PP_TOKEN)
                try {
                    p.edit()?.putString(K_CONFIG_BACKUP, cfgRaw)?.apply()
                } catch (e2: Exception) {
                    // ignore
                }
            }
        }

        // 合约别名学习结果持久化：不落盘的话，重启后 meme 币（PEPE → 1000PEPE）
        // 要重新经历「两轮失败 → 学习」，期间该币的合约价/费率/持仓全是空的，
        // 用户看到的正好是「重启之后 PEPE 不刷新」。
        // 先加载、再 attach：attach 时会把已加载内容回写一次，顺序反了会把刚读的覆盖成空表。
        try {
            val aliasRaw = p.getString(K_SYMBOL_ALIAS, null)
            if (!aliasRaw.isNullOrEmpty()) {
                val arr = JSONArray(aliasRaw)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotEmpty()) SymbolAlias.markNeeds1000(s)
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        SymbolAlias.attachPersistence { set ->
            val arr = JSONArray()
            set.forEach { arr.put(it) }
            sp?.edit()?.putString(K_SYMBOL_ALIAS, arr.toString())?.apply()
        }

        // 读回来的配置也要过一遍：手改过配置文件、或旧版本写进过 NaN 的，
        // 这里就修掉。否则它会在整个运行期生效，而用户看到的只是
        // 「大单一条都不报」这种毫无线索的现象。
        healConfig()

        // 开源版一次性迁移：清空旧版遗留的中继字段（可能指向私有服务器），
        // 删除已移除功能的配置。默认中继不会写进用户配置。
        // 解析失败时跳过，避免覆盖磁盘上尚未救回的原文。
        if (!configLoadFailed) {
            try {
                if (!p.getBoolean(K_OPEN_SOURCE_MIGRATED, false)) {
                    config.relayBase = ""
                    p.edit()?.putBoolean(K_OPEN_SOURCE_MIGRATED, true)?.apply()
                    saveConfig()
                }
            } catch (e: Exception) {
                android.util.Log.w("Store", "open-source migration failed", e)
            }
        }
    }

    /** org.json 没有「键缺失就返回 null」的读法，自己包一层，避免 optString(name, null) 的类型告警 */
    private fun optStringOrNull(o: JSONObject, key: String): String? =
        if (o.has(key) && !o.isNull(key)) o.optString(key) else null

    /**
     * 装载三个推送凭证（Telegram Token / ChatId / PushPlus Token）。
     *
     * 与配置 JSON 解析**完全解耦**：解析失败时同样要调用，所以凭证原值不走
     * `JSONObject` 的结果，而是从 [cfgRaw] 单独抽取——先按 JSON 对象读，
     * 读不出来再用正则从原始串里捞。这是 P0「凭证被永久清空」的第一道闸：
     * 只要 load 跑过，[SecretGuard.syncFrom] 就不会把「没读到」当成「用户清空」。
     */
    private fun loadSecrets(cfgRaw: String?): Boolean {
        var tgToken = ""
        var tgChatId = ""
        var ppToken = ""
        var legacyPlain = false
        if (!cfgRaw.isNullOrEmpty()) {
            try {
                val o = JSONObject(cfgRaw)
                tgToken = o.optString(F_TG_TOKEN, "")
                tgChatId = o.optString(F_TG_CHAT, "")
                ppToken = o.optString(F_PP_TOKEN, "")
            } catch (e: Exception) {
                // 整串解析不了（正是旧实现漏掉 load 的那条分支）：改从原文里抽字段。
                // 值都是 JSONObject 写出的字符串，正则能安全取回。
                tgToken = extractRawStringField(cfgRaw, F_TG_TOKEN)
                tgChatId = extractRawStringField(cfgRaw, F_TG_CHAT)
                ppToken = extractRawStringField(cfgRaw, F_PP_TOKEN)
                // 只记「是否抽到」，绝不把凭证明文/密文写进日志
                android.util.Log.w(
                    "Store",
                    "config JSON broken; secrets recovered from raw: " +
                        "tg=${tgToken.isNotEmpty()} chat=${tgChatId.isNotEmpty()} pp=${ppToken.isNotEmpty()}"
                )
            }
        }
        try {
            secrets.load(F_TG_TOKEN, tgToken) { CryptoBox.decryptOrNull(it) }
            secrets.load(F_TG_CHAT, tgChatId) { CryptoBox.decryptOrNull(it) }
            secrets.load(F_PP_TOKEN, ppToken) { CryptoBox.decryptOrNull(it) }
            // 旧版明文凭证不能一直原样躺着：标记重加密，下一次成功解析后立即落盘迁移。
            if (tgToken.isNotEmpty() && !CryptoBox.isEncrypted(tgToken)) {
                secrets.markNeedsReencrypt(F_TG_TOKEN)
                legacyPlain = true
            }
            if (tgChatId.isNotEmpty() && !CryptoBox.isEncrypted(tgChatId)) {
                secrets.markNeedsReencrypt(F_TG_CHAT)
                legacyPlain = true
            }
            if (ppToken.isNotEmpty() && !CryptoBox.isEncrypted(ppToken)) {
                secrets.markNeedsReencrypt(F_PP_TOKEN)
                legacyPlain = true
            }
        } catch (e: Exception) {
            // 理论上到不了这里（decrypt 抛异常已在 SecretGuard.load 内部按「解不开」处理）。
            // 即便到了也不向上抛：未装载状态下 persist 只会原样写回磁盘值，不会清空。
            android.util.Log.w("Store", "secrets load failed, disk cipher will be kept", e)
        }
        return legacyPlain
    }

    /**
     * 从损坏的配置原文里捞一个字符串字段。
     *
     * 只处理我们自己写出的形态 `"key":"value"`；取不到返回空串
     * （调用方按「磁盘上确实没有这个值」处理）。
     */
    private fun extractRawStringField(raw: String, key: String): String {
        val pattern = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val m = pattern.find(raw) ?: return ""
        return try {
            // 用 JSONTokener 反转义（\n、\"、\uXXXX 等），结果与 JSONObject.optString 等价
            JSONTokener("\"${m.groupValues[1]}\"").nextValue() as? String ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    fun saveSymbols() {
        val arr = JSONArray()
        symbols.forEach { arr.put(it) }
        sp?.edit()?.putString(K_SYMBOLS, arr.toString())?.apply()
    }

    /**
     * 一次性替换自选币种列表（拖拽排序、批量导入用）。
     *
     * 旧调用点是 `symbols.clear(); symbols.addAll(order); saveSymbols()`：
     * clear 之后 symbols 是空的，服务线程正好在这时读会以为用户删光了币种
     * → 停掉轮询 / 深度流订阅空 / 行情页闪空白。这里把「替换 + 落盘」
     * 收进一次同步块，外部读到的要么是旧顺序、要么是完整的新顺序。
     *
     * 注：Android 的 `java.util.List` 没有 Java 9 的 `setAll`，
     * 因此用 `clear + addAll` 放在同一把锁内；对不加锁的读取者仍有极短的
     * 两条写之间的窗口，但已从「跨语句 + 跨 io」缩短到两条 COW 写之间。
     */
    fun setSymbols(list: List<String>) {
        val clean = ArrayList<String>(list.size)
        for (item in list) {
            val s = item.trim().uppercase()
            // 去空、去重（保持调用方给的顺序）：setSymbols 是内部替换入口，
            // 输入错一个空串就会让深度流订阅一个不存在的交易对
            if (s.isEmpty() || clean.contains(s)) continue
            clean.add(s)
        }
        synchronized(symbols) {
            symbols.clear()
            symbols.addAll(clean)
            saveSymbols()
        }
    }

    /** 某币种该用合约还是现货：单独设置优先，否则跟随全局开关 */
    fun modeOf(symbol: String, defaultFutures: Boolean = config.futures): String =
        symbolModes[symbol] ?: if (defaultFutures) "futures" else "spot"

    fun isFutures(symbol: String, defaultFutures: Boolean = config.futures): Boolean =
        modeOf(symbol, defaultFutures) == "futures"

    fun setMode(symbol: String, mode: String) {
        if (mode == "futures" || mode == "spot") {
            symbolModes[symbol] = mode
            saveSymbolModes()
        }
    }

    fun saveSymbolModes() {
        val o = JSONObject()
        symbolModes.forEach { (k, v) -> o.put(k, v) }
        sp?.edit()?.putString(K_SYMBOL_MODES, o.toString())?.apply()
    }

    fun saveRules() {
        try {
            val arr = JSONArray()
            rules.forEach { arr.put(it.toJson()) }
            sp?.edit()?.putString(K_RULES, arr.toString())?.apply()
        } catch (e: Exception) {
            // 同 saveConfig：调用点在对话框和列表回调里，抛出去就是闪退。
            // 单条规则的非法数值已在 AlertRule.toJson 里 sanitize，
            // 这里只兜「整份写不进去」的极端情况。
            android.util.Log.w("Store", "saveRules failed", e)
        }
    }

    /**
     * 把内存里的非法数字就地修掉。
     *
     * NaN / Infinity 一旦进了 AppConfig，会以三种完全不同的方式出事：
     *  - 阈值类 → 校验恒 false，规则永久静默；
     *  - 距离类 → 过滤恒 false，大单监控一条都不出；
     *  - 金额类 → 比较恒 false，每一档都算大单。
     * 三种表现毫不相干，根因都是同一个：`Double` 的非法值能穿过 `<=` / `>=` 形式的校验。
     *
     * 之所以放在落盘这一层而不是只在输入框校验：全项目有 115 处 `toDoubleOrNull`，
     * 每加一个输入框就多一次漏掉的机会。出口只有一个，兜在这里最省事。
     */
    /**
     * 旧版的大单/挂单/持仓量/深度区间参数已全部删除，不再需要数值修复。
     * 保留入口是为了让配置读取路径保持一致；未来新增数值配置时在此集中校验。
     */
    private fun healConfig(): Boolean = false

    fun saveConfig() {
        healConfig()
        // 先把界面上的真值同步进守护器：用户在设置页改的是 config 对象，
        // 这里才知道「用户真的编辑过哪个字段」。
        // SecretGuard 会忽略未装载字段（config 里的空串只是内存默认值，不是用户清空），
        // 且值没变就不标记编辑——这两条共同保证下面的 persist 不会把密文写成空串。
        //
        // configLoadFailed 时整段跳过：此刻 config 里可能还是默认值（或构造到一半的
        // 半成品），凭证空串不代表用户清空。不同步 → persist 走「没编辑过」分支 →
        // 原样写回磁盘密文。代价是解析失败期间用户新输入的 Token 暂不落盘，
        // 这比「把还能救的密文覆盖成空」安全得多。
        if (!configLoadFailed) {
            secrets.syncFrom(F_TG_TOKEN, config.tgToken)
            secrets.syncFrom(F_TG_CHAT, config.tgChatId)
            secrets.syncFrom(F_PP_TOKEN, config.pushplusToken)
        }
        try {
            val o = JSONObject().apply {
                // 凭证走 SecretGuard（三态决策）：
                //   - 凭证没装载成功 → 原样写回磁盘密文，任何情况下都不改；
                //   - 用户真的编辑过 + 输入为空 → 才写空串（主动清空）；
                //   - 没编辑过 + 之前解密失败 → 写回原密文，保住它；
                //   - 加密失败返回 null → 这个字段不写，保留磁盘旧值。
                // 绝不能把明文写下去。
                secrets.persist(F_TG_TOKEN) { CryptoBox.encryptOrNull(it) }?.let { put(F_TG_TOKEN, it) }
                secrets.persist(F_TG_CHAT) { CryptoBox.encryptOrNull(it) }?.let { put(F_TG_CHAT, it) }
                secrets.persist(F_PP_TOKEN) { CryptoBox.encryptOrNull(it) }?.let { put(F_PP_TOKEN, it) }
                put("enableLocal", config.enableLocal)
                put("alarmMaxMin", config.alarmMaxMin)
                put("stopPauseMin", config.stopPauseMin)
                put("nightQuiet", config.nightQuiet)
                put("nightFromHour", config.nightFromHour)
                put("nightToHour", config.nightToHour)
                put("enableTg", config.enableTg)
                put("enablePushplus", config.enablePushplus)
                put("redUp", config.redUp)
                put("sound", config.sound)
                put("alarmSoundUri", config.alarmSoundUri)
                put("vibrate", config.vibrate)
                put("jumpDowngrade", config.jumpDowngrade)
                put("futures", config.futures)
                put("priceModeMigrated", config.priceModeMigrated)
                put("autoStart", config.autoStart)
                put("restOnly", config.restOnly)
                put("relayBase", config.relayBase)
                put("priceSource", config.priceSource)
                put("metaSource", config.metaSource)
                put("sourceSplitMigrated", config.sourceSplitMigrated)
                // 旧键只在两个源一致时回写：这样降级到 v1.52 行为不变，
                // 又不会让「价格源」的取值通过旧键串到「指标源」上
                if (config.priceSource == config.metaSource) {
                    put("futuresSource", config.priceSource)
                }
                put("refreshSec", config.refreshSec)
                put("refreshMigrated", config.refreshMigrated)
                put("sparkIntervalSec", config.sparkIntervalSec)
                put("disconnectAlertMin", config.disconnectAlertMin)
                put("heartbeatHours", config.heartbeatHours)
                put("marketSort", config.marketSort)
                put("binanceJump", config.binanceJump)
                put("binanceJumpTypes", config.binanceJumpTypes)
            }
            sp?.edit()?.putString(K_CONFIG, o.toString())?.apply()
        } catch (e: Exception) {
            // 落盘失败（脏数据、磁盘满、SharedPreferences 异常）绝不能逃到 UI 线程：
            // 调用点有 32 处，全在点击/文本变化回调里，抛出去就是闪退。
            // 这里认了「这一次没存上」，用户改下次设置时会再试。
            android.util.Log.w("Store", "saveConfig failed", e)
        }
    }

    fun addSymbol(sym: String): Boolean {
        val s = sym.trim().uppercase()
        if (s.isEmpty()) return false
        // 币安的交易对是 2–20 位的字母数字（1000SHIBUSDT 这种前缀也照顾到了）。
        // 不加限制时，超长名字会把行情/规则/历史三处列表的右侧价格与开关挤到屏幕外。
        if (s.length !in 2..20) return false
        if (!s.all { it.isLetterOrDigit() }) return false
        if (symbols.contains(s)) return false
        symbols.add(s)
        saveSymbols()
        return true
    }

    fun removeSymbol(sym: String) {
        symbols.remove(sym)
        symbolModes.remove(sym)
        saveSymbols()
        saveSymbolModes()
    }

    fun addRule(r: AlertRule) {
        rules.add(r)
        saveRules()
    }

    fun removeRule(id: String) {
        rules.removeAll { it.id == id }
        saveRules()
    }
}
