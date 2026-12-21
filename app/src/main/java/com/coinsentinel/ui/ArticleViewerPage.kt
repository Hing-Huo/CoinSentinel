package com.coinsentinel.ui

import com.coinsentinel.core.Palette
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.coinsentinel.R
import com.coinsentinel.net.EventApi
import com.coinsentinel.net.TranslateApi
import java.util.Locale

/**
 * 应用内原文阅读器（**服务器正文优先**的三段兜底）。
 *
 * 为什么改成服务器优先：用户网络直连 `www.binance.com` 是 000 超时（实测），
 * 而服务端可达并能把币安公告的 Lexical JSON 清洗成段落。
 * 旧实现直接 `WebView.loadUrl(原文)`，币安条目必然停在「原文加载失败」。
 *
 * 三段顺序（不能变，越靠前越省流量、内容越完整）：
 *  1. **服务端正文（默认）**：有 `eventId` 时请求 `EventApi.article(id)`，
 *     成功且 `paragraphs` 非空就用原生 `ScrollView + TextView` 渲染纯文本；
 *     `fallback == "summary"` 时在正文上方加一行灰色提示；
 *     请求失败或段落为空则进入第 2 段。
 *  2. **WebView 直连原文**（保留现状）：白名单域名在应用内加载，
 *     供非币安站点、或用户点「🌐 网页版」主动查看原版式时使用。
 *  3. **摘要回退**（保留现状）：WebView 主框架失败时显示标题 + 已存摘要 +
 *     「在浏览器打开」。
 *
 * 安全边界（只做「白名单域名内部加载」）：
 *  - 只有 [ALLOWED_HOSTS]（含子域）的页面在 WebView 内打开；
 *  - 任何其它域名、以及 `mailto:`/`intent:` 等非 http(s) scheme，一律交给系统浏览器；
 *  - 关闭 WebView 的文件访问能力（`allowFileAccess*` / `allowContentAccess`）。
 *
 * 生命周期：Dialog dismiss 时 `stopLoading → about:blank → destroy`，并把 WebView
 * 从视图树摘下；同时把 [alive] 置 false，晚到的正文回调不再写视图。
 * Activity 被**直接销毁**（不走 dismiss）时由 MainActivity.onDestroy →
 * [releaseAll] 兜底调用 [release]，保证 WebView 不会因为没人关弹窗而泄漏。
 */
@Suppress("DEPRECATION")
class ArticleViewerPage(private val act: Activity) {

    private val C_GOLD = Palette.ACCENT
    private val C_DIM = Palette.INK2
    private val C_TEXT = Palette.INK
    private val C_BG = Palette.OVERLAY_BG

    /** 正文颜色：比标题略暗，长时间阅读不刺眼（验收口径 #E6E6E6） */
    private val C_BODY_TEXT = Palette.INK

    private val d by lazy { act.resources.displayMetrics.density }
    private fun dp(v: Int) = (d * v).toInt()

    private lateinit var web: WebView
    private lateinit var fallback: LinearLayout

    /** 回退区标题：「加载失败」与「已过期」两种文案（见 [showFallback]） */
    private lateinit var fallbackTitle: TextView

    /** 第 1 段容器（ScrollView + 原生正文） */
    private lateinit var apiScroll: ScrollView
    private lateinit var apiStatus: TextView
    private lateinit var apiNotice: TextView
    private lateinit var apiBody: TextView

    /** 当前文章地址（底部按钮与回退区共用） */
    private var link = ""

    /** 页面是否还活着：dismiss 之后所有晚到的网络/WebView 回调都直接丢弃 */
    @Volatile
    private var alive = true

    /** 当前在显示的弹窗：Activity 直接销毁时由 [release] 主动关闭 */
    private lateinit var dialog: AlertDialog

    /** WebView 是否已释放：保证 [release] 幂等（dismiss 与 onDestroy 兜底可能先后进入） */
    @Volatile
    private var released = false

    /** WebView 是否已经发起过加载（用户切「网页版」时不重复拉同一页） */
    private var webLoaded = false

    /** 用户是否主动点了「🌐 网页版」：是则晚到的正文回调不能再把视图切回第 1 段 */
    private var userChoseWeb = false

    private val uiHandler = Handler(Looper.getMainLooper())

    /** 顶部「译」按钮（仅标题或正文判定为英文时才出现） */
    private lateinit var btnTranslate: TextView

    /** 服务端返回的原始段落（翻译对照模式的英文侧） */
    private var rawParagraphs: List<String> = emptyList()

    /** 与 [rawParagraphs] 等长的译文；null 元素表示该段没翻出来，渲染时只显示原文 */
    private var zhParagraphs: List<String?>? = null

    /** 当前是否处于「中英对照」模式：false 显示纯原文 */
    private var showingZh = false

    /** 批量翻译在途标记：按钮连点不能起第二轮请求 */
    private var translating = false

    /** 原始标题（翻译后标题栏显示译文，原文从这里取回） */
    private var rawTitle = ""

    /** 标题译文缓存：null 表示还没翻过/翻译失败 */
    private var zhTitle: String? = null

    /**
     * @param eventId 事件 id（非空才会走第 1 段的服务端正文）。
     *                为空（老调用方 / 手工粘贴链接）时保持旧行为：直接 WebView。
     */
    fun show(url: String, title: String, sourceName: String, summary: String = "", eventId: String? = null) {
        val u = url.trim()
        if (u.isEmpty()) return
        link = u
        alive = true
        released = false
        webLoaded = false
        userChoseWeb = false
        rawParagraphs = emptyList()
        zhParagraphs = null
        showingZh = false
        translating = false
        rawTitle = title
        zhTitle = TranslateApi.cached(title)
        val heading = headingOf(title, sourceName)

        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
        }

        // ---- 顶部：来源名 · 标题（单行省略）+ 关闭 ----
        val topRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(8), dp(8))
        }
        val titleTv = TextView(act).apply {
            text = heading
            setTextColor(C_TEXT)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val close = TextView(act).apply {
            text = "✕"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(C_DIM)
            setPadding(dp(12), dp(2), dp(6), dp(2))
        }
        // 「译」：英文公告/新闻一键翻成中文（中英对照）。默认隐藏，
        // 判定标题或正文含英文后才显示——中文快讯页面上不留无用按钮
        btnTranslate = TextView(act).apply {
            text = "译"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(C_GOLD)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            visibility = View.GONE
            setOnClickListener { toggleTranslate() }
        }
        topRow.addView(titleTv, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        topRow.addView(btnTranslate, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        topRow.addView(close, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        col.addView(topRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // ---- 中间：三段叠在同一位置（切换时不留空白） ----
        val contentWrap = FrameLayout(act)
        apiScroll = buildApiBox()
        web = WebView(act).apply {
            setBackgroundColor(C_BG)
            visibility = View.GONE
            // allowFileAccessFromFileURLs / allowUniversalAccessFromFileURLs 在 API 30 起弃用
            //（默认已是 false），但 minSdk 24 上必须显式关掉旧入口，因此保留
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                // 只渲染远程网页：不给 file:// 与 content:// 任何机会
                allowFileAccess = false
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                userAgentString = (userAgentString ?: "Mozilla/5.0") + " " + UA_SUFFIX
            }
            webViewClient = Client()
        }
        fallback = buildFallback(title, sourceName, summary)
        contentWrap.addView(apiScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        contentWrap.addView(web, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        contentWrap.addView(fallback, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        col.addView(contentWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // ---- 底部：网页版 / 在浏览器打开 / 复制链接 ----
        val bottomRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        bottomRow.addView(
            button("🌐 网页版") { switchToWeb(userAction = true) },
            weighted(1f, dp(2), dp(2))
        )
        bottomRow.addView(
            button("在浏览器打开") { openExternal(act, link) },
            weighted(1f, dp(2), dp(2))
        )
        bottomRow.addView(button("复制链接") { copyLink() }, weighted(1f, dp(2), dp(2)))
        col.addView(bottomRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // 高约屏高 92%：给正文最大面积，同时留出一点外框表明这是覆盖层
        val h = (act.resources.displayMetrics.heightPixels * 0.92).toInt()
        val holder = FrameLayout(act)
        holder.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))

        dialog = AlertDialog.Builder(act, R.style.DialogTheme)
            .setView(holder)
            .create()
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { cleanup() }
        dialog.show()

        // 标题是英文：后台翻标题，翻好后标题栏直接换成中文（原文仍在正文对照里）
        if (zhTitle != null) {
            titleTv.text = headingOf(zhTitle ?: title, sourceName)
        } else if (TranslateApi.isLikelyEnglish(title)) {
            TranslateApi.translate(title) { t ->
                if (!alive || t.isNullOrEmpty()) return@translate
                zhTitle = t
                titleTv.text = headingOf(t, sourceName)
                refreshTranslateButton()
            }
        }

        // 第 1 段：有事件 id 才问服务端；否则维持旧行为直接开 WebView
        val eid = eventId?.trim().orEmpty()
        if (eid.isEmpty()) {
            switchToWeb()
        } else {
            loadServerArticle(eid)
        }
    }

    // ---------------- 第 1 段：服务端正文 ----------------

    /** 原生正文容器：ScrollView 里放加载提示 / 降级提示 / 正文（段落间空行） */
    private fun buildApiBox(): ScrollView {
        apiStatus = TextView(act).apply {
            text = "正在从服务器获取正文…"
            setTextColor(C_DIM)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(18), dp(4), dp(18))
        }
        // fallback == summary 时的提示：灰色小字，放在正文上方
        apiNotice = TextView(act).apply {
            setTextColor(C_DIM)
            textSize = 11.5f
            setPadding(dp(2), 0, dp(2), dp(8))
            visibility = View.GONE
        }
        apiBody = TextView(act).apply {
            setTextColor(C_BODY_TEXT)
            textSize = 15f
            // 行距 4dp：中文长段落默认行距偏挤，加大一点更易读
            setLineSpacing(dp(4).toFloat(), 1f)
            // 允许长按选择：用户常要把公告里的地址/时间复制出去
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(24))
        }
        box.addView(apiStatus, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(apiNotice, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(apiBody, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return ScrollView(act).apply {
            setBackgroundColor(C_BG)
            isFillViewport = true
            addView(box, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            visibility = View.GONE
        }
    }

    /** 请求服务端正文；失败先自动重试一次，仍失败才降级到第 2 段（WebView 直连） */
    private fun loadServerArticle(id: String) {
        showApiLoading()
        fetchArticle(id, retryLeft = 1)
    }

    /**
     * 拉一次正文。
     *
     * 为什么要重试：服务端是「实时抓取 + 清洗」，首次冷抓偶发超时/502，
     * 第二次请求时抓取结果往往已进缓存，直接就能返回——不重试的话用户
     * 第一次点开永远落在「原文加载失败」。
     */
    private fun fetchArticle(id: String, retryLeft: Int) {
        EventApi.article(id) { article, err ->
            val out = article
            val why = err
            act.runOnUiThread {
                // dismiss 之后、或用户已主动切到网页版：晚到的结果不能再抢视图
                if (!alive || userChoseWeb) return@runOnUiThread
                val body = if (out == null) "" else articleBody(out.paragraphs)
                if (out != null && body.isNotEmpty()) {
                    renderArticle(out)
                } else if (isExpired(why)) {
                    // 事件已被服务端 30 天窗口清除：摘要在本地还有，直接展示，
                    // 不再重试（重试也是 404），也不降级 WebView（打开的是快讯列表页，无意义）
                    showFallback(expired = true)
                } else if (retryLeft > 0) {
                    apiStatus.text = "获取失败，正在重试…"
                    uiHandler.postDelayed({
                        if (alive && !userChoseWeb) fetchArticle(id, retryLeft - 1)
                    }, RETRY_DELAY_MS)
                } else {
                    // 段落为空等同上失败：服务端没抓到可读正文
                    Log.i(TAG, "server article unavailable: " + (why ?: "empty paragraphs"))
                    switchToWeb()
                }
            }
        }
    }

    private fun showApiLoading() {
        if (!::apiStatus.isInitialized) return
        apiStatus.text = "正在从服务器获取正文…"
        apiStatus.visibility = View.VISIBLE
        apiNotice.visibility = View.GONE
        apiBody.text = ""
        apiBody.visibility = View.GONE
        web.visibility = View.GONE
        fallback.visibility = View.GONE
        apiScroll.visibility = View.VISIBLE
    }

    private fun renderArticle(a: EventApi.Article) {
        if (!::apiBody.isInitialized) return
        rawParagraphs = a.paragraphs.map { it.trim() }.filter { it.isNotEmpty() }
        val notice = fallbackNotice(a.fallback)
        apiNotice.text = notice
        apiNotice.visibility = if (notice.isEmpty()) View.GONE else View.VISIBLE
        renderBody()
        apiBody.visibility = View.VISIBLE
        apiStatus.visibility = View.GONE
        web.visibility = View.GONE
        fallback.visibility = View.GONE
        apiScroll.visibility = View.VISIBLE
        apiScroll.scrollTo(0, 0)
        refreshTranslateButton()
    }

    /**
     * 按当前模式渲染正文。
     *
     * 对照模式：每段先中文（正文色），再缩小的灰色原文——只读译文时视线不被
     * 英文打断，需要核对专有名词（合约地址、代币名）时原文就在下一行。
     * 没翻出来的段落只显示原文，不留空白洞。
     */
    private fun renderBody() {
        val zh = zhParagraphs
        if (showingZh && zh != null) {
            val sb = SpannableStringBuilder()
            for (i in rawParagraphs.indices) {
                val en = rawParagraphs[i]
                val t = zh.getOrNull(i)
                if (!t.isNullOrEmpty()) {
                    val s0 = sb.length
                    sb.append(t)
                    sb.setSpan(
                        ForegroundColorSpan(C_BODY_TEXT),
                        s0, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.append('\n')
                    val s1 = sb.length
                    sb.append(en)
                    sb.setSpan(
                        ForegroundColorSpan(C_DIM),
                        s1, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        AbsoluteSizeSpan(12, true),
                        s1, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                } else {
                    sb.append(en)
                }
                sb.append("\n\n")
            }
            apiBody.text = sb
        } else {
            apiBody.text = articleBody(rawParagraphs)
        }
    }

    // ---------------- 翻译 ----------------

    /** 「译」按钮：第一轮触发批量翻译；之后在中英对照 / 纯原文之间切换 */
    private fun toggleTranslate() {
        if (translating) return
        val zh = zhParagraphs
        if (zh != null) {
            showingZh = !showingZh
            renderBody()
            apiScroll.scrollTo(0, 0)
            btnTranslate.text = if (showingZh) "原文" else "译"
            return
        }
        if (rawParagraphs.none { TranslateApi.isLikelyEnglish(it) } &&
            !TranslateApi.isLikelyEnglish(rawTitle)
        ) {
            // 没有可翻的内容（纯中文公告）：按钮本来不该出现，双保险
            Toast.makeText(act, "当前内容无需翻译", Toast.LENGTH_SHORT).show()
            return
        }
        translating = true
        btnTranslate.text = "翻译中…"
        btnTranslate.setTextColor(C_DIM)
        TranslateApi.translateBatch(rawParagraphs) { results ->
            translating = false
            if (!alive) return@translateBatch
            val okCount = results.count { !it.isNullOrEmpty() }
            if (okCount == 0) {
                btnTranslate.text = "译"
                btnTranslate.setTextColor(C_GOLD)
                Toast.makeText(act, "翻译失败，请稍后重试", Toast.LENGTH_SHORT).show()
                return@translateBatch
            }
            zhParagraphs = results
            showingZh = true
            renderBody()
            apiScroll.scrollTo(0, 0)
            btnTranslate.text = "原文"
            btnTranslate.setTextColor(C_GOLD)
            if (okCount < results.size) {
                Toast.makeText(act, "部分段落翻译失败，已保留原文", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 标题或正文判定为英文时才亮出「译」按钮 */
    private fun refreshTranslateButton() {
        if (!::btnTranslate.isInitialized) return
        val need = TranslateApi.isLikelyEnglish(rawTitle) ||
            rawParagraphs.any { TranslateApi.isLikelyEnglish(it) }
        btnTranslate.visibility = if (need) View.VISIBLE else View.GONE
    }

    // ---------------- 第 2 段：WebView 直连 ----------------

    /**
     * 切到 WebView 直连。
     *
     * @param userAction 用户点「🌐 网页版」为 true：标记之后晚到的正文回调不得抢回视图
     */
    private fun switchToWeb(userAction: Boolean = false) {
        if (!::web.isInitialized) return
        if (userAction) userChoseWeb = true
        // 初始 loadUrl 不受 shouldOverrideUrlLoading 拦截，必须自己过一遍路由：
        // 非白名单域名/非 http(s) scheme 直接转系统浏览器，不进 WebView
        if (route(link, Uri.parse(link).host)) return
        if (::apiScroll.isInitialized) apiScroll.visibility = View.GONE
        if (::fallback.isInitialized) fallback.visibility = View.GONE
        web.visibility = View.VISIBLE
        if (!webLoaded) {
            webLoaded = true
            web.loadUrl(link)
        }
    }

    // ---------------- WebView 客户端 ----------------

    private inner class Client : WebViewClient() {

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val u = request?.url ?: return false
            return route(u.toString(), u.host)
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            if (url == null) return false
            return route(url, Uri.parse(url).host)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            // 只处理主框架：图片/CSS 失败不该把整页替换成回退区
            if (request == null || !request.isForMainFrame) return
            showFallback()
        }

        @Suppress("DEPRECATION")
        override fun onReceivedError(
            view: WebView?,
            errorCode: Int,
            description: String?,
            failingUrl: String?
        ) {
            // API < 23 的旧回调无法区分主框架：只有失败地址就是当前文档时才回退
            if (failingUrl == null || failingUrl != view?.url) return
            showFallback()
        }
    }

    /**
     * 路由一次导航：白名单（含子域）留在 WebView，其余跳浏览器。
     *
     * @return true 表示「已由外部处理」，WebView 不再加载
     */
    private fun route(url: String, host: String?): Boolean {
        val scheme = try {
            Uri.parse(url).scheme?.lowercase(Locale.US)
        } catch (e: Exception) {
            null
        }
        // mailto: / tel: / intent: 等交给系统处理，WebView 一律不接
        if (scheme != null && scheme != "http" && scheme != "https") {
            openExternal(act, url)
            return true
        }
        if (allowed(host)) return false
        openExternal(act, url)
        return true
    }

    /** 第 3 段：WebView 失败 → 摘要回退区 */
    private fun showFallback(expired: Boolean = false) {
        if (!::web.isInitialized || !::fallback.isInitialized) return
        // 主框架加载失败后允许「🌐 网页版」重试：不复位的话按钮只切可见性，永远停在失败页
        webLoaded = false
        // 「已过期」与「加载失败」是两件事：前者是服务端 30 天窗口已清掉这条快讯，
        // 摘要仍在本地，用户应该看到过期说明而不是一个像故障的报错
        if (::fallbackTitle.isInitialized) {
            fallbackTitle.text = if (expired) "原文已过期（服务端不再保留）" else "原文加载失败"
        }
        web.visibility = View.GONE
        if (::apiScroll.isInitialized) apiScroll.visibility = View.GONE
        fallback.visibility = View.VISIBLE
    }

    /** 服务端 404（事件已被 30 天窗口清除）：不重试、不降级 WebView，直接走摘要兜底 */
    private fun isExpired(err: String?): Boolean = err?.contains("原文不存在") == true

    // ---------------- 回退区 / 底部按钮 ----------------

    private fun buildFallback(title: String, sourceName: String, summary: String): LinearLayout {
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(C_BG)
            setPadding(dp(22), dp(18), dp(22), dp(18))
            visibility = View.GONE
        }
        box.addView(TextView(act).apply {
            text = "原文加载失败"
            setTextColor(C_GOLD)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }.also { fallbackTitle = it })
        box.addView(TextView(act).apply {
            text = headingOf(title, sourceName).ifEmpty { "无标题" }
            setTextColor(C_TEXT)
            textSize = 12.5f
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })
        if (summary.isNotBlank()) {
            box.addView(TextView(act).apply {
                // 已存摘要：无网时这是页面上唯一可读的正文
                text = summary.trim()
                setTextColor(C_DIM)
                textSize = 11.5f
                gravity = Gravity.CENTER
                maxLines = 8
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(6), 0, 0)
            })
        }
        val open = button("在浏览器打开") { openExternal(act, link) }
        box.addView(open, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(14)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        return box
    }

    private fun button(text: String, onClick: () -> Unit): TextView = TextView(act).apply {
        this.text = text
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(C_GOLD)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(6), dp(7), dp(6), dp(7))
        background = ContextCompat.getDrawable(act, R.drawable.bg_chip)
        setOnClickListener { onClick() }
    }

    private fun weighted(weight: Float, start: Int, end: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            marginStart = start
            marginEnd = end
        }

    private fun copyLink() {
        try {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (cm == null) {
                Toast.makeText(act, "复制失败", Toast.LENGTH_SHORT).show()
                return
            }
            cm.setPrimaryClip(ClipData.newPlainText("原文链接", link))
            Toast.makeText(act, "链接已复制", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(act, "复制失败", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 关闭时释放 WebView（Dialog 的 dismiss 监听走这里）。
     *
     * 真正的清理集中在 [release]：它幂等，还能被 onDestroy 的 [releaseAll] 兜底调用。
     */
    private fun cleanup() {
        // 先置 false：晚到的正文回调看到它就不再往已销毁的视图里写
        alive = false
        // 挂起的重试也要摘掉：页面关了之后不能再起新一轮抓取
        uiHandler.removeCallbacksAndMessages(null)
        release()
    }

    /**
     * 释放 WebView（幂等）。
     *
     * 两条触发路径：
     *  1. Dialog dismiss → [cleanup]；
     *  2. Activity 被直接销毁（旋转 / 系统回收 / finish 时不走 dismiss）→ [releaseAll]。
     * 第 2 条必须存在：WebView 内部持有 Chromium 渲染进程与 Activity Context，
     * 不 destroy 会一路泄漏到进程结束，渲染进程也会继续跑。
     */
    fun release() {
        // 幂等：dismiss 监听与 onDestroy 兜底可能先后进来，重复 destroy 会抛异常
        if (released) return
        released = true
        live.remove(this)
        alive = false
        // Activity 已在销毁中时窗口不会自己消失：先关窗，避免 WindowLeaked。
        // 关窗会回调 cleanup → release()，此时 released 已置位，直接返回，不会递归。
        if (::dialog.isInitialized) {
            try {
                if (dialog.isShowing) dialog.dismiss()
            } catch (e: Exception) {
                Log.w(TAG, "dismiss viewer dialog failed", e)
            }
        }
        if (!::web.isInitialized) return
        try {
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.loadUrl("about:blank")
            web.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "destroy webview failed", e)
        }
    }

    companion object {

        private const val TAG = "ArticleViewer"

        /** 正文请求失败后的自动重试间隔（等服务端冷抓结果进缓存） */
        private const val RETRY_DELAY_MS = 1500L

        /**
         * 仍在内存里的阅读器实例。
         *
         * Activity 被直接销毁时没人会调 Dialog.dismiss，只能靠 MainActivity.onDestroy
         * → [releaseAll] 统一接管；否则 WebView 永远等不到 destroy。
         * 只在主线程读写（open/release/releaseAll 都来自 UI 线程），无需额外同步。
         */
        private val live = mutableSetOf<ArticleViewerPage>()

        /**
         * 兜底释放所有仍存在的阅读器（MainActivity.onDestroy 调用）。
         *
         * 先取快照再遍历：release() 会把自己从 [live] 移除，
         * 直接迭代 live 会抛 ConcurrentModificationException。
         */
        fun releaseAll() {
            val snapshot = live.toList()
            for (p in snapshot) {
                try {
                    p.release()
                } catch (e: Exception) {
                    Log.w(TAG, "release viewer failed", e)
                }
            }
            live.clear()
        }

        /** UA 追加标识，便于服务端识别（与事件接口的 User-Agent 同一产品标识） */
        private val UA_SUFFIX: String get() = com.coinsentinel.net.Http.USER_AGENT

        /**
         * 允许在 WebView 内加载的域名（含子域）。
         *
         * 只放三个事件来源的正文域名：多一个域名就多一份「应用内可被任意网页利用」的面。
         */
        private val ALLOWED_HOSTS = listOf(
            "binance.com",
            "binance.bh",
            "eqn.news",
            "cointelegraph.com"
        )

        /**
         * 打开原文阅读器。
         *
         * `url` 为空直接返回（调用方在 `url` 为空时本来就不显示「原文 ›」）；
         * 非 Activity 上下文无法弹 Dialog，降级为系统浏览器。
         *
         * @param eventId 事件 id：非空时阅读器优先请求服务端正文（手机直连原文站不通），
         *                为空时保持旧行为（直接 WebView）。默认 null 保证既有调用不受影响。
         */
        fun open(
            ctx: Context,
            url: String,
            title: String,
            sourceName: String,
            summary: String = "",
            eventId: String? = null
        ) {
            val link = url.trim()
            if (link.isEmpty()) return
            val activity = ctx as? Activity
            if (activity == null || activity.isFinishing) {
                openExternal(ctx, link)
                return
            }
            try {
                val page = ArticleViewerPage(activity)
                // 先登记再 show：Activity 万一在加载过程中被销毁，兜底也能找到这个 WebView
                live.add(page)
                try {
                    page.show(link, title, sourceName, summary, eventId)
                } catch (e: Exception) {
                    // 半成品也要释放：WebView 可能已创建，登记也要摘掉
                    try {
                        page.release()
                    } catch (ignored: Exception) {
                        live.remove(page)
                    }
                    throw e
                }
            } catch (e: Exception) {
                // WebView 初始化失败（低内存/系统 WebView 缺失）：退到浏览器，不让点击无反应
                Log.w(TAG, "open viewer failed", e)
                openExternal(ctx, link)
            }
        }

        // ---------------- 纯函数（单测直接断言） ----------------

        /**
         * 段落列表 → 正文文本：段间空一行（`\n\n`）。
         *
         * 用**一个 TextView** 承载全文而不是每段一个 TextView：
         *  - 段落间距由 `\n\n` 决定，不需要为每段算 margin；
         *  - 长按选择可以一次性选中跨段文本（逐段 TextView 选不到跨段内容）。
         *
         * 空白段直接丢弃：服务端清洗后的段落偶尔会有 `""`，留着会多出一个空行。
         */
        fun articleBody(paragraphs: List<String>): String =
            paragraphs.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")

        /**
         * 服务端 `fallback` 标记 → 正文上方的灰色提示。
         *
         * 只有 `summary` 需要提示：它表示 paragraphs 是新闻摘要而不是原文全文，
         * 不说明的话用户会以为「公告就这么短」。其它值 / null 一律不提示。
         */
        fun fallbackNotice(fallback: String?): String =
            if (fallback?.trim()?.equals("summary", ignoreCase = true) == true) {
                SUMMARY_NOTICE
            } else {
                ""
            }

        /** 摘要降级提示文案（与验收口径逐字一致） */
        private const val SUMMARY_NOTICE = "原文正文抓取失败，以下是新闻摘要"

        /**
         * 域名白名单（纯函数，供单测直接断言）。
         *
         * 命中规则：`host == 白名单域名` 或 `host` 以 `.白名单域名` 结尾。
         * 用「后缀 + 点」而不是 `endsWith(domain)`：后者会把
         * `evil-binance.com`、`binance.com.evil.com` 这类伪域名放进来。
         */
        fun allowed(host: String?): Boolean {
            val h = normalizeHost(host ?: return false)
            if (h.isEmpty()) return false
            return ALLOWED_HOSTS.any { h == it || h.endsWith(".$it") }
        }

        /**
         * 归一化 host，兼容：
         *  - 完整 URL（`https://www.binance.com/en`）
         *  - 带端口（`binance.com:443`）
         *  - 末尾斜杠 / 查询串（`binance.com/?a=1`）
         *  - 大小写与首尾空白
         *  - FQDN 末尾点（`binance.com.`）
         */
        private fun normalizeHost(raw: String): String {
            var s = raw.trim().lowercase(Locale.US)
            val scheme = s.indexOf("://")
            if (scheme >= 0) s = s.substring(scheme + 3)
            s = s.substringBefore('/').substringBefore('?').substringBefore('#')
            val colon = s.indexOf(':')
            if (colon > 0) s = s.substring(0, colon)
            return s.trimEnd('.')
        }

        private fun headingOf(title: String, sourceName: String): String {
            val t = title.trim()
            val s = sourceName.trim()
            return when {
                s.isEmpty() -> t
                t.isEmpty() -> s
                else -> "$s · $t"
            }
        }

        private fun openExternal(ctx: Context, url: String) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            } catch (e: Exception) {
                // 没有浏览器 / URL 非法：只提示，不能让一次点击把 App 打崩
                Toast.makeText(ctx, "无法打开链接", Toast.LENGTH_SHORT).show()
            }
        }
    }
}