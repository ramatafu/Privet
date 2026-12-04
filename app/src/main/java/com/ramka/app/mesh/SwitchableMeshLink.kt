package com.ramka.app.mesh

import com.ramka.network.mesh.MeshLink
import com.ramka.network.mesh.SimMeshLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/** Транспорт, выбранный на dev-экране «Радио». */
enum class RadioMode {
    /** Радио не подключено: сообщения идут по LAN (поведение release-сборки). */
    LAN,
    /** Симулированная нода [SimMeshLink]. */
    SIM_MESH,
    /** Реальная нода по BLE — этап L5, пока не доступна. */
    MESHTASTIC
}

/**
 * [MeshLink] с переключаемым источником. В release-сборке режим всегда [RadioMode.LAN] (экран «Радио» есть только в debug).
 * Когда появится `BleMeshLink` (L5), он заменит [RadioMode.MESHTASTIC] здесь, а не в остальном коде.
 */
class SwitchableMeshLink(scope: CoroutineScope, val sim: SimMeshLink) : MeshLink {
    private val _mode = MutableStateFlow(RadioMode.LAN)
    val mode: StateFlow<RadioMode> = _mode.asStateFlow()

    /** `false`, если режим недоступен (MESHTASTIC до L5): режим не меняется. */
    fun setMode(mode: RadioMode): Boolean {
        if (mode == RadioMode.MESHTASTIC) return false
        // Повторный выбор того же режима — не-операция. Иначе sim.connect() закрывал канал, который читает клиент, а `connected`
        // оставался true (StateFlow не эмитит то же значение): сессия клиента завершалась и больше не стартовала (состояние «не подключено»).
        if (mode == _mode.value) return true
        if (mode == RadioMode.SIM_MESH) sim.connect() else sim.disconnectLink()
        _mode.value = mode
        return true
    }

    override val connected: StateFlow<Boolean> =
        combine(_mode, sim.connected) { m, c -> m == RadioMode.SIM_MESH && c }
            .stateIn(scope, SharingStarted.Eagerly, false)

    override val fromRadio: Flow<ByteArray> = flow { emitAll(sim.fromRadio) }

    override suspend fun write(toRadio: ByteArray): Boolean =
        if (_mode.value == RadioMode.SIM_MESH) sim.write(toRadio) else false

    override suspend fun disconnect() = sim.disconnectLink()
}
