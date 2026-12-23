package com.coinsentinel.oss.net

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

object NetError {

    fun describe(t: Throwable): String {
        val name = t.javaClass.simpleName
        return when {
            t is UnknownHostException -> "域名解析失败"
            t is SSLHandshakeException -> "TLS 握手被拒绝"
            t is SSLException -> "TLS 连接异常"
            t is SocketTimeoutException -> "连接超时"
            // OkHttp 的 callTimeout 抛的是 InterruptedIOException("timeout")，
            // 不是 SocketTimeoutException。不单独判会显示成
            // 「InterruptedIOException timeout」，用户看不懂这是超时
            t is java.io.InterruptedIOException -> "请求超时"
            t is ConnectException -> "端口拒绝连接"
            name.contains("RouteException") -> "网络不可达"
            t.message.isNullOrBlank() -> name
            else -> "$name ${t.message}".take(40)
        }
    }
}
