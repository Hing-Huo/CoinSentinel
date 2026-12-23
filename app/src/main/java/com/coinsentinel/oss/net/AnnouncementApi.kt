package com.coinsentinel.oss.net

import com.coinsentinel.oss.core.BaseApi
import com.coinsentinel.oss.data.Announcement
import com.coinsentinel.oss.data.AnnouncementParser
import com.coinsentinel.oss.data.RelayConfig
import java.util.concurrent.TimeUnit

/**
 * 公告拉取：只读 `GET /announcements`。
 *
 * 未配置中继、404、网络失败、响应过大一律静默返回空列表，不弹错误框、不打扰用户。
 */
object AnnouncementApi {
    /** 响应体上限 512 KB：服务端最多 20 条 × 4000 字中文，需留足 JSON 余量 */
    private const val MAX_BODY_CHARS = 512 * 1024
    private val client by lazy {
        Http.derive { callTimeout(15, TimeUnit.SECONDS) }
    }

    fun fetch(cb: (List<Announcement>) -> Unit) {
        if (RelayConfig.effectiveBase().isEmpty()) {
            cb(emptyList())
            return
        }
        BaseApi.get(
            "/announcements",
            client = client,
            maxBodyBytes = MAX_BODY_CHARS.toLong()
        ) { body, err ->
            if (err != null || body == null || body.length > MAX_BODY_CHARS) {
                cb(emptyList())
                return@get
            }
            cb(AnnouncementParser.parse(body))
        }
    }
}
