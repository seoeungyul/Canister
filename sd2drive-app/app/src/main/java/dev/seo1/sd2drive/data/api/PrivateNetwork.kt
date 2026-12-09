package dev.seo1.sd2drive.data.api

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * 평문 HTTP 는 집 안 네트워크 주소로만 (network_security_config.xml 설명 참고).
 * IP 리터럴과 *.local 만 허용한다. 이름을 DNS 로 풀어 보지 않는다(DNS 를 속이면 우회되므로).
 */
object PrivateNetwork {
    fun isAllowedHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost") return true
        if (h.endsWith(".local") && h.length > 6) return true
        val addr = parseLiteral(h) ?: return false
        return isPrivate(addr)
    }

    private fun parseLiteral(h: String): InetAddress? {
        val v4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(h)
        if (v4 != null) {
            val b = v4.groupValues.drop(1).map { it.toInt() }
            if (b.any { it > 255 }) return null
            return InetAddress.getByAddress(b.map { it.toByte() }.toByteArray())
        }
        val noZone = h.substringBefore('%')     // fe80::1%wlan0 → fe80::1
        if (':' in noZone && noZone.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) {
            // 리터럴만 (InetAddress.getByName 은 리터럴이면 DNS 를 쓰지 않는다)
            return runCatching { InetAddress.getByName(noZone) }.getOrNull()
        }
        return null
    }

    fun isPrivate(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) return true
        val b = addr.address
        return when (addr) {
            is Inet4Address -> {
                val a0 = b[0].toInt() and 0xff
                val a1 = b[1].toInt() and 0xff
                a0 == 100 && a1 in 64..127      // CGNAT (Tailscale 등)
            }
            is Inet6Address -> (b[0].toInt() and 0xfe) == 0xfc   // ULA fc00::/7
            else -> false
        }
    }
}

class PrivateNetworkInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps && !PrivateNetwork.isAllowedHost(url.host)) {
            throw IOException("blocked_public_cleartext: ${url.host}")
        }
        return chain.proceed(chain.request())
    }
}
