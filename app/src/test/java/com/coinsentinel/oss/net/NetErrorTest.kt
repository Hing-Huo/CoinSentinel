package com.coinsentinel.oss.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 网络错误的中文说法。
 *
 * 这些串会**直接显示在界面上**（持仓量卡片的「全市场取数失败：…」），
 * 所以不能只拿 `e.message`：OkHttp 的 callTimeout 抛的是
 * `InterruptedIOException("timeout")`，原样显示成「InterruptedIOException timeout」，
 * 用户既看不懂，也不知道该重试、该换地址还是该开代理。
 */
class NetErrorTest {

    @Test
    fun `callTimeout 要说成请求超时`() {
        // 注意：这个异常不能和 SocketTimeoutException 混为一谈 ——
        // 后者是 readTimeout，前者是整通请求的总时限
        assertEquals("请求超时", NetError.describe(InterruptedIOException("timeout")))
    }

    @Test
    fun `读超时不能被父类分支吃掉`() {
        // SocketTimeoutException 是 InterruptedIOException 的子类。
        // 判定顺序写反的话，读超时会显示成「请求超时」——两种超时的处置方式不同：
        // 读超时是服务端算得慢，请求超时多半是整条链路不通。
        assertEquals("连接超时", NetError.describe(SocketTimeoutException("timeout")))
    }

    @Test
    fun `域名解析失败与端口拒绝分开说`() {
        assertEquals("域名解析失败", NetError.describe(UnknownHostException("relay.example")))
        assertEquals("端口拒绝连接", NetError.describe(java.net.ConnectException("refused")))
    }

    @Test
    fun `未知异常至少带上类名且不超长`() {
        val s = NetError.describe(IllegalStateException("a".repeat(200)))
        assertTrue("要能看出是哪类异常：$s", s.startsWith("IllegalStateException"))
        assertTrue("卡片副标题一行放不下：$s（${s.length} 字）", s.length <= 40)
    }

    @Test
    fun `没有 message 的异常也要有说法`() {
        assertEquals("IllegalStateException", NetError.describe(IllegalStateException()))
    }
}
