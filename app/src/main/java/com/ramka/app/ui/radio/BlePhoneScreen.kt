package com.ramka.app.ui.radio

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ramka.app.ble.direct.DirectBlePermissions
import com.ramka.network.ble.BleError

/**
 * Экран «Подключить телефон (BLE)» (только debug, из «Радио (dev)»): прямая связь с телефоном Privet рядом без ноды и Wi-Fi.
 * Контакт нужен заранее — через QR (по Bluetooth контакты не создаются: любой рядом мог бы подсунуть себя). Незнакомые устройства в списке видны,
 * но подключиться к ним нельзя. Нажмите «Показать QR», чтобы собеседник добавил вас, и отсканируйте его QR.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BlePhoneScreen(onBack: () -> Unit, onShowQr: () -> Unit, viewModel: BlePhoneViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    val status by viewModel.status.collectAsState()
    val nearby by viewModel.nearby.collectAsState()
    val peers by viewModel.peers.collectAsState()
    val error by viewModel.error.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val enabled = status !is BlePhoneStatus.Off

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) viewModel.enable()
    }
    fun enableWithPermissions(context: Context) {
        val missing = DirectBlePermissions.missing(context)
        if (missing.isEmpty()) viewModel.enable() else permissionLauncher.launch(missing.toTypedArray())
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Подключить телефон (BLE)") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                when (val s = status) {
                    BlePhoneStatus.Off -> "Выключено"
                    BlePhoneStatus.Idle -> "Включено: телефон виден рядом, можно искать"
                    BlePhoneStatus.Scanning -> "Сканирование…"
                    BlePhoneStatus.Connecting -> "Подключение…"
                    is BlePhoneStatus.Connected -> "Подключено — " + s.names.joinToString(", ")
                },
                style = MaterialTheme.typography.titleMedium
            )
            error?.let {
                Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (it == BleError.UNAVAILABLE) OutlinedButton(onClick = viewModel::retryStart) { Text("Повторить (после включения Bluetooth)") }
            }

            if (!enabled) {
                Button(onClick = { enableWithPermissions(ctx) }, modifier = Modifier.fillMaxWidth()) { Text("Включить Bluetooth-связь") }
                Text(
                    "Нужны разрешения Bluetooth. Включится реклама «Privet-XXXX» (имя вашего телефона не передаётся) и приём подключений от ваших контактов.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                )
            } else {
                Button(onClick = viewModel::scan, enabled = status !is BlePhoneStatus.Scanning, modifier = Modifier.fillMaxWidth()) {
                    Text(if (status is BlePhoneStatus.Scanning) "Поиск…" else "Найти устройства рядом")
                }
                OutlinedButton(onClick = onShowQr, modifier = Modifier.fillMaxWidth()) { Text("Показать QR") }

                if (peers.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Подключено", style = MaterialTheme.typography.titleMedium)
                    peers.forEach { p ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(viewModel.nameOf(p, contacts))
                                Text(if (p.weInitiated) "вы подключились" else "подключился собеседник", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                            }
                            OutlinedButton(onClick = { viewModel.disconnect(p) }) { Text("Отключиться") }
                        }
                    }
                }

                HorizontalDivider()
                Text("Рядом", style = MaterialTheme.typography.titleMedium)
                if (nearby.isEmpty()) {
                    Text(
                        if (status is BlePhoneStatus.Scanning) "Ищем…" else "Пока никого. Нажмите «Найти устройства рядом»; у собеседника должна быть включена эта же функция. Дальность около 10 м.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                    )
                }
                nearby.forEach { d ->
                    val connected = peers.any { it.deviceId == d.deviceId }
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = d.contact != null && !connected) { viewModel.connect(d.deviceId) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name)
                            Text(
                                when {
                                    connected -> "подключено"
                                    d.contact != null -> "в ваших контактах — нажмите, чтобы подключиться"
                                    else -> "не в контактах — добавьте человека по QR"
                                },
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        Text("${d.rssi} дБм", style = MaterialTheme.typography.bodySmall)
                    }
                }

                HorizontalDivider()
                OutlinedButton(onClick = viewModel::disable, modifier = Modifier.fillMaxWidth()) { Text("Выключить Bluetooth-связь") }
            }
        }
    }
}
