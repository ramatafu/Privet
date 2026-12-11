package com.ramka.app.ui.groups

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ramka.app.ui.contacts.ContactAvatar
import com.ramka.app.ui.contacts.displayName
import java.text.DateFormat
import java.util.Date

/**
 * Экран «О группе» (кнопка «i» в шапке чата): название, создатель, дата, участники со статусом связи («связан» — пакеты группы идут ему напрямую),
 * «Связать» у несвязанных и красная «Покинуть группу» внизу. Выход — только локальный: группа и ключ удаляются с этого устройства, остальные ничего не узнают.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupInfoScreen(onBack: () -> Unit, onLeft: () -> Unit, viewModel: GroupInfoViewModel = hiltViewModel()) {
    val group by viewModel.group.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val error by viewModel.error.collectAsState()
    var picking by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("О группе") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } }
        )
    }) { padding ->
        val g = group
        if (g == null) {
            Text("Группа не найдена", color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(padding).padding(16.dp))
            return@Scaffold
        }
        val names = GroupChatPresenter.senderNames(g, contacts) { it.displayName() }
        val contactByMember = g.contactMemberIds.entries.associate { (contactId, memberId) -> memberId to contacts.firstOrNull { it.localId == contactId } }

        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ContactAvatar(alias = g.name, photoUri = null, size = 56.dp)
                Spacer(Modifier.width(12.dp))
                Text(g.name, style = MaterialTheme.typography.titleLarge)
            }
            Spacer(Modifier.height(4.dp))
            Text("Создатель: " + (names[g.creatorMemberId] ?: "—"), style = MaterialTheme.typography.bodyMedium)
            Text("Создана: " + DateFormat.getDateInstance().format(Date(g.createdAtEpochMillis)), style = MaterialTheme.typography.bodyMedium)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Участники (${GroupChatPresenter.memberCount(g)})", style = MaterialTheme.typography.titleMedium)

            g.roster.forEach { r ->
                val me = r.memberId == g.selfMemberId
                val linked = contactByMember[r.memberId]
                val name = names[r.memberId] ?: r.name
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ContactAvatar(alias = name, photoUri = null, size = 36.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name + if (me) " (это вы)" else "")
                        if (!me) Text(
                            buildString {
                                append(if (linked != null || g.contactMemberIds.containsValue(r.memberId)) "связан" else "не связан")
                                if (!r.joined) append(" · ещё не принял приглашение")
                            },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    if (!me) {
                        if (g.contactMemberIds.containsValue(r.memberId)) TextButton(onClick = { viewModel.unbind(r.memberId) }) { Text("Отвязать") }
                        else TextButton(onClick = { picking = r.memberId }) { Text("Связать") }
                    }
                }
            }
            Text(
                "Сообщение отправляется каждому связанному участнику напрямую, создатель для доставки не нужен. Если участник не связан, сообщение дойдёт через " +
                    "общего участника. Связать участника с вашим контактом можно здесь; если контакт сам напишет в группу первым, он свяжется автоматически.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { confirmLeave = true },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Покинуть группу") }
        }

        picking?.let { memberId ->
            val free = contacts.filter { !it.isSelf && it.localId !in g.contactMemberIds.keys }
            AlertDialog(
                onDismissRequest = { picking = null },
                title = { Text("Кто это среди ваших контактов?") },
                text = {
                    if (free.isEmpty()) Text("Свободных контактов нет.")
                    else Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("Выбирайте только того, кто состоит в этой группе: ему будут уходить пакеты группы.", style = MaterialTheme.typography.bodySmall)
                        free.forEach { c -> TextButton(onClick = { viewModel.bind(memberId, c.localId); picking = null }) { Text(c.displayName()) } }
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { picking = null }) { Text("Отмена") } }
            )
        }
        if (confirmLeave) AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Покинуть группу?") },
            text = { Text("Группа и её ключ будут удалены только с этого устройства, остальные участники ничего не узнают. У них группа продолжит работать.") },
            confirmButton = { TextButton(onClick = { confirmLeave = false; viewModel.leave(onLeft) }) { Text("Покинуть", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Отмена") } }
        )
    }
}
