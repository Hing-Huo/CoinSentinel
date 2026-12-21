package com.coinsentinel.oss.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 钉住「哪些域名走 DoH」这条口径。
 *
 * 背景：中继域名（用户自建服务器）原先落在「系统 DNS + 1.5 秒硬超时」这条路上，
 * 而且是提前 return —— 既没有 10 分钟缓存，也没有多 IP 健康排序。
 * 刷新间隔调到 1 秒后，等于每秒重新赌一次解析；移动网络 DNS 经常 2–5 秒才回，
 * 于是周期性连接失败，界面显示「中继失败」，服务端却一条请求都收不到。
 *
 * 所以中继 host 必须和币安域名一样走 DoH 快路径。
 */
class DohResolverNeedsDohTest {

    @Test
    fun `币安域名始终走 DoH`() {
        assertTrue(DohResolver.needsDoh("fapi.binance.com", ""))
        assertTrue(DohResolver.needsDoh("api.binance.com", ""))
        assertTrue(DohResolver.needsDoh("data-api.binance.vision", ""))
    }

    @Test
    fun `配置的中继域名也走 DoH`() {
        assertTrue(
            DohResolver.needsDoh("relay.example.test", "relay.example.test")
        )
    }

    @Test
    fun `大小写不敏感`() {
        assertTrue(
            DohResolver.needsDoh("Relay.Example.Test", "relay.example.test")
        )
    }

    @Test
    fun `没配中继时，普通中继域名走系统 DNS`() {
        // 自建版未配置中继时没有默认主机，只有用户明确配置的 host 才走 DoH 快路径
        assertFalse(DohResolver.needsDoh("relay.example.test", ""))
    }

    @Test
    fun `没配中继时，普通域名仍走系统 DNS`() {
        assertFalse(DohResolver.needsDoh("api.gateio.ws", ""))
        assertFalse(DohResolver.needsDoh("example.com", ""))
    }

    @Test
    fun `配置的是别的域名时，不误伤其他域名`() {
        // 只对「配置里那一个 host」放行，不能让整个 DoH 分支对所有域名打开
        assertFalse(DohResolver.needsDoh("api.gateio.ws", "relay.example.test"))
        assertFalse(DohResolver.needsDoh("example.com", "relay.example.test"))
    }
}
