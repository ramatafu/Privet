package com.ramka.app.ble.direct

import com.ramka.app.mesh.RadioMode
import com.ramka.app.mesh.SwitchableMeshLink
import com.ramka.network.ble.DirectBleLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Включает и выключает прямой BLE вслед за режимом «Радио (dev)»: [RadioMode.DIRECT_BLE] — реклама и приём подключений идут, любой другой — всё остановлено
 * (никакого фонового Bluetooth у тех, кто функцию не включал). Разрешения и включённый Bluetooth проверяет экран «Подключить телефон (BLE)» до выбора режима;
 * если их нет, [DirectBleLink.start] вернёт `false`, а причина попадёт в `DirectBleLink.error`.
 */
class DirectBleController(private val scope: CoroutineScope, private val mode: SwitchableMeshLink, private val link: DirectBleLink) {
    fun start() {
        mode.mode.distinctUntilChanged().onEach { m ->
            if (m == RadioMode.DIRECT_BLE) {
                link.start()
            } else if (link.enabled.value) {
                link.stop()
            }
        }.launchIn(scope)
    }
}
