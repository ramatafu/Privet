package com.ramka.app.mesh

import com.ramka.network.mesh.MeshLink
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Временный [MeshLink], пока нет BLE (этап L5): соединения с нодой нет и не будет, запись не удаётся. Клиент [com.ramka.network.mesh.MeshtasticClient]
 * при этом остаётся в состоянии «не подключено» — поведение приложения такое же, как до L4. Заменяется на `BleMeshLink` одной строкой в `AppModule`.
 */
class UnavailableMeshLink : MeshLink {
    override val connected: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override val fromRadio: Flow<ByteArray> = emptyFlow()
    override suspend fun write(toRadio: ByteArray): Boolean = false
    override suspend fun disconnect() = Unit
}
