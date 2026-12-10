package com.ramka.app.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ramka.app.connection.ColorLora
import com.ramka.app.connection.ColorP2p
import com.ramka.domain.model.TransportChannel

/** Значок активного канала в шапке чата: Wi-Fi — локальная сеть, антенна — LoRa. Цвета как у логотипа. */
@Composable
internal fun ChannelBadge(channel: TransportChannel, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    val (icon, tint, label) = when (channel) {
        TransportChannel.LOCAL_WIFI -> Triple(Icons.Filled.Wifi, ColorP2p, "Канал: локальная сеть")
        TransportChannel.LORA -> Triple(Icons.Filled.CellTower, ColorLora, "Канал: LoRa")
        TransportChannel.BLE_DIRECT -> Triple(Icons.Filled.Bluetooth, ColorP2p, "Канал: Bluetooth напрямую")
    }
    Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = modifier.size(size))
}

