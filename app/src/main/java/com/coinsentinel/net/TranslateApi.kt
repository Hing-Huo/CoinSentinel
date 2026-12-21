package com.coinsentinel.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 免费机器翻译（走自建服务器 `/translate` 中转）+ 本地持久缓存。
 *
 * 为什么不直连 Google（三条实测结论）：
 *  - 手机直连 gtx：大陆 DNS 污染 + IP 封锁，基本不可用；
 *  - 服务器直连 gtx：Google 对数据中心 IP 一律返回 Sorry 页；
 *  - 服务器走 clients5（Chrome 翻译同通道）：稳定可用。
 * 因此翻译请求与事件接口走同一个中继地址，用户改了中继就自动跟随。
 *
 * 三条口径：
 *  1. 译文一律进磁盘缓存（sha1(原文) → 译文），同一条标题/段落永不翻第二次；
 *  2. 失败不抛、不阻塞 UI，回调 null 由界面决定保持原文；
 *  3. 只做「英→中」方向的懒翻译（界面触发才翻），不做全量预翻译（省流量）。
 */
object TranslateApi {

    private const val TAG = "TranslateApi"

    /**
     * 翻译中转地址：与事件接口同一 base（用户配置的中继 / 内置 DEFAULT_BASE）。
     * 每次调用现读配置，改完中继立刻生效（与 [EventApi.baseUrl] 同一口径）。
     */
    private fun endpoint(): String =
        com.coinsentinel.data.RelayConfig.effectiveBase() + "/translate"

    /** 磁盘缓存文件名与容量上限（超出后淘汰最久未访问的一批） */
    private const val CACHE_FILE = "translate_cache.json"
    private const val MAX_CACHE = 3000
    private const val EVICT_BATCH = 500

    /** 连续多少条新译文后才异步落盘一次（避免每翻一条就整文件重写） */
    private const val FLUSH_EVERY = 8

    /** 失败重试冷却：同一原文 10 分钟内不再重复请求（限流/被墙时不打爆接口） */
    private const val FAIL_COOLDOWN_MS = 10 * 60_000L

    /** accessOrder 的 LinkedHashMap：读缓存也算一次"访问"，淘汰真正最久没用的 */
    private val cache = Collections.synchronizedMap(
        LinkedHashMap<String, String>(256, 0.75f, true)
    )

    /**
     * 正在翻译中的 key → 等待中的回调列表。
     *
     * 旧实现是「在途就直接 return」：同一标题在列表翻译中时打开阅读器，
     * 阅读器的标题回调会被永久吞掉。改为挂接回调、完成后统一通知。
     */
    private val pending = HashMap<String, MutableList<(String?) -> Unit>>()

    /** 失败冷却表：key → 失败时间戳 */
    private val failedAt = Collections.synchronizedMap(HashMap<String, Long>())

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "translate-io").apply { isDaemon = true }
    }
    private val ui = Handler(Looper.getMainLooper())

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var loaded = false

    private var dirtyCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 翻译请求用独立超时：gtx 偶尔慢，但不能拖住共享栈上的行情请求 */
    private val http by lazy {
        Http.derive {
            connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            writeTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** 应用启动时调用一次（幂等）：决定磁盘缓存落在哪 */
    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        io.execute { loadFromDisk() }
    }

    // ---------------- 纯函数（单测直接断言） ----------------

    /**
     * 文本是否「基本是英文」：拉丁字母够多且几乎没有汉字。
     *
     * 阈值刻意宽松（≥8 个字母、汉字为 0）：币安公告标题里夹少量中文时
     * 也当作英文翻（翻出来仍然是对的）；中文快讯一个字母没有，直接跳过。
     * 低于 8 个字母的多半是「BTC/USDT」这类代码对，翻它没有意义。
     */
    fun isLikelyEnglish(text: String): Boolean {
        var latin = 0
        var cjk = 0
        for (ch in text) {
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                ch.code in 0x4E00..0x9FFF -> cjk++
            }
            // 已经出现一个汉字就没有翻的必要了（标题级混合文本翻出来更乱）
            if (cjk > 0) return false
        }
        return latin >= 8
    }

    /** 缓存 key：原文 trim 后的 SHA-1（长度固定、碰撞可忽略，JSON 键安全） */
    fun keyOf(text: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest(text.trim().toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    /**
     * 解析服务端 `/translate` 响应：`{ok:true, translations:[…]}`。
     *
     * `translations` 与请求 texts 一一对应；null / 空串 / 非字符串元素
     * 一律按「该段未翻出」处理（调用方收到 null 就保持原文）。
     *
     * @return 译文列表（未翻出的位置为 null）；整体解析失败返回空列表
     */
    fun parseResponse(body: String): List<String?> {
        return try {
            val o = JSONObject(body)
            if (!o.optBoolean("ok", false)) return emptyList()
            val arr = o.optJSONArray("translations") ?: return emptyList()
            val out = ArrayList<String?>(arr.length())
            for (i in 0 until arr.length()) {
                val v = if (arr.isNull(i)) null else arr.optString(i, "")
                out.add(if (v.isNullOrEmpty()) null else v)
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---------------- 查询与翻译 ----------------

    /** 查本地缓存（命中也更新 LRU 顺序）；未命中返回 null */
    fun cached(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return cache[keyOf(t)]
    }

    /**
     * 翻译一段文本（自动判源语言 → 中文）。
     *
     * 回调永远在主线程。译文非空才算成功；原文是中文/缓存命中/冷却期内
     * 都不会发请求（命中直接回调译文，其余回调 null）。
     */
    fun translate(text: String, cb: (String?) -> Unit) {
        val t = text.trim()
        if (t.isEmpty()) {
            ui.post { cb(null) }
            return
        }
        val key = keyOf(t)
        cache[key]?.let { hit ->
            ui.post { cb(hit) }
            return
        }
        // 冷却期内不再打同一个注定要失败的请求；顺手清掉过期条目（表只增不减会无界增长）
        val now = System.currentTimeMillis()
        val lastFail = failedAt[key]
        if (lastFail != null && now - lastFail < FAIL_COOLDOWN_MS) {
            ui.post { cb(null) }
            return
        }
        if (failedAt.size > 256) {
            val it = failedAt.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value >= FAIL_COOLDOWN_MS) it.remove()
            }
        }
        // 同一原文在途：挂接回调而不是丢弃，请求只发一次、完成统一通知
        synchronized(pending) {
            val waiting = pending[key]
            if (waiting != null) {
                waiting.add(cb)
                return
            }
            pending[key] = mutableListOf(cb)
        }
        postBatch(listOf(t)) { results ->
            val translated = results.firstOrNull()
            if (translated.isNullOrEmpty()) {
                failedAt[key] = System.currentTimeMillis()
            } else {
                putCache(key, translated)
            }
            val callbacks = synchronized(pending) { pending.remove(key) }
            ui.post {
                callbacks?.forEach { fn -> fn(if (translated.isNullOrEmpty()) null else translated) }
            }
        }
    }

    /**
     * 批量翻译（阅读器正文用）：一次请求翻多段，减少 RTT。
     *
     * 回调在主线程，列表与输入等长、一一对应；单段失败为 null。
     * 已缓存的段落不发请求，对应位置直接给缓存值。
     */
    fun translateBatch(texts: List<String>, cb: (List<String?>) -> Unit) {
        val result = arrayOfNulls<String>(texts.size)
        val todoTexts = ArrayList<String>()
        val todoIndex = ArrayList<Int>()
        for (i in texts.indices) {
            val t = texts[i].trim()
            if (t.isEmpty()) continue
            val hit = cache[keyOf(t)]
            if (hit != null) {
                result[i] = hit
            } else {
                todoTexts.add(t)
                todoIndex.add(i)
            }
        }
        if (todoTexts.isEmpty()) {
            ui.post { cb(result.toList()) }
            return
        }
        postBatch(todoTexts) { translated ->
            for (k in todoTexts.indices) {
                val t = translated.getOrNull(k)
                if (!t.isNullOrEmpty()) {
                    putCache(keyOf(todoTexts[k]), t)
                    result[todoIndex[k]] = t
                }
            }
            ui.post { cb(result.toList()) }
        }
    }

    // ---------------- HTTP ----------------

    /**
     * 发一次翻译请求（JSON POST 到服务器中转，一次带全部段落）。
     *
     * 用 POST 而不是 GET：正文段落单段可能几百字，GET 的 URL 长度上限
     * 会把长段截断或直接 414；JSON body 没有这个问题。
     */
    private fun postBatch(texts: List<String>, done: (List<String?>) -> Unit) {
        val payload = JSONObject()
        val arr = JSONArray()
        for (t in texts) arr.put(t)
        payload.put("texts", arr)
        val req = try {
            Request.Builder()
                .url(endpoint())
                .header("User-Agent", com.coinsentinel.net.Http.USER_AGENT)
                .post(
                    payload.toString().toRequestBody(
                        "application/json".toMediaType()
                    )
                )
                .build()
        } catch (e: Exception) {
            done(emptyList())
            return
        }
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                Log.i(TAG, "translate failed: ${e.message}")
                done(emptyList())
            }

            override fun onResponse(call: Call, response: Response) {
                val out = try {
                    response.use { r ->
                        if (r.isSuccessful) parseResponse(r.body?.string() ?: "") else emptyList()
                    }
                } catch (e: Exception) {
                    emptyList()
                }
                done(out)
            }
        })
    }

    // ---------------- 磁盘缓存 ----------------

    private fun putCache(key: String, value: String) {
        // accessOrder 的 LinkedHashMap 连「读」都会改结构，淘汰迭代必须与所有读写同锁；
        // 否则并发下抛 ConcurrentModificationException，翻译回调被整个吞掉
        synchronized(cache) {
            cache[key] = value
            if (cache.size > MAX_CACHE) {
                // 淘汰最久未访问的一批：accessOrder 下迭代顺序就是从最旧到最新
                val it = cache.entries.iterator()
                var removed = 0
                while (it.hasNext() && removed < EVICT_BATCH) {
                    it.next()
                    it.remove()
                    removed++
                }
            }
        }
        if (dirtyCount.incrementAndGet() >= FLUSH_EVERY) {
            dirtyCount.set(0)
            flushAsync()
        }
    }

    /** 把当前缓存整体异步落盘 */
    fun flushAsync() {
        io.execute {
            try {
                // 快照拷贝也放在 io 任务里：与 loadFromDisk 同队列串行，
                // 否则启动窗口内会用「还没读到旧缓存」的快照覆盖缓存文件
                val snapshot = JSONObject()
                synchronized(cache) { for ((k, v) in cache) snapshot.put(k, v) }
                val f = cacheFile() ?: return@execute
                f.writeText(snapshot.toString())
            } catch (e: Exception) {
                Log.w(TAG, "flush cache failed", e)
            }
        }
    }

    private fun cacheFile(): File? {
        val ctx = appCtx ?: return null
        return File(ctx.filesDir, CACHE_FILE)
    }

    private fun loadFromDisk() {
        try {
            val f = cacheFile() ?: return
            if (!f.exists()) return
            val o = JSONObject(f.readText())
            val keys = o.keys()
            var n = 0
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optString(k, "")
                // 只收「40 位十六进制 key → 非空译文」，坏行直接丢
                if (k.length == 40 && v.isNotEmpty()) {
                    cache[k] = v
                    n++
                }
            }
            Log.i(TAG, "translate cache loaded: $n")
        } catch (e: Exception) {
            Log.w(TAG, "load cache failed", e)
        } finally {
            loaded = true
        }
    }
}