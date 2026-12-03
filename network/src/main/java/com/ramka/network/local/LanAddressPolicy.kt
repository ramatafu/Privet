package com.ramka.network.local

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Политика «только локальная сеть» для LAN-канала. Разрешение INTERNET в манифесте нужно Android для любых сокетов (и локальных тоже),
 * поэтому внешний трафик закрывается здесь, в коде: канал соединяется и принимает соединения только с локальными адресами —
 * петля, частные (RFC 1918), link-local (169.254/16, fe80::/10) и ULA (fc00::/7). Имена хостов не разрешаются (DNS не используется):
 * допускаются только литералы IP.
 */
object LanAddressPolicy {

    private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun isLiteralIp(host: String): Boolean = IPV4.matches(host) || (host.contains(':') && host.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' })

    fun isLocal(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
    }

    /** `true`, если [host] — литерал IP локального адреса. Никаких DNS-запросов. */
    fun allows(host: String): Boolean {
        if (!isLiteralIp(host)) return false
        return try {
            isLocal(InetAddress.getByName(host.substringBefore('%')))
        } catch (e: Exception) {
            false
        }
    }
}
