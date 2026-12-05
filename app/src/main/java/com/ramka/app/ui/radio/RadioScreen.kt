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
import com.ramka.app.mesh.RadioMode
import com.ramka.app.ui.qr.PortraitCaptureActivity
import com.ramka.app.ui.qr.QrCodeImage
import com.ramka.domain.lora.RadioState

/** dev-экран «Радио». Маршрут регистрируется только при `BuildConfig.DEBUG` (см. RamkaNavHost). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadioScreen(onBack: () -> Unit, viewModel: RadioViewModel = hiltViewModel()) {
    val mode by viewModel.mode.collectAsState()
    val state by viewModel.radioState.collectAsState()
    val nodes by viewModel.nodes.collectAsState()
    val invite by viewModel.inviteText.collectAsState()
    val log by viewModel.log.collectAsState()
    val context = LocalContext.current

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
            ModeRow("MeshtasticClient (BLE) — L5", mode == RadioMode.MESHTASTIC, false) { viewModel.selectMode(RadioMode.MESHTASTIC) }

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

            HorizontalDivider()
            Button(onClick = viewModel::showQr, modifier = Modifier.fillMaxWidth()) { Text("Показать QR") }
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
