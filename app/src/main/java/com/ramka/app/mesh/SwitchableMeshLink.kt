package com.ramka.app.mesh

import com.ramka.app.ble.BleMeshLink
import com.ramka.network.mesh.MeshLink
import com.ramka.network.mesh.SimMeshLink
import com.ramka.network.mesh.TcpMeshLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn

/** Транспорт, выбранный на dev-экране «Радио». */
enum class RadioMode {
    /** Радио не подключено: сообщения идут по LAN (поведение release-сборки). */
    LAN,
    /** Симулированная нода [SimMeshLink]. */
    SIM_MESH,
    /** Реальная нода по BLE ([BleMeshLink]); подключение к конкретной ноде — отдельным действием (поиск и «Подключиться»). */
    BLE_MESH,
    /** Реальная нода по Wi-Fi ([TcpMeshLink], TCP-порт 4403); адрес ноды вводится на экране «Подключить ноду (Wi-Fi)». */
    TCP_MESH,
    /**
     * Прямой BLE телефон ↔ телефон ([com.ramka.network.ble.DirectBleLink], L9): ноды Meshtastic нет, радио-линк не используется (как в [LAN]),
     * а BLE-канал между телефонами включается отдельно ([com.ramka.app.ble.direct.DirectBleController]) и участвует в выборе канала доставки.
     */
    DIRECT_BLE
}

/**
 * [MeshLink] с переключаемым источником. В release-сборке режим всегда [RadioMode.LAN] (экран «Радио» есть только в debug).
 * Смена режима отключает покинутый источник; выбор [RadioMode.BLE_MESH] и [RadioMode.TCP_MESH] сам к ноде не подключает; [RadioMode.DIRECT_BLE] ноду не использует.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchableMeshLink(scope: CoroutineScope, val sim: SimMeshLink, val ble: BleMeshLink, val tcp: TcpMeshLink) : MeshLink {
    private val _mode = MutableStateFlow(RadioMode.LAN)
    val mode: StateFlow<RadioMode> = _mode.asStateFlow()

    /** Всегда `true`; результат оставлен для вызывающего кода. */
    fun setMode(mode: RadioMode): Boolean {
        // Повторный выбор того же режима — не-операция. Иначе sim.connect() сбрасывал бы очередь при connected=true
        // (StateFlow не эмитит то же значение), и сессия клиента не перезапустилась бы.
        if (mode == _mode.value) return true
        // Покидаем прежний режим: гасим его источник.
        when (_mode.value) {
            RadioMode.SIM_MESH -> sim.disconnectLink()
            RadioMode.BLE_MESH -> ble.disconnectUser()
            RadioMode.TCP_MESH -> tcp.disconnectUser()
            RadioMode.LAN, RadioMode.DIRECT_BLE -> Unit
        }
        if (mode == RadioMode.SIM_MESH) sim.connect()
        _mode.value = mode
        return true
    }

    override val connected: StateFlow<Boolean> =
        _mode.flatMapLatest { m ->
            when (m) {
                RadioMode.LAN, RadioMode.DIRECT_BLE -> flowOf(false)
                RadioMode.SIM_MESH -> sim.connected
                RadioMode.BLE_MESH -> ble.connected
                RadioMode.TCP_MESH -> tcp.connected
            }
        }.stateIn(scope, SharingStarted.Eagerly, false)

    private fun active(): MeshLink? = when (_mode.value) {
        RadioMode.LAN, RadioMode.DIRECT_BLE -> null
        RadioMode.SIM_MESH -> sim
        RadioMode.BLE_MESH -> ble
        RadioMode.TCP_MESH -> tcp
    }

    /** Источник выбирается в момент подписки (клиент подписывается уже после `connected = true`, режим к тому времени выбран). */
    override val fromRadio: Flow<ByteArray> = flow { active()?.let { emitAll(it.fromRadio) } }

    override suspend fun write(toRadio: ByteArray): Boolean = active()?.write(toRadio) ?: false

    override suspend fun disconnect() { active()?.disconnect() }
}
