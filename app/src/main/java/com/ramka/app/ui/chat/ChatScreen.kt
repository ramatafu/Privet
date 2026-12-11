package com.ramka.app.ui.chat

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ramka.app.ui.contacts.ContactAvatar
import com.ramka.app.ui.contacts.displayName
import com.ramka.app.ui.theme.RamkaAccent
import com.ramka.app.ui.theme.RamkaBubbleOutgoing
import com.ramka.domain.model.ContactConstants
import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.MessageDirection
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.asVoice
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

// Золото Морровинда: для заголовка чата с "Избранным"
private val MorrowindGold = Color(0xFFD4AF37)

// 1. Класс запроса на открытие файла
data class OpenFileRequest(val uri: Uri, val mimeType: String?, val fileName: String?)

private const val OPEN_TAG = "ChatOpenFile"

/** «Внизу» для умной автопрокрутки: первый элемент виден и сдвинут не более чем на столько dp. */
internal const val NEAR_BOTTOM_DP = 100

// 2. Умное определение MIME-типа
private fun resolveMimeType(context: Context, req: OpenFileRequest): String {
    req.mimeType?.lowercase()?.trim()
        ?.takeIf { it.isNotEmpty() && it != "*/*" && it != "application/octet-stream" }
        ?.let { return it }
    
    val ext = (req.fileName ?: req.uri.lastPathSegment).orEmpty()
        .substringAfterLast('.', "").lowercase()
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    
    context.contentResolver.getType(req.uri)
        ?.takeIf { it != "application/octet-stream" }
        ?.let { return it }
    
    return "application/octet-stream"
}

// 3. Функция открытия с поддержкой FileProvider и явной выдачей прав
private fun openFileExternally(context: Context, req: OpenFileRequest): String? {
    val mime = resolveMimeType(context, req)
    
    // Конвертация file:// в content:// через FileProvider
    val safeUri = if (req.uri.scheme == "file") {
        val file = File(req.uri.path ?: return "Неверный путь к файлу")
        if (!file.exists() || !file.isFile) {
            return "Файл не найден на устройстве"
        }
        try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
        } catch (e: IllegalArgumentException) {
            Log.e(OPEN_TAG, "FileProvider не настроен для этого пути: ${req.uri}", e)
            return "Ошибка конфигурации FileProvider"
        }
    } else {
        req.uri // Уже content:// или другой поддерживаемый тип
    }

    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(safeUri, mime)
        flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
        clipData = ClipData.newRawUri("", safeUri)
    }

    // Явная выдача прав всем целевым приложениям
    val resInfoList = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    for (resolveInfo in resInfoList) {
        val packageName = resolveInfo.activityInfo.packageName
        context.grantUriPermission(packageName, safeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    val size = runCatching {
        context.contentResolver.openAssetFileDescriptor(safeUri, "r")?.use { it.length }
    }.getOrNull()
    
    Log.d(OPEN_TAG, "uri=$safeUri mime=$mime size=$size target_apps_count=${resInfoList.size}")

    return try {
        context.startActivity(intent)
        Log.d(OPEN_TAG, "startActivity вызван успешно")
        null
    } catch (e: ActivityNotFoundException) {
        Log.e(OPEN_TAG, "Нет приложения для $mime", e)
        "Нет приложения для открытия файлов типа $mime"
    } catch (e: SecurityException) {
        Log.e(OPEN_TAG, "SecurityException при открытии $safeUri", e)
        "Нет доступа к файлу: ${e.message}"
    } catch (e: Exception) {
        Log.e(OPEN_TAG, "Не удалось открыть $safeUri", e)
        "Не удалось открыть файл: ${e.message}"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    contactId: String,
    onBack: () -> Unit,
    viewModel: ChatViewModel = hiltViewModel()
) {
    val contact by viewModel.contact.collectAsState()
    val isSelfChat = contactId == ContactConstants.SELF_CONTACT_ID
    val messages by viewModel.messages.collectAsState()
    val notifiedFiles by viewModel.notifiedFiles.collectAsState()
    val context = LocalContext.current

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) viewModel.onFilePicked(uri)
    }

    // Умная автопрокрутка. reverseLayout = true: индекс 0 — самое новое сообщение, оно же «низ» чата.
    val listState = rememberLazyListState()
    val nearBottomPx = with(LocalDensity.current) { NEAR_BOTTOM_DP.dp.roundToPx() }
    var stickToBottom by remember { mutableStateOf(true) }
    var hasInitialScroll by remember { mutableStateOf(false) }

    // «Пользователь внизу» обновляем только по реальному скроллу. Эмиссии, в которых изменилось число
    // элементов, пропускаем: при вставке нового сообщения список сам сдвигает firstVisibleItemIndex на 1
    // (сохраняя позицию по ключу), и без этого пропуска «внизу» ложно превращалось бы в «выше».
    LaunchedEffect(listState, nearBottomPx) {
        var previousCount = -1
        snapshotFlow {
            Triple(
                listState.layoutInfo.totalItemsCount,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset
            )
        }.collect { (count, index, offset) ->
            if (count == previousCount) stickToBottom = index == 0 && offset < nearBottomPx
            previousCount = count
        }
    }

    // «Новое сообщение ↓»: показывается, если пришло входящее, пока пользователь читает историю выше; уходит, когда он снова внизу.
    var hasNewBelow by remember { mutableStateOf(false) }
    var knownMessageCount by remember { mutableStateOf(0) }
    LaunchedEffect(stickToBottom) { if (stickToBottom) hasNewBelow = false }

    val newest = messages.lastOrNull()
    // Ключ включает размер списка: удаление не последнего сообщения тоже должно обновить счётчик «известных» сообщений.
    LaunchedEffect(newest?.localId, messages.size) {
        if (!hasInitialScroll) {
            // Первоначальная загрузка: баннер без ключа не якорит позицию, поэтому список после
            // вставки сообщений уже стоит на индексе 0 (самое новое внизу). Страховочный скролл
            // без задержек: если позиция вдруг не нулевая — выравниваем мгновенно, без мигания.
            if (newest != null) {
                listState.scrollToItem(0)
                hasInitialScroll = true
            }
        } else {
            // Новые сообщения. Появление нового — это рост списка: удаление последнего сообщения «новым» не считаем.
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

    // Контекстное меню сообщения (долгое нажатие) и диалоги второго уровня.
    var menuState by remember { mutableStateOf<MessageContextMenuState?>(null) }
    var linkTarget by remember { mutableStateOf<String?>(null) }
    // Сообщения, которые сейчас плавно гаснут перед удалением (L7: без диалога, только у себя).
    var fadingOut by remember { mutableStateOf(setOf<String>()) }
    val haptic = LocalHapticFeedback.current

    // Сообщение исчезло (например, собеседник удалил его у всех), пока меню открыто, — закрываем меню.
    LaunchedEffect(messages) {
        menuState?.let { s ->
            if (messages.none { it.localId == s.message.localId }) menuState = null
        }
    }

    val showMessage: (String) -> Unit = { text ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { text -> showMessage(text) }
    }

    // Голосовые сообщения: запись/воспроизведение живут во ViewModel, здесь только состояние и разрешение.
    val recording by viewModel.recording.collectAsState()
    val activeChannel by viewModel.activeChannel.collectAsState()
    val voicePlayback by viewModel.voicePlayback.collectAsState()
    var willCancelRecording by remember { mutableStateOf(false) }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        showMessage(
            if (granted) "Удерживайте кнопку микрофона, чтобы записать сообщение"
            else "Разрешите доступ к микрофону для записи голосовых сообщений"
        )
    }

    // LaunchedEffect, который обрабатывает запрос на открытие
    LaunchedEffect(viewModel) {
        viewModel.openFileRequest.collect { req ->
            Log.d(OPEN_TAG, "Получен запрос на открытие: ${req.uri}")
            openFileExternally(context, req)?.let { showMessage(it) }
        }
    }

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
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onChatHidden()
            viewModel.clearDecryptedFileCache()
        }
    }

    Scaffold(
        // Вертикальные отступы (статус-бар, навигация, клавиатура) раскладываем сами: верх — TopAppBar,
        // низ — Column ниже (imePadding один раз). По горизонтали (вырезы, ландшафт) Scaffold оставляем.
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        contact?.let {
                            ContactAvatar(alias = it.displayName(), photoUri = it.photoUri, size = 36.dp, isSelf = it.isSelf)
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(
                            text = contact?.displayName() ?: "…",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            // ИЗМЕНЕНИЕ ЗДЕСЬ: Золотой цвет для "Избранного"
                            color = if (isSelfChat) MorrowindGold else MaterialTheme.colorScheme.onSurface
                        )
                        // Значок активного канала: Wi-Fi.
                        activeChannel?.let { channel ->
                            Spacer(Modifier.width(8.dp))
                            ChannelBadge(channel)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                }
            )
        }
    ) { padding ->
        // Без bottomBar: поле ввода — обычный нижний элемент Column. imePadding() здесь единственный:
        // Column заканчивается ровно над клавиатурой, список (weight) занимает всё место между
        // TopAppBar и полем ввода, а поле прижато к клавиатуре без зазора.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
        ) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                reverseLayout = true
            ) {
                items(messages.asReversed(), key = { it.localId }) { message ->
                    FadeOutOnDelete(
                        removing = message.localId in fadingOut,
                        onFaded = {
                            fadingOut = fadingOut - message.localId
                            viewModel.deleteMessageLocally(message.localId)
                            Toast.makeText(context, "Сообщение удалено", Toast.LENGTH_SHORT).show()
                        }
                    ) {
                    MessageBubble(
                        message = message,
                        onRetryFile = viewModel::retryFile,
                        onRetryMessage = viewModel::retryMessage,
                        offlineSignalSent = message.localId in notifiedFiles,
                        isVoicePlaying = voicePlayback.playing && voicePlayback.messageId == message.localId,
                        onToggleVoice = viewModel::toggleVoice,
                        onOpenFile = { body ->
                            body.uri?.let { uri ->
                                viewModel.onFileClicked(uri, body.fileName, body.mimeType)
                            }
                        },
                        menuState = menuState?.takeIf { it.message.localId == message.localId },
                        onLongClick = { m, position ->
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            menuState = MessageContextMenuState(m, position)
                        },
                        // Пока открыто контекстное меню (долгое нажатие), тап по ссылке не обрабатываем.
                        onLinkTap = { url -> if (menuState == null) linkTarget = url },
                        onDismissMenu = { menuState = null },
                        onMenuAction = { action ->
                            val target = message
                            menuState = null
                            when (action) {
                                MessageAction.Copy -> viewModel.copyMessage(target)
                                MessageAction.Delete -> fadingOut = fadingOut + target.localId
                                // Пересылки и «информации» в меню нет (минимализм), см. menuActionsFor.
                                MessageAction.Forward, MessageAction.Info -> Unit
                            }
                        }
                    )
                    }
                    Spacer(Modifier.height(6.dp))
                }
                // reverseLayout: последний в коде = самый верхний на экране, поэтому подсказка о шифровании
                // идёт ПОСЛЕ сообщений. КЛЮЧА У БАННЕРА НЕТ НАМЕРЕННО: с ключом LazyListState якорил бы
                // первоначальную позицию по баннеру (единственному видимому элементу пустого списка) и после
                // загрузки сообщений показывал бы начало чата с последующим прыжком вниз. Без ключа позиция
                // держится по индексу 0 — самое новое сообщение внизу, прыжка нет.
                item(contentType = "encryption_banner") {
                    EncryptionInfoBanner()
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
            // Snackbar в потоке Column: показывается над полем ввода и не перекрывается клавиатурой.
            SnackbarHost(snackbarHostState)
            MessageInputBar(
                text = viewModel.draftText,
                onTextChange = viewModel::onDraftChanged,
                onSend = viewModel::sendDraft,
                onAttach = { filePickerLauncher.launch("*/*") },
                recording = recording.active,
                recordSeconds = recording.elapsedSeconds,
                willCancel = willCancelRecording,
                hasMicPermission = {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                },
                onRequestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onMicTap = { showMessage("Удерживайте кнопку микрофона, чтобы записать сообщение") },
                onRecordStart = {
                    willCancelRecording = false
                    viewModel.startRecording()
                },
                onRecordDragStateChange = { willCancelRecording = it },
                onRecordEnd = { cancelled ->
                    willCancelRecording = false
                    if (cancelled) viewModel.cancelRecording() else viewModel.stopRecording()
                },
                onRecordCancelTap = {
                    willCancelRecording = false
                    viewModel.cancelRecording()
                }
            )
        }
    }

    linkTarget?.let { url ->
        LinkActionsSheet(
            url = url,
            onOpen = {
                linkTarget = null
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: ActivityNotFoundException) {
                    showMessage("Нет приложения для открытия ссылки")
                }
            },
            onCopy = {
                linkTarget = null
                viewModel.copyText(url)
            },
            onDismiss = { linkTarget = null }
        )
    }
}

@Composable
internal fun MessageBubble(
    message: Message,
    onRetryFile: (String) -> Unit,
    onRetryMessage: (String) -> Unit,
    offlineSignalSent: Boolean,
    isVoicePlaying: Boolean,
    onToggleVoice: (Message, MessageBody.File) -> Unit,
    onOpenFile: (MessageBody.File) -> Unit,
    menuState: MessageContextMenuState?,
    onLongClick: (Message, Offset) -> Unit,
    onLinkTap: (String) -> Unit,
    onDismissMenu: () -> Unit,
    onMenuAction: (MessageAction) -> Unit
) {
    val isOutgoing = message.direction == MessageDirection.OUTGOING
    val bubbleColor = if (isOutgoing) RamkaBubbleOutgoing else RamkaAccent.copy(alpha = 0.18f)
    val alignment = if (isOutgoing) Alignment.CenterEnd else Alignment.CenterStart

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = alignment) {
        // Внешний Box — якорь для меню: координаты нажатия считаются от пузыря, а Popup ставится от него же.
        Box(modifier = Modifier.widthIn(max = 280.dp)) {
            Column(
                modifier = Modifier
                    .background(bubbleColor, RoundedCornerShape(14.dp))
                    .messageLongPress { offset -> onLongClick(message, offset) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                when (val body = message.body) {
                    is MessageBody.Text -> {
                        val annotated = remember(body.text) { linkifiedText(body.text) }
                        val textStyle = LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onBackground)
                        if (annotated.getStringAnnotations(URL_TAG, 0, annotated.length).isEmpty()) {
                            Text(text = body.text, color = MaterialTheme.colorScheme.onBackground)
                        } else {
                            // Ссылки подчёркнуты; тап — меню «Открыть / Копировать», сам по себе ничего не открывает.
                            ClickableText(text = annotated, style = textStyle) { offset ->
                                annotated.getStringAnnotations(URL_TAG, offset, offset).firstOrNull()?.let { onLinkTap(it.item) }
                            }
                        }
                    }
                    is MessageBody.File -> {
                        // Голосовое — тот же файл, но с плеером вместо имени и размера.
                        val voice = body.asVoice()
                        if (voice != null) {
                            VoiceBubble(
                                body = body,
                                voice = voice,
                                isOutgoing = isOutgoing,
                                status = message.status,
                                isPlaying = isVoicePlaying,
                                onPlayPause = { onToggleVoice(message, body) },
                                onRetry = { onRetryFile(message.localId) },
                                signalSent = offlineSignalSent
                            )
                        } else {
                            FileBubble(
                                body = body,
                                isOutgoing = isOutgoing,
                                status = message.status,
                                onRetry = { onRetryFile(message.localId) },
                                onOpen = { onOpenFile(body) },
                                signalSent = offlineSignalSent
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = formatLocalTime(message.localCreatedAtEpochMillis),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    // Заметки в «Избранном» никуда не доставляются — галочки статуса там не нужны.
                    if (isOutgoing && message.contactId != ContactConstants.SELF_CONTACT_ID) {
                        Spacer(Modifier.width(4.dp))
                        // «Повторить» по тапу на ✗ — только для текста: у файлов своя кнопка повтора.
                        StatusTicks(
                            status = message.status,
                            onRetry = if (message.body is MessageBody.Text) ({ onRetryMessage(message.localId) }) else null
                        )
                    }
                }
            }
            if (menuState != null) {
                MessageContextMenu(
                    state = menuState,
                    onDismiss = onDismissMenu,
                    onAction = onMenuAction
                )
            }
        }
    }
}

/**
 * Статус исходящего: часы — ждёт отправки (SENDING), ✓ — ушло (SENT), ✓✓ — доставлено собеседнику (DELIVERED, по настоящему
 * подтверждению приложения-получателя), ✓✓ акцентом — прочитано, красный ✗ — не удалось (тап — повторить).
 */
@Composable
private fun StatusTicks(status: MessageStatus, onRetry: (() -> Unit)?) {
    val (icon, color) = when (status) {
        MessageStatus.SENDING -> Icons.Filled.Schedule to MaterialTheme.colorScheme.secondary
        MessageStatus.SENT -> Icons.Filled.Done to MaterialTheme.colorScheme.secondary
        MessageStatus.DELIVERED -> Icons.Filled.DoneAll to MaterialTheme.colorScheme.secondary
        MessageStatus.READ -> Icons.Filled.DoneAll to RamkaAccent
        MessageStatus.FAILED -> Icons.Filled.Close to MaterialTheme.colorScheme.error
    }
    val description = when (status) {
        MessageStatus.SENDING -> "Отправляется"
        MessageStatus.SENT -> "Отправлено"
        MessageStatus.DELIVERED -> "Доставлено"
        MessageStatus.READ -> "Прочитано"
        MessageStatus.FAILED -> "Не удалось отправить. Нажмите, чтобы повторить"
    }
    val modifier = if (status == MessageStatus.FAILED && onRetry != null) {
        Modifier.size(18.dp).clickable(onClick = onRetry) // область нажатия чуть больше значка
    } else {
        Modifier.size(14.dp)
    }
    Icon(icon, contentDescription = description, tint = color, modifier = modifier)
}

@Composable
internal fun MessageInputBar(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    onAttach: () -> Unit,
    recording: Boolean,
    recordSeconds: Int,
    willCancel: Boolean,
    hasMicPermission: () -> Boolean,
    onRequestMicPermission: () -> Unit,
    onMicTap: () -> Unit,
    onRecordStart: () -> Unit,
    onRecordDragStateChange: (Boolean) -> Unit,
    onRecordEnd: (cancelled: Boolean) -> Unit,
    onRecordCancelTap: () -> Unit
) {
    // imePadding здесь НЕ нужен (он на родительском Column). navigationBarsPadding стоит внутри Surface:
    // фон поля ввода доходит до края экрана под панелью навигации; при открытой клавиатуре этот
    // отступ автоматически становится 0, потому что Column уже «съел» нижний inset.
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .navigationBarsPadding()
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (recording) {
                RecordingBar(
                    seconds = recordSeconds,
                    willCancel = willCancel,
                    onCancel = onRecordCancelTap,
                    modifier = Modifier.weight(1f)
                )
            } else {
                // L7: выбор вложения отложен (LoRa не для файлов, LAN — позже). Кнопка на месте, но неактивна; код выбора и отправки
                // файлов не тронут — включить обратно можно одной константой [ATTACHMENTS_ENABLED].
                IconButton(onClick = onAttach, enabled = ATTACHMENTS_ENABLED) {
                    Icon(
                        Icons.Filled.AttachFile,
                        contentDescription = "Прикрепить файл (пока недоступно)",
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (ATTACHMENTS_ENABLED) 1f else 0.38f)
                    )
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = onTextChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Сообщение") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    maxLines = 4
                )
            }
            // Пустое поле — микрофон, есть текст — «Отправить». Кнопка записи стоит на одном месте в
            // композиции всё время записи (текст пуст), поэтому удерживаемый палец не теряется.
            if (text.isNotBlank() && !recording) {
                IconButton(onClick = onSend) {
                    Icon(Icons.Filled.Send, contentDescription = "Отправить", tint = RamkaAccent)
                }
            } else {
                VoiceRecordButton(
                    recording = recording,
                    willCancel = willCancel,
                    hasPermission = hasMicPermission,
                    onRequestPermission = onRequestMicPermission,
                    onTap = onMicTap,
                    onRecordStart = onRecordStart,
                    onDragStateChange = onRecordDragStateChange,
                    onRecordEnd = onRecordEnd
                )
            }
        }
    }
}

/** Выбор вложения (скрепка) в поле ввода. Отложено (L7); `true` вернёт прежнее поведение. */
private const val ATTACHMENTS_ENABLED = false

private fun formatLocalTime(epochMillis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis))

/**
 * Плавно гасит элемент (fade-out, 220 мс), когда [removing] становится `true`, и после этого вызывает [onFaded] — тогда сообщение
 * реально удаляется. Если удаление не состоялось и [removing] снова `false`, элемент так же плавно возвращается.
 */
@Composable
internal fun FadeOutOnDelete(removing: Boolean, onFaded: () -> Unit, content: @Composable () -> Unit) {
    val alpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (removing) 0f else 1f,
        animationSpec = androidx.compose.animation.core.tween(220),
        label = "deleteFade",
        finishedListener = { if (it == 0f) onFaded() }
    )
    Box(Modifier.graphicsLayer { this.alpha = alpha }) { content() }
}
