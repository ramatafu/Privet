package com.ramka.app.connection

import android.content.Context
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

data class LinkSnapshot(val network: NetworkKind, val loraReady: Boolean = false)

@Singleton
class ConnectionLinkMonitor @Inject constructor(
    @ApplicationContext context: Context,
    radio: RadioTransport,
    appScope: CoroutineScope
) {
    val link: StateFlow<LinkSnapshot> = combine(
        NetworkKindMonitor(context).observe(),
        radio.state.map { it is RadioState.Ready }
    ) { network, loraReady -> LinkSnapshot(network, loraReady) }
        .stateIn(appScope, SharingStarted.WhileSubscribed(5_000), LinkSnapshot(NetworkKind.NONE))
}
