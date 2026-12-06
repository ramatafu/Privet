package com.ramka.network.local

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Определяет собственный IPv4-адрес в локальной сети для вставки в QR-приглашение
 * (вариант A из п. 3.6 — ручной адрес имеет приоритет над mDNS).
 * Не использует разрешения на геолокацию.
 *
 * Адрес выбирается не «первый попавшийся»: у телефона с включёнными мобильными данными интерфейс сотовой сети (rmnet*, ccmni*) может идти
 * раньше Wi-Fi, и в QR попал бы адрес, недостижимый для второго телефона. Предпочитаются интерфейсы Wi-Fi/Ethernet/точки доступа и частные
 * адреса (192.168/16, 172.16/12, 10/8, 169.254/16); сотовые, VPN и служебные интерфейсы не используются.
 */
object LanAddressUtil {

    /** Кандидат: имя интерфейса и его IPv4-адрес. */
    data class Candidate(val interfaceName: String, val address: Inet4Address)

    fun getLocalIpv4Address(): String? {
        val candidates = NetworkInterface.getNetworkInterfaces()?.asSequence()
            ?.filter { !it.isLoopback && it.isUp }
            ?.flatMap { ni -> ni.inetAddresses.asSequence().filterIsInstance<Inet4Address>().map { Candidate(ni.name, it) } }
            ?.toList().orEmpty()
        return pick(candidates)
    }

    /** Выбор лучшего кандидата (без обращений к системе — проверяется тестами). `null`, если подходящего нет. */
    fun pick(candidates: List<Candidate>): String? =
        candidates
            .filter { !isExcludedInterface(it.interfaceName) && LanAddressPolicy.isLocal(it.address) && !it.address.isLoopbackAddress }
            .sortedBy { rank(it) }
            .firstOrNull()
            ?.address?.hostAddress

    private fun isExcludedInterface(name: String): Boolean {
        val n = name.lowercase()
        return EXCLUDED_PREFIXES.any { n.startsWith(it) }
    }

    /** Чем меньше, тем лучше: Wi-Fi/Ethernet/AP, затем остальные; частный адрес 192.168/16 и т. п. выше link-local 169.254/16. */
    private fun rank(c: Candidate): Int {
        val n = c.interfaceName.lowercase()
        val byName = if (PREFERRED_PREFIXES.any { n.startsWith(it) }) 0 else 10
        val byAddress = if (c.address.isLinkLocalAddress) 5 else 0
        return byName + byAddress
    }

    private val PREFERRED_PREFIXES = listOf("wlan", "eth", "en", "ap", "swlan", "softap", "br")
    private val EXCLUDED_PREFIXES = listOf("rmnet", "ccmni", "ppp", "tun", "clat", "v4-", "dummy", "lo", "usb", "rndis", "p2p")
}
