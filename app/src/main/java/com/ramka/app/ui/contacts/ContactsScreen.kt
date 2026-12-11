package com.ramka.app.ui.contacts

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Group
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import android.content.ActivityNotFoundException
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.ramka.app.connection.ConnectionLogo
import com.ramka.app.connection.ConnectionStatusHelpButton
import com.ramka.app.connection.ConnectionIndicatorViewModel
import com.ramka.app.connection.resolveConnectionState
import com.ramka.app.panic.PanicViewModel
import com.ramka.app.panic.findActivity
import com.ramka.app.panic.panicLogoTrigger
import com.ramka.app.ui.chat.ChannelBadge
import com.ramka.app.ui.theme.RamkaAccent
import com.ramka.domain.model.Contact
import com.ramka.domain.model.TransportChannel

private enum class NotificationPermissionUiState { NONE, DENIED, PERMANENTLY_DENIED }

// Золото Морровинда: тёплый, насыщенный оттенок, отлично читаемый на тёмном фоне
private val MorrowindGold = Color(0xFFD4AF37)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    onOpenChat: (String) -> Unit,
    onAddContact: () -> Unit,
    onCreateGroup: () -> Unit = {},
    onOpenGroup: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    viewModel: ContactsViewModel = hiltViewModel(),
    panicViewModel: PanicViewModel = hiltViewModel(),
    connectionViewModel: ConnectionIndicatorViewModel = hiltViewModel(),
    groupListViewModel: com.ramka.app.ui.groups.GroupListViewModel = hiltViewModel()
) {
    val groups by groupListViewModel.groups.collectAsState()
    val invites by groupListViewModel.invites.collectAsState()
    val groupError by groupListViewModel.error.collectAsState()
    val groupChannels by groupListViewModel.channels.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val activeChannels by viewModel.activeChannels.collectAsState()
    val chatEntries = remember(contacts, groups) { com.ramka.app.ui.groups.GroupChatPresenter.mergeChats(contacts, groups) { it.displayName() } }

    var showAddSheet by rememberSaveable { mutableStateOf(false) }
    var menuContactId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameContactId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteContactId by rememberSaveable { mutableStateOf<String?>(null) }
    var photoTargetId by rememberSaveable { mutableStateOf<String?>(null) }
    val haptic = LocalHapticFeedback.current
    val snackbarHostState = remember { SnackbarHostState() }
    val photoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        val target = photoTargetId
        photoTargetId = null
        if (uri != null && target != null) viewModel.updatePhoto(target, uri)
    }
    LaunchedEffect(Unit) {
        viewModel.events.collect { snackbarHostState.showSnackbar(it) }
    }
    
    val isLanPeerDiscovered by viewModel.isLanPeerDiscovered.collectAsState()
    
    val link by connectionViewModel.link.collectAsState()
    
    val connection = resolveConnectionState(
        network = link.network,
        peersDiscoveredInLan = isLanPeerDiscovered,
        loraReady = link.loraReady
    )
    
    val context = LocalContext.current
    var notificationPermissionState by remember { mutableStateOf(NotificationPermissionUiState.NONE) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            notificationPermissionState = NotificationPermissionUiState.NONE
        } else {
            val activity = context as? Activity
            val canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) ?: true
            notificationPermissionState = if (canAskAgain) {
                NotificationPermissionUiState.DENIED
            } else {
                NotificationPermissionUiState.PERMANENTLY_DENIED
            }
        }
    }

    fun requestNotificationPermission() {
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !viewModel.hasAskedNotificationPermissionBefore &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.markNotificationPermissionAsked()
            requestNotificationPermission()
        }
    }

    if (showAddSheet) {
        AddSheet(
            onDismiss = { showAddSheet = false },
            onAddContact = { showAddSheet = false; onAddContact() },
            onCreateGroup = { showAddSheet = false; onCreateGroup() }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ConnectionLogo(
                            state = connection,
                            modifier = Modifier
                                .panicLogoTrigger { panicViewModel.panic(context.findActivity()) }
                                .padding(8.dp)
                                .size(24.dp)
                        )
                        Text(
                            text = "Privet",
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClickLabel = "Настройки", onClick = onOpenSettings)
                                .padding(start = 2.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)
                        )
                    }
                },
                actions = { ConnectionStatusHelpButton() }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddSheet = true }, containerColor = RamkaAccent) {
                Icon(Icons.Filled.Add, contentDescription = "Добавить")
            }
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            when (notificationPermissionState) {
                NotificationPermissionUiState.DENIED -> NotificationPermissionBanner(
                    message = "Без разрешения на уведомления вы не узнаете о новых сообщениях, пока не откроете приложение.",
                    actionLabel = "Повторить",
                    onAction = { requestNotificationPermission() }
                )
                NotificationPermissionUiState.PERMANENTLY_DENIED -> NotificationPermissionBanner(
                    message = "Уведомления отключены в настройках. Включите их вручную, чтобы не пропускать сообщения.",
                    actionLabel = "Открыть настройки",
                    onAction = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        )
                        context.startActivity(intent)
                    }
                )
                NotificationPermissionUiState.NONE -> Unit
            }

            if (contacts.isEmpty() && groups.isEmpty()) {
                EmptyContactsState(Modifier.weight(1f))
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // Приглашения в группы (L8): принять — группа и ключ сохраняются, создателю уходит подтверждение.
                    items(invites, key = { "invite_" + it.groupId }) { invite ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("Приглашение в группу «${invite.groupName}»", style = MaterialTheme.typography.titleSmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { groupListViewModel.accept(invite.groupId) }) { Text("Принять") }
                                OutlinedButton(onClick = { groupListViewModel.decline(invite.groupId) }) { Text("Отклонить") }
                            }
                        }
                    }
                    groupError?.let { err -> item(key = "group_error") { Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp)) } }
                    // Группы и личные чаты — в одном списке и по одному правилу порядка (Избранное, затем с непрочитанными, затем по алфавиту).
                    items(chatEntries, key = { it.key }) { entry ->
                        when (entry) {
                            is com.ramka.app.ui.groups.GroupChatPresenter.ChatEntry.Personal -> {
                                val contact = entry.contact
                                ContactRow(
                                    contact = contact,
                                    channel = activeChannels[contact.localId],
                                    onClick = { onOpenChat(contact.localId) },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        menuContactId = contact.localId
                                    }
                                )
                            }
                            is com.ramka.app.ui.groups.GroupChatPresenter.ChatEntry.Chat -> GroupChatRow(
                                group = entry.group,
                                channel = groupChannels[entry.group.groupId],
                                onClick = { onOpenGroup(entry.group.groupId) }
                            )
                        }
                    }
                    if (contacts.none { !it.isSelf }) {
                        item(key = "no_contacts_hint") { NoContactsHint() }
                    }
                }
            }
        }
    }

    val menuContact = menuContactId?.let { id -> contacts.firstOrNull { it.localId == id } }
    if (menuContact != null) {
        ContactActionsSheet(
            contact = menuContact,
            onDismiss = { menuContactId = null },
            onRename = {
                menuContactId = null
                renameContactId = menuContact.localId
            },
            onPickPhoto = {
                menuContactId = null
                photoTargetId = menuContact.localId
                try {
                    photoLauncher.launch("image/*")
                } catch (e: ActivityNotFoundException) {
                    photoTargetId = null
                    viewModel.onPhotoPickerUnavailable()
                }
            },
            onDelete = {
                menuContactId = null
                deleteContactId = menuContact.localId
            }
        )
    }

    val renameContact = renameContactId?.let { id -> contacts.firstOrNull { it.localId == id } }
    if (renameContact != null) {
        RenameContactDialog(
            contact = renameContact,
            onDismiss = { renameContactId = null },
            onConfirm = { name ->
                renameContactId = null
                viewModel.updateAlias(renameContact.localId, name)
            }
        )
    }

    val deleteContact = deleteContactId?.let { id -> contacts.firstOrNull { it.localId == id } }
    if (deleteContact != null) {
        DeleteContactDialog(
            contact = deleteContact,
            onDismiss = { deleteContactId = null },
            onConfirm = {
                deleteContactId = null
                viewModel.deleteContact(deleteContact.localId)
            }
        )
    }
}

@Composable
private fun NotificationPermissionBanner(message: String, actionLabel: String, onAction: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onAction) { Text(actionLabel) }
    }
}

@Composable
private fun NoContactsHint() {
    Text(
        "Добавьте первый контакт: нажмите «+» и отсканируйте QR-код.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.secondary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp)
    )
}

@Composable
private fun EmptyContactsState(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            "Пока нет контактов.\nДобавьте первый через QR-код.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContactRow(contact: Contact, channel: TransportChannel?, onClick: () -> Unit, onLongClick: () -> Unit) {
    val hasUnread = contact.unreadCount > 0
    val isFavorite = contact.isSelf // "Избранное" в Ramka
    
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "Действия с контактом"
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ContactAvatar(alias = contact.displayName(), photoUri = contact.photoUri, isSelf = isFavorite)
        Spacer(Modifier.width(12.dp))
        Text(
            contact.displayName(),
            style = MaterialTheme.typography.bodyLarge.copy(
                // Делаем жирным, если есть непрочитанные ИЛИ если это Избранное
                fontWeight = if (hasUnread || isFavorite) FontWeight.Bold else FontWeight.Normal
            ),
            // ИЗМЕНЕНИЕ ЗДЕСЬ: Золотой цвет для Избранного
            color = when {
                isFavorite -> MorrowindGold
                hasUnread -> RamkaAccent
                else -> MaterialTheme.colorScheme.onBackground
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        
        if (channel != null) {
            Spacer(Modifier.width(8.dp))
            ChannelBadge(channel, size = 16.dp)
        }
        if (hasUnread) {
            Spacer(Modifier.width(8.dp))
            UnreadBadge(count = contact.unreadCount)
        }
    }
}

/**
 * Строка группы в общем списке — тот же вид, что у личного чата ([ContactRow]): аватар с первой буквой названия, название (жирное и акцентное при непрочитанных),
 * значок канала, бейдж непрочитанных. Долгого нажатия у групп нет (меню действий с контактом к ним не относится).
 */
@Composable
private fun GroupChatRow(group: com.ramka.domain.model.Group, channel: TransportChannel?, onClick: () -> Unit) {
    val hasUnread = group.unreadCount > 0
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ContactAvatar(alias = group.name, photoUri = null, isSelf = false)
        Spacer(Modifier.width(12.dp))
        Text(
            group.name,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (hasUnread) FontWeight.Bold else FontWeight.Normal),
            color = if (hasUnread) RamkaAccent else MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (channel != null) {
            Spacer(Modifier.width(8.dp))
            ChannelBadge(channel, size = 16.dp)
        }
        if (hasUnread) {
            Spacer(Modifier.width(8.dp))
            UnreadBadge(count = group.unreadCount)
        }
    }
}

@Composable
private fun UnreadBadge(count: Int) {
    Box(
        modifier = Modifier
            .background(RamkaAccent, CircleShape)
            .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (count > 99) "99+" else count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = Color.Black,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/** Меню FAB «+»: добавить контакт по QR или создать группу. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(onDismiss: () -> Unit, onAddContact: () -> Unit, onCreateGroup: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            ContactActionRow(Icons.Filled.QrCode, "Добавить контакт (QR)", onAddContact)
            ContactActionRow(Icons.Filled.Group, "Создать группу", onCreateGroup)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContactActionsSheet(
    contact: Contact,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onPickPhoto: () -> Unit,
    onDelete: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ContactAvatar(alias = contact.displayName(), photoUri = contact.photoUri, size = 40.dp, isSelf = contact.isSelf)
                Spacer(Modifier.width(12.dp))
                Text(
                    contact.displayName(),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            ContactActionRow(Icons.Filled.Edit, "Изменить имя", onRename)
            if (!contact.isSelf) {
                ContactActionRow(
                    Icons.Filled.Image,
                    if (contact.photoUri == null) "Добавить фото" else "Изменить фото",
                    onPickPhoto
                )
                ContactActionRow(Icons.Filled.Delete, "Удалить контакт", onDelete, destructive = true)
            }
        }
    }
}

@Composable
private fun ContactActionRow(icon: ImageVector, label: String, onClick: () -> Unit, destructive: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint
        )
    }
}

@Composable
private fun RenameContactDialog(contact: Contact, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by rememberSaveable(contact.localId) { mutableStateOf(contact.alias) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Изменить имя") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(ContactsViewModel.MAX_ALIAS_LENGTH) },
                singleLine = true,
                label = { Text("Имя контакта") }
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }, enabled = text.trim().isNotEmpty()) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
private fun DeleteContactDialog(contact: Contact, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Удалить контакт") },
        text = { Text("Удалить контакт ${contact.displayName()}? Все сообщения будут удалены.") },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}
