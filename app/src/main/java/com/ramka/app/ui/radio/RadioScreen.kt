package com.ramka.app.ui.radio

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import com.ramka.app.ble.BleError
import com.ramka.app.ble.BlePermissions
import com.ramka.app.ble.BleState
import com.ramka.app.mesh.RadioMode
import com.ramka.app.ui.qr.PortraitCaptureActivity
import com.ramka.app.ui.qr.QrCodeImage
import com.ramka.domain.lora.RadioState
import com.ramka.network.local.LanServerState
import com.ramka.network.mesh.TcpState

/** dev-экран «Радио». Маршрут регистрируется только при `BuildConfig.DEBUG` (см. RamkaNavHost). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadioScreen(onBack: () -> Unit, onOpenWifiNode: () -> Unit = {}, onOpenBlePhone: () -> Unit = {}, viewModel: RadioViewModel = hiltViewModel()) {
    val mode by viewModel.mode.collectAsState()
    val state by viewModel.radioState.collectAsState()
    val nodes by viewModel.nodes.collectAsState()
    val invite by viewModel.inviteText.collectAsState()
    val log by viewModel.log.collectAsState()
    val lanState by viewModel.lanServerState.collectAsState()
    val lanAddress by viewModel.lanAddress.collectAsState()
    val lanInvite by viewModel.lanInviteText.collectAsState()
    val bleState by viewModel.bleState.collectAsState()
    val bleScanning by viewModel.bleScanning.collectAsState()
    val bleNodes by viewModel.bleNodes.collectAsState()
    val bleMessage by viewModel.bleMessage.collectAsState()
    val ownNodeName by viewModel.ownNodeName.collectAsState()
    val bleDeviceName by viewModel.bleDeviceName.collectAsState()
    val tcpState by viewModel.tcpState.collectAsState()
    val tcpTarget by viewModel.tcpTarget.collectAsState()
    val tcpError by viewModel.tcpError.collectAsState()
    val context = LocalContext.current

    // BLE: сначала разрешения, затем включённый Bluetooth, затем само действие.
    var pendingBleAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showBluetoothOffDialog by remember { mutableStateOf(false) }
    fun runWhenBleReady(action: () -> Unit) {
        if (!BlePermissions.hasAll(context)) { pendingBleAction = action; return }
        if (!BlePermissions.isEnabled(context)) { pendingBleAction = action; showBluetoothOffDialog = true; return }
        action()
    }
    val blePermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingBleAction
        if (action != null && BlePermissions.hasAll(context)) {
            pendingBleAction = null
            runWhenBleReady(action)
        } else if (action != null) {
            pendingBleAction = null
            viewModel.reportBleError(BleError.PERMISSION)
        }
    }
    val enableBluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val action = pendingBleAction
        pendingBleAction = null
        if (action != null && BlePermissions.isEnabled(context)) action()
    }
    LaunchedEffect(pendingBleAction) {
        // Запрос недостающих разрешений запускаем, когда отложено действие, а разрешений нет.
        if (pendingBleAction != null && !BlePermissions.hasAll(context)) blePermissionLauncher.launch(BlePermissions.missing(context).toTypedArray())
    }
    if (showBluetoothOffDialog) {
        AlertDialog(
            onDismissRequest = { showBluetoothOffDialog = false; pendingBleAction = null },
            title = { Text("Включите Bluetooth") },
            text = { Text("Для связи с нодой нужен включённый Bluetooth.") },
            confirmButton = {
                TextButton(onClick = {
                    showBluetoothOffDialog = false
                    enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }) { Text("Включить") }
            },
            dismissButton = { TextButton(onClick = { showBluetoothOffDialog = false; pendingBleAction = null }) { Text("Отмена") } }
        )
    }

    val scanOptions = remember {
        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
            .setCaptureActivity(PortraitCaptureActivity::class.java).setOrientationLocked(false)
    }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let(viewModel::onQrScanned) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanLauncher.launch(scanOptions)
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Радио (dev)") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }
        )
    }) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Транспорт", style = MaterialTheme.typography.titleMedium)
            ModeRow("LAN (радио выключено)", mode == RadioMode.LAN, true) { viewModel.selectMode(RadioMode.LAN) }
            ModeRow("SimMeshLink (симуляция ноды)", mode == RadioMode.SIM_MESH, true) { viewModel.selectMode(RadioMode.SIM_MESH) }
            ModeRow("BleMeshLink (нода по Bluetooth)", mode == RadioMode.BLE_MESH, true) { viewModel.selectMode(RadioMode.BLE_MESH) }
            ModeRow("TcpMeshLink (нода по Wi-Fi)", mode == RadioMode.TCP_MESH, true) { viewModel.selectMode(RadioMode.TCP_MESH) }
            ModeRow("DirectBleLink (телефон по Bluetooth, без ноды)", mode == RadioMode.DIRECT_BLE, true) { viewModel.selectMode(RadioMode.DIRECT_BLE) }

            Text(
                when (val s = state) {
                    RadioState.Disconnected -> "Нода: не подключена"
                    RadioState.Connecting -> "Нода: подключение…"
                    is RadioState.Ready -> "Нода: готова, nodeId ${s.ownNodeId}"
                },
                style = MaterialTheme.typography.bodyMedium
            )

            Text("Ноды (${nodes.size})", style = MaterialTheme.typography.titleMedium)
            if (nodes.isEmpty()) Text("—", color = MaterialTheme.colorScheme.secondary)
            nodes.values.forEach { n -> Text("${n.nodeId}  ${n.longName ?: ""} ${n.shortName?.let { "($it)" } ?: ""}") }

            if (mode == RadioMode.LAN) {
                HorizontalDivider()
                Text("LAN", style = MaterialTheme.typography.titleMedium)
                Text(
                    when (val s = lanState) {
                        is LanServerState.Listening -> "Сервер слушает порт ${s.port} · адрес ${lanAddress ?: "нет Wi-Fi"}"
                        LanServerState.Stopped -> "Сервер не запущен"
                        is LanServerState.Failed -> "Сервер не запустился: ${s.reason} (повтор каждые 10 с, см. журнал)"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    "Это не веб-сервер: порт говорит на защищённом протоколе приложения, браузером его не проверить. " +
                        "Чтобы добавить контакт, второй телефон сканирует QR: «+» → «Добавить контакт (QR)».",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                )
                Button(onClick = viewModel::showLanQr, modifier = Modifier.fillMaxWidth()) { Text("Показать QR (LAN)") }
                lanInvite?.let { QrCodeImage(it) }
            }

            if (mode == RadioMode.BLE_MESH) {
                HorizontalDivider()
                Text("Подключить ноду (BLE)", style = MaterialTheme.typography.titleMedium)
                Text(
                    when (bleState) {
                        BleState.DISCONNECTED -> "Bluetooth: отключено"
                        BleState.CONNECTING -> "Bluetooth: подключение…"
                        BleState.CONNECTED -> "Bluetooth: подключено" + (ownNodeName ?: bleDeviceName)?.let { " — $it" }.orEmpty()
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                bleMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Text(
                    "При первом подключении система попросит PIN сопряжения: введите код с экрана ноды.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { runWhenBleReady(viewModel::startScan) }, enabled = !bleScanning) {
                        Text(if (bleScanning) "Поиск…" else "Сканировать ноды")
                    }
                    if (bleState != BleState.DISCONNECTED) OutlinedButton(onClick = viewModel::disconnectBle) { Text("Отключиться") }
                }
                bleNodes.forEach { node ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text(node.name ?: "Meshtastic (без имени)")
                            Text("${node.address} · ${node.rssi} дБм", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                        }
                        OutlinedButton(
                            onClick = { runWhenBleReady { viewModel.connectBle(node) } },
                            enabled = bleState == BleState.DISCONNECTED
                        ) { Text("Подключиться") }
                    }
                }
            }

            if (mode == RadioMode.DIRECT_BLE) {
                HorizontalDivider()
                Text("Телефон по Bluetooth", style = MaterialTheme.typography.titleMedium)
                Text("Прямая связь с телефоном Privet рядом (~10 м), без ноды, Wi-Fi и серверов.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = onOpenBlePhone, modifier = Modifier.fillMaxWidth()) { Text("Подключить телефон (BLE)…") }
            }

            if (mode == RadioMode.TCP_MESH) {
                HorizontalDivider()
                Text("Нода по Wi-Fi", style = MaterialTheme.typography.titleMedium)
                Text(
                    when (tcpState) {
                        TcpState.DISCONNECTED -> "Wi-Fi: отключено"
                        TcpState.CONNECTING -> "Wi-Fi: подключение…" + tcpTarget?.let { " ($it)" }.orEmpty()
                        TcpState.CONNECTED -> "Wi-Fi: соединение открыто" + tcpTarget?.let { " ($it)" }.orEmpty() + (ownNodeName?.let { " — $it" }.orEmpty())
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                tcpError?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Button(onClick = onOpenWifiNode, modifier = Modifier.fillMaxWidth()) { Text("Подключить ноду (Wi-Fi)…") }
            }

            HorizontalDivider()
            Button(onClick = viewModel::showQr, modifier = Modifier.fillMaxWidth()) { Text("Показать LoRa-QR") }
            invite?.let {
                QrCodeImage(it)
                OutlinedButton(onClick = viewModel::simScansMyQr, modifier = Modifier.fillMaxWidth()) { Text("Sim сканирует мой QR (привет → контакт)") }
            }
            Button(
                onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanLauncher.launch(scanOptions)
                    else cameraLauncher.launch(Manifest.permission.CAMERA)
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Сканировать QR") }
            Button(onClick = viewModel::sendHelloToSim, modifier = Modifier.fillMaxWidth()) { Text("Отправить привет симулированной ноде") }

            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Журнал", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = viewModel::clearLog) { Text("Очистить") }
            }
            log.asReversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun ModeRow(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(label, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
    }
}
