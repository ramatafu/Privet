package com.ramka.app.ui.groups

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.ramka.app.ui.contacts.displayName

/** Экран «Создать группу»: имя и участники из контактов. Пока сохраняет группу-заглушку (без ключа и транспорта — этап L8). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupCreateScreen(onBack: () -> Unit, onCreated: (String) -> Unit, viewModel: GroupCreateViewModel = hiltViewModel()) {
    val contacts by viewModel.contacts.collectAsState()
    var name by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(setOf<String>()) }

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
            Text("Участники (${selected.size})", style = MaterialTheme.typography.titleMedium)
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
            Button(
                onClick = { viewModel.create(name, selected, onCreated) },
                enabled = name.isNotBlank(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
            ) { Text("Создать") }
        }
    }
}

/** Экран группы: список участников и заглушка отправки. 1-на-1 чат не затрагивается. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupScreen(onBack: () -> Unit, viewModel: GroupViewModel = hiltViewModel()) {
    val group by viewModel.group.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val g = group

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(g?.name ?: "Группа") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
            actions = { IconButton(onClick = { viewModel.delete(onBack) }) { Icon(Icons.Filled.Delete, "Удалить группу") } }
        )
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (g == null) {
                Text("Группа не найдена", color = MaterialTheme.colorScheme.secondary)
            } else {
                Text("Участники (${g.members.size})", style = MaterialTheme.typography.titleMedium)
                val byId = contacts.associateBy { it.localId }
                LazyColumn(Modifier.weight(1f)) {
                    items(g.members, key = { it }) { id -> Text(byId[id]?.displayName() ?: "Неизвестный контакт", modifier = Modifier.padding(vertical = 6.dp)) }
                }
                Text(
                    "Групповая отправка будет на L8.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
    }
}

private const val MAX_NAME = 48
