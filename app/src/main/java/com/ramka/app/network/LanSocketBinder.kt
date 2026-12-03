package com.ramka.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Привязывает LAN-сокеты к локальной сети (Wi-Fi/Ethernet) через [NetworkRequest]; мобильная сеть для LAN-канала недоступна.
 *
 * Запрос НЕ требует `NET_CAPABILITY_NOT_INTERNET`: такое условие выполняют только сети без выхода в интернет (точка доступа без аплинка,
 * Wi-Fi Direct), а обычная домашняя Wi-Fi-сеть его не выполняет, и LAN-канал перестал бы работать у большинства. Вместо этого
 * `NET_CAPABILITY_INTERNET` убирается из запроса (подходят сети с интернетом и без), а из подходящих предпочитается сеть БЕЗ интернета
 * (`NOT_INTERNET`), если такая есть. Сам внешний трафик закрывается [com.ramka.network.local.LanAddressPolicy] (только локальные адреса).
 */
class LanSocketBinder(context: Context) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** Подходящие сети → «без интернета» (`true`). */
    private val networks = ConcurrentHashMap<Network, Boolean>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { networks.putIfAbsent(network, false) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            networks[network] = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        override fun onLost(network: Network) { networks.remove(network) }
    }

    init {
        val manager = cm
        if (manager != null) {
            for (transport in intArrayOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET)) {
                val request = NetworkRequest.Builder()
                    .addTransportType(transport)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                runCatching { manager.registerNetworkCallback(request, callback) }
            }
        }
    }

    /** Привязывает [socket] к локальной сети; [IOException], если её нет (например, телефон только в мобильной сети). */
    fun bind(socket: Socket) {
        val net = networks.entries.sortedByDescending { it.value }.firstOrNull()?.key
            ?: throw IOException("нет локальной сети (Wi-Fi/Ethernet)")
        net.bindSocket(socket)
    }
}
