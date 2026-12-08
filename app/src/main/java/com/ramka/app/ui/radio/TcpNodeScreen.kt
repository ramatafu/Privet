package com.ramka.app.ui.radio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

/**
 * Экран «Подключить ноду (Wi-Fi)» (только debug, открывается из «Радио (dev)»). Нода — стационарная Heltec V3 в домашней Wi-Fi,
 * TCP-порт Meshtastic 4403. IP вводится вручную или берётся из поиска по mDNS (`_meshtastic._tcp`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TcpNodeScreen(onBack: () -> Unit, viewModel: TcpNodeViewModel = hiltViewModel()) {
    val status by viewModel.status.collectAsState()
    val error by viewModel.errorText.collectAsState()
    val target by viewModel.target.collectAsState()
    val scanning by viewModel.scanning.collectAsState()
    val found by viewModel.found.collectAsState()

    var ip by rememberSaveable { mutableStateOf("") }
    // Пароль не сохраняется при повороте экрана и вообще нигде: обычный remember, а не rememberSaveable.
    var password by remember { mutableStateOf("") }
    val idle = status is WifiNodeStatus.Disconnected

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Подключить ноду (Wi-Fi)") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }
        )
    }) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                when (val s = status) {
                    WifiNodeStatus.Disconnected -> "Отключено"
                    WifiNodeStatus.Connecting -> "Подключение…" + target?.let { " ($it)" }.orEmpty()
                    is WifiNodeStatus.Connected -> "Подключено — ${s.name ?: "нода без имени"} (${s.nodeId})"
                },
                style = MaterialTheme.typography.titleMedium
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }

            OutlinedTextField(
                value = ip,
                onValueChange = { ip = it.filter { c -> c.isDigit() || c == '.' } },
                label = { Text("IP ноды (порт 4403)") },
                placeholder = { Text("192.168.1.50") },
                singleLine = true,
                enabled = idle,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Пароль (необязательно)") },
                singleLine = true,
                enabled = idle,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                supportingText = { Text("Meshtastic 2.7 по TCP пароль не проверяет, поэтому он никуда не передаётся и не сохраняется.") },
                modifier = Modifier.fillMaxWidth()
            )

            if (idle) {
                Button(onClick = { viewModel.connect(ip, password) }, enabled = ip.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Подключиться") }
            } else {
                OutlinedButton(onClick = viewModel::disconnect, modifier = Modifier.fillMaxWidth()) { Text("Отключиться") }
            }

            HorizontalDivider()
            Text("Автообнаружение (mDNS)", style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = viewModel::startScan, enabled = idle && !scanning, modifier = Modifier.fillMaxWidth()) {
                Text(if (scanning) "Поиск…" else "Найти ноду в сети")
            }
            if (!scanning && found.isEmpty()) {
                Text(
                    "Нода должна быть в той же Wi-Fi сети, а Wi-Fi включён в её настройках. Если ничего не нашлось — введите IP вручную " +
                        "(он есть в приложении Meshtastic или в списке клиентов роутера).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                )
            }
            found.forEach { node ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(node.name)
                        Text("${node.host}:${node.port}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    OutlinedButton(onClick = { ip = node.host }, enabled = idle) { Text("Взять IP") }
                    Button(onClick = { viewModel.connectFound(node, password) }, enabled = idle, modifier = Modifier.padding(start = 8.dp)) { Text("Подключиться") }
                }
            }
        }
    }
}
