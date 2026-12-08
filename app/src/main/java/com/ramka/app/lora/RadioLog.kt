package com.ramka.app.lora

import com.ramka.app.mesh.SwitchableMeshLink
import com.ramka.data.repository.MeshtasticTransportRepository
import com.ramka.domain.lora.RadioState
import com.ramka.network.mesh.MeshtasticClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал радиоподсистемы для dev-экрана «Радио». Живёт всё время работы приложения (а не экрана), поэтому в нём видны и отправка из чата,
 * и приём «привета». Только в debug-сборке ([enabled]); хранит имена событий, nodeId и размеры — без содержимого сообщений, имён и ключей.
 */
class RadioLog(
    scope: CoroutineScope,
    link: SwitchableMeshLink,
    client: MeshtasticClient,
    transport: MeshtasticTransportRepository,
    lan: com.ramka.network.local.SecureLanChannel,
    lanDiscovery: com.ramka.network.local.LanDiscoveryService,
    lanBinder: com.ramka.app.network.LanSocketBinder,
    lanVisibility: com.ramka.app.discovery.LanVisibilityController,
    private val enabled: Boolean
) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    /** Последние строки, новые в конце. */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun add(text: String) {
        if (!enabled) return
        val line = "${time.format(Date())} $text"
        _lines.update { (it + line).takeLast(MAX_LINES) }
    }

    fun clear() { _lines.value = emptyList() }

    init {
        if (enabled) {
            scope.launch { link.sim.events.collect { add(it) } }
            scope.launch { link.ble.events.collect { add(it) } }
            scope.launch { link.tcp.events.collect { add(it) } }
            scope.launch { client.events.collect { add(it) } }
            scope.launch { transport.diagnostics.collect { add(it) } }
            scope.launch { lan.events.collect { add(it) } }
            scope.launch { lanDiscovery.events.collect { add(it) } }
            scope.launch { lanBinder.events.collect { add(it) } }
            scope.launch { lanVisibility.enabled.collect { add("LAN: видимость в сети (mDNS) ${if (it) "включена" else "выключена в настройках — анонса не будет"}") } }
            scope.launch { link.mode.collect { add("режим транспорта: ${it.name}") } }
            scope.launch {
                client.state.collect { s ->
                    add(
                        when (s) {
                            RadioState.Disconnected -> "радио: не подключено"
                            RadioState.Connecting -> "радио: подключение…"
                            is RadioState.Ready -> "радио: готово ${s.ownNodeId}"
                        }
                    )
                }
            }
        }
    }

    private companion object { const val MAX_LINES = 300 }
}
