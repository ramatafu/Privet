package com.ramka.app.ui.groups



import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ramka.app.ui.chat.ChannelBadge
import com.ramka.app.ui.chat.ChatScrollPolicy
import com.ramka.app.ui.chat.EncryptionInfoBanner
import com.ramka.app.ui.chat.FadeOutOnDelete
import com.ramka.app.ui.chat.LinkActionsSheet
import com.ramka.app.ui.chat.MessageAction
import com.ramka.app.ui.chat.MessageBubble
import com.ramka.app.ui.chat.MessageContextMenuState
import com.ramka.app.ui.chat.MessageInputBar
import com.ramka.app.ui.chat.NEAR_BOTTOM_DP
import com.ramka.app.ui.contacts.ContactAvatar
import com.ramka.app.ui.contacts.displayName
import com.ramka.app.ui.theme.RamkaAccent
import com.ramka.domain.group.GroupWire
import com.ramka.domain.model.MessageDirection
import kotlinx.coroutines.launch

private const val MAX_NAME = 50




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
 * Чат группы — тот же экран, что личный чат, на тех же композаблах: шапка (аватар с первой буквой названия, название, значок канала), текст о шифровании
 * с добавочной строкой «Группа: N участников.», пузыри (свои справа без имени, чужие слева с именем и кружком-аватаром), статусы ⏳ ✓ ✓✓ ✗, меню по долгому
 * нажатию, ссылки с «Открыть / Копировать», поле ввода «Сообщение» со скрепкой, микрофоном и стрелкой, автопрокрутка с «Новое сообщение ↓».
 * Различия только по смыслу: скрепка неактивна, а голосовые в группах недоступны (текст), справа в шапке кнопка «i» — экран «О группе».
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupScreen(onBack: () -> Unit, onOpenInfo: (String) -> Unit, viewModel: GroupChatViewModel = hiltViewModel()) {
    val group by viewModel.group.collectAsState()
    val rows by viewModel.rows.collectAsState()
    val activeChannel by viewModel.activeChannel.collectAsState()
    val context = LocalContext.current
    val messages = remember(rows) { rows.map { it.message } }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = { text ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }
    LaunchedEffect(viewModel) { viewModel.events.collect { showMessage(it) } }

    // Умная автопрокрутка — та же логика и те же пороги, что в личном чате (reverseLayout: индекс 0 — самое новое, оно же «низ»).
    val listState = rememberLazyListState()
    val nearBottomPx = with(LocalDensity.current) { NEAR_BOTTOM_DP.dp.roundToPx() }
    var stickToBottom by remember { mutableStateOf(true) }
    var hasInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(listState, nearBottomPx) {
        var previousCount = -1
        snapshotFlow { Triple(listState.layoutInfo.totalItemsCount, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
            .collect { (count, index, offset) ->
                if (count == previousCount) stickToBottom = index == 0 && offset < nearBottomPx
                previousCount = count
            }
    }
    var hasNewBelow by remember { mutableStateOf(false) }
    var knownMessageCount by remember { mutableStateOf(0) }
    LaunchedEffect(stickToBottom) { if (stickToBottom) hasNewBelow = false }
    val newest = messages.lastOrNull()
    LaunchedEffect(newest?.localId, messages.size) {
        if (!hasInitialScroll) {
            if (newest != null) { listState.scrollToItem(0); hasInitialScroll = true }
        } else {
            val grew = messages.size > knownMessageCount
            if (newest != null && grew) {
                when (ChatScrollPolicy.onNewMessage(newest.direction == MessageDirection.OUTGOING, stickToBottom)) {
                    ChatScrollPolicy.Action.SCROLL_TO_BOTTOM -> listState.scrollToItem(0)
                    ChatScrollPolicy.Action.SHOW_NEW_MESSAGE_INDICATOR -> hasNewBelow = true
                }
            }
        }
        knownMessageCount = messages.size
    }

    var menuState by remember { mutableStateOf<MessageContextMenuState?>(null) }
    var linkTarget by remember { mutableStateOf<String?>(null) }
    var fadingOut by remember { mutableStateOf(setOf<String>()) }
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(messages) { menuState?.let { s -> if (messages.none { it.localId == s.message.localId }) menuState = null } }

    // «Чат открыт» → непрочитанные обнуляются и уведомления для этой группы не показываются.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onChatShown()
                Lifecycle.Event.ON_STOP -> viewModel.onChatHidden()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); viewModel.onChatHidden() }
    }

    val header = group?.let { GroupChatPresenter.header(it) }
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        header?.let {
                            ContactAvatar(alias = it.title, photoUri = null, size = 36.dp)
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(text = header?.title ?: "…", maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
                        activeChannel?.let { channel ->
                            Spacer(Modifier.width(8.dp))
                            ChannelBadge(channel)
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") } },
                actions = {
                    if (group != null) IconButton(onClick = { group?.let { onOpenInfo(it.groupId) } }) { Icon(Icons.Filled.Info, contentDescription = "О группе") }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).imePadding()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    reverseLayout = true
                ) {
                    items(rows.asReversed(), key = { it.message.localId }) { row ->
                        val message = row.message
                        FadeOutOnDelete(
                            removing = message.localId in fadingOut,
                            onFaded = {
                                fadingOut = fadingOut - message.localId
                                viewModel.deleteMessageLocally(message.localId)
                                Toast.makeText(context, "Сообщение удалено", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            GroupMessageRow(row) {
                                MessageBubble(
                                    message = message,
                                    onRetryFile = {}, // файлов в группах нет
                                    onRetryMessage = viewModel::retryMessage,
                                    offlineSignalSent = false,
                                    isVoicePlaying = false,
                                    onToggleVoice = { _, _ -> },
                                    onOpenFile = {},
                                    menuState = menuState?.takeIf { it.message.localId == message.localId },
                                    onLongClick = { m, position ->
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        menuState = MessageContextMenuState(m, position)
                                    },
                                    onLinkTap = { url -> if (menuState == null) linkTarget = url },
                                    onDismissMenu = { menuState = null },
                                    onMenuAction = { action ->
                                        val target = message
                                        menuState = null
                                        when (action) {
                                            MessageAction.Copy -> viewModel.copyMessage(target)
                                            MessageAction.Delete -> fadingOut = fadingOut + target.localId
                                            MessageAction.Forward, MessageAction.Info -> Unit
                                        }
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    // Баннер без ключа и ПОСЛЕ сообщений — по тем же причинам, что в личном чате (см. ChatScreen).
                    item(contentType = "encryption_banner") {
                        EncryptionInfoBanner(extraLine = group?.let { GroupChatPresenter.bannerExtraLine(it) })
                    }
                }
                if (hasNewBelow) {
                    Surface(
                        onClick = { scope.launch { listState.animateScrollToItem(0) } },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                        shape = RoundedCornerShape(50),
                        color = RamkaAccent,
                        shadowElevation = 4.dp
                    ) {
                        Text(
                            text = "Новое сообщение ↓",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
            SnackbarHost(snackbarHostState)
            // Поле ввода — то же, что в личном чате. Скрепка неактивна (ATTACHMENTS_ENABLED = false внутри), микрофон на месте, но голосовых в группах нет.
            MessageInputBar(
                text = viewModel.draftText,
                onTextChange = viewModel::onDraftChanged,
                onSend = viewModel::sendDraft,
                onAttach = {},
                recording = false,
                recordSeconds = 0,
                willCancel = false,
                hasMicPermission = { false },
                onRequestMicPermission = { showMessage(VOICE_UNAVAILABLE) },
                onMicTap = { showMessage(VOICE_UNAVAILABLE) },
                onRecordStart = {},
                onRecordDragStateChange = {},
                onRecordEnd = {},
                onRecordCancelTap = {}
            )
        }
    }

    linkTarget?.let { url ->
        LinkActionsSheet(
            url = url,
            onOpen = {
                linkTarget = null
                try {
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (e: android.content.ActivityNotFoundException) {
                    showMessage("Нет приложения для открытия ссылки")
                }
            },
            onCopy = { linkTarget = null; viewModel.copyText(url) },
            onDismiss = { linkTarget = null }
        )
    }
}

private const val VOICE_UNAVAILABLE = "Голосовые сообщения в группах пока недоступны"

/**
 * Строка ленты группы. Свои сообщения рисуются ровно как в личном чате (справа, без имени). Чужие — слева: маленький кружок-аватар отправителя
 * (первая буква имени) и имя над пузырём мелким шрифтом акцентным цветом.
 */
@Composable
private fun GroupMessageRow(row: GroupChatPresenter.BubbleRow, bubble: @Composable () -> Unit) {
    val name = row.senderName
    if (name == null) {
        bubble()
        return
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        ContactAvatar(alias = row.senderAvatarName.orEmpty(), photoUri = null, size = 28.dp)
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.labelSmall,
                color = RamkaAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
            )
            bubble()
        }
    }
}
