package com.ramka.app.ui.groups

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ramka.app.ui.contacts.displayName
import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.GroupWire
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.MessageStatus
import java.text.DateFormat
import java.util.Date

/** Экран «Создать группу»: название и участники из контактов (минимум 2, всего до 20 с вами). Приглашения уходят существующим транспортом. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupCreateScreen(onBack: () -> Unit, onCreated: (String) -> Unit, viewModel: GroupCreateViewModel = hiltViewModel()) {
    val contacts by viewModel.contacts.collectAsState()
    val error by viewModel.error.collectAsState()
    var name by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(setOf<String>()) }
    val enough = selected.size >= GroupWire.MIN_OTHER_MEMBERS
    val tooMany = selected.size + 1 > GroupWire.MAX_MEMBERS

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Создать группу") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } }
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = name, onValueChange = { name = it.take(MAX_NAME) }, singleLine = true,
                label = { Text("Название") }, modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Text("Участники (${selected.size}, нужно минимум ${GroupWire.MIN_OTHER_MEMBERS})", style = MaterialTheme.typography.titleMedium)
            if (contacts.isEmpty()) {
                Text("Сначала добавьте контакты.", color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(top = 8.dp))
            }
            LazyColumn(Modifier.weight(1f)) {
                items(contacts, key = { it.localId }) { c ->
                    val checked = c.localId in selected
                    Row(
                        Modifier.fillMaxWidth().clickable { selected = if (checked) selected - c.localId else selected + c.localId }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text(c.displayName())
                    }
                }
            }
            if (tooMany) Text("В группе не больше ${GroupWire.MAX_MEMBERS} участников вместе с вами.", color = MaterialTheme.colorScheme.error)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = { viewModel.create(name, selected, onCreated) },
                enabled = name.isNotBlank() && enough && !tooMany,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
            ) { Text("Создать и пригласить") }
        }
    }
}

/**
 * Чат группы: как обычный чат, но с именами отправителей. Статусы: ⏳ в очереди, ✓ ушло, ✓✓ доставлено, ✗ ошибка (тап — повторить).
 * Для сообщений участника «доставлено» значит «дошло до создателя группы» (он пересылает остальным).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupScreen(onBack: () -> Unit, viewModel: GroupViewModel = hiltViewModel()) {
    val group by viewModel.group.collectAsState()
    val messages by viewModel.messages.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val error by viewModel.error.collectAsState()
    val g = group
    var input by rememberSaveable { mutableStateOf("") }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) { if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(g?.name ?: "Группа") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
            actions = { if (g != null) IconButton(onClick = { showInfo = true }) { Icon(Icons.Filled.Info, "О группе") } }
        )
    }) { padding ->
        if (g == null) {
            Text("Группа не найдена", color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(padding).padding(16.dp))
        } else {
            val names = memberNames(g, contacts)
            Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (messages.isEmpty()) item { Text("Сообщений пока нет. История до вступления не передаётся.", color = MaterialTheme.colorScheme.secondary) }
                    items(messages, key = { it.id }) { m -> GroupBubble(m, names[m.senderMemberId] ?: "Участник", onRetry = { viewModel.retry(m.id) }) }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp)) }
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input, onValueChange = { input = it; viewModel.clearError() }, modifier = Modifier.weight(1f),
                        placeholder = { Text("Сообщение") }, maxLines = 4
                    )
                    IconButton(onClick = { viewModel.send(input) { input = "" } }, enabled = input.isNotBlank()) { Icon(Icons.AutoMirrored.Filled.Send, "Отправить") }
                }
            }
            if (showInfo) GroupInfoDialog(
                g, names, contacts, onDismiss = { showInfo = false }, onLeave = { showInfo = false; confirmLeave = true },
                onBind = viewModel::bind, onUnbind = viewModel::unbind
            )
            if (confirmLeave) AlertDialog(
                onDismissRequest = { confirmLeave = false },
                title = { Text("Покинуть группу?") },
                text = {
                    Text("Группа и её ключ будут удалены только с этого устройства, остальные участники ничего не узнают. У них группа продолжит работать.")
                },
                confirmButton = { TextButton(onClick = { viewModel.leave(onBack) }) { Text("Покинуть") } },
                dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Отмена") } }
            )
        }
    }
}

@Composable
private fun GroupBubble(m: GroupMessage, sender: String, onRetry: () -> Unit) {
    val mine = m.outgoing
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                if (!mine) Text(sender, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(m.text)
                if (mine) {
                    Text(
                        statusGlyph(m.status), style = MaterialTheme.typography.labelSmall, color = if (m.status == MessageStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.align(Alignment.End).then(if (m.status == MessageStatus.FAILED) Modifier.clickable(onClick = onRetry) else Modifier)
                    )
                }
            }
        }
    }
}

private fun statusGlyph(s: MessageStatus) = when (s) {
    MessageStatus.SENDING -> "⏳"
    MessageStatus.SENT -> "✓"
    MessageStatus.DELIVERED, MessageStatus.READ -> "✓✓"
    MessageStatus.FAILED -> "✗ нажмите, чтобы повторить"
}

/** Имена участников для показа: «Вы» — это устройство, создателя участники знают по своему контакту, остальных — по имени из приглашения. */
private fun memberNames(g: Group, contacts: List<Contact>): Map<String, String> {
    val creator = g.creatorContactId?.let { id -> contacts.firstOrNull { it.localId == id }?.displayName() }
    return g.roster.associate { r ->
        r.memberId to when {
            r.memberId == g.selfMemberId -> "Вы"
            r.memberId == g.creatorMemberId && !g.isCreator -> creator ?: "Создатель"
            else -> r.name
        }
    }
}

@Composable
private fun GroupInfoDialog(
    g: Group, names: Map<String, String>, contacts: List<Contact>,
    onDismiss: () -> Unit, onLeave: () -> Unit, onBind: (memberId: String, contactId: String) -> Unit, onUnbind: (memberId: String) -> Unit
) {
    var picking by remember { mutableStateOf<String?>(null) }
    val byId = contacts.associateBy { it.localId }
    val contactOf = g.contactMemberIds.entries.associate { it.value to byId[it.key] } // memberId -> контакт
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(g.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Создана: " + DateFormat.getDateInstance().format(Date(g.createdAtEpochMillis)), style = MaterialTheme.typography.bodyMedium)
                Text("Создатель: " + (names[g.creatorMemberId] ?: "—"), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Text("Участники (${g.roster.size})", style = MaterialTheme.typography.titleSmall)
                g.roster.forEach { r ->
                    val me = r.memberId == g.selfMemberId
                    val linked = contactOf[r.memberId]
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text((names[r.memberId] ?: r.name) + if (r.joined) "" else " — ещё не принял приглашение", style = MaterialTheme.typography.bodyMedium)
                            if (!me) Text(
                                if (linked != null) "напрямую: ${linked.displayName()}" else "не связан — сообщения дойдут через других участников",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        if (!me) {
                            if (linked != null) TextButton(onClick = { onUnbind(r.memberId) }) { Text("Отвязать") }
                            else TextButton(onClick = { picking = r.memberId }) { Text("Связать") }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Каждое сообщение отправляется каждому связанному участнику напрямую, создатель для доставки не нужен. Связать участника с вашим контактом " +
                        "можно здесь; если контакт сам напишет в группу первым, он свяжется автоматически. Ключ группы хранится только на устройствах.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary
                )
            }
        },
        confirmButton = { TextButton(onClick = onLeave) { Text("Покинуть группу", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
    )
    picking?.let { memberId ->
        val free = contacts.filter { !it.isSelf && it.localId !in g.contactMemberIds.keys }
        AlertDialog(
            onDismissRequest = { picking = null },
            title = { Text("Кто это среди ваших контактов?") },
            text = {
                if (free.isEmpty()) Text("Свободных контактов нет.")
                else Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Выбирайте только того, кто состоит в этой группе: ему будут уходить пакеты группы.", style = MaterialTheme.typography.bodySmall)
                    free.forEach { c -> TextButton(onClick = { onBind(memberId, c.localId); picking = null }) { Text(c.displayName()) } }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { picking = null }) { Text("Отмена") } }
        )
    }
}

private const val MAX_NAME = 48
