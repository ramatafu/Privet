package com.ramka.app.ui.groups

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.app.ui.chat.ChatInputCapitalizer
import com.ramka.app.ui.contacts.displayName
import com.ramka.domain.group.GroupChatKey
import com.ramka.domain.group.GroupException
import com.ramka.domain.group.GroupService
import com.ramka.domain.group.PendingGroupInvite
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.model.Message
import com.ramka.domain.model.MessageBody
import com.ramka.domain.model.TransportChannel
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import com.ramka.domain.util.ActiveChannelTracker
import com.ramka.domain.util.ActiveChatTracker
import com.ramka.domain.util.ChannelSelector
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private fun Throwable.userText() = if (this is GroupException) message.orEmpty() else "Не получилось. Попробуйте ещё раз."

/** Группы в общем списке чатов (вместе с личными) и приглашения, ожидающие решения. */
@HiltViewModel
class GroupListViewModel @Inject constructor(
    groupRepository: GroupRepository,
    private val service: GroupService,
    channelTracker: ActiveChannelTracker
) : ViewModel() {
    val groups: StateFlow<List<Group>> = groupRepository.observeGroups().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val invites: StateFlow<List<PendingGroupInvite>> = groupRepository.observeInvites().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Значок канала в строке списка — как у личных: только реально использованный канал (по участникам группы), без предположений. */
    val channels: StateFlow<Map<String, TransportChannel>> = combine(groups, channelTracker.channels) { gs, actual ->
        gs.mapNotNull { g -> GroupChatPresenter.channel(g.members, actual, null)?.let { g.groupId to it } }.toMap()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun accept(groupId: String) { viewModelScope.launch { runCatching { service.acceptInvite(groupId) }.onFailure { _error.value = it.userText() } } }
    fun decline(groupId: String) { viewModelScope.launch { service.declineInvite(groupId) } }
    fun clearError() { _error.value = null }
}

@HiltViewModel
class GroupCreateViewModel @Inject constructor(
    private val service: GroupService,
    contacts: ContactRepository
) : ViewModel() {
    /** Кандидаты в участники: все контакты, кроме «Избранного». */
    val contacts: StateFlow<List<Contact>> = contacts.observeContacts().map { l -> l.filter { !it.isSelf } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun create(name: String, memberIds: Set<String>, onCreated: (String) -> Unit) {
        viewModelScope.launch {
            runCatching { service.createGroup(name, memberIds.toList()) }
                .onSuccess { onCreated(it.groupId) }
                .onFailure { _error.value = it.userText() }
        }
    }
}

/**
 * Чат группы. Устроен как `ChatViewModel` личного чата (черновик с автокапитализацией, копирование, «удалить у меня», повтор по ✗, значок канала,
 * «чат открыт» → непрочитанные обнуляются), но отправляет через [GroupService], а сообщения берёт из `group_messages`. Файлов и голосовых в группах нет.
 */
@HiltViewModel
class GroupChatViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    savedState: SavedStateHandle,
    groups: GroupRepository,
    private val service: GroupService,
    private val contactRepository: ContactRepository,
    channelTracker: ActiveChannelTracker,
    private val channelSelector: ChannelSelector,
    private val activeChat: ActiveChatTracker
) : ViewModel() {
    private val groupId: String = savedState.get<String>("groupId").orEmpty()
    private val chatKey = GroupChatKey.of(groupId)

    val group: StateFlow<Group?> = groups.observeGroup(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    private val contacts: StateFlow<List<Contact>> = contactRepository.observeContacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Лента: свои без имени, чужие с именем и аватаром (см. [GroupChatPresenter]). */
    val rows: StateFlow<List<GroupChatPresenter.BubbleRow>> = combine(groups.observeMessages(groupId), group, contacts) { messages, g, cs ->
        if (g == null) emptyList() else GroupChatPresenter.rows(messages, GroupChatPresenter.senderNames(g, cs) { it.displayName() })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Предполагаемый канал, пока ничего не отправлялось (как у личного чата) — для первого участника группы. */
    private val predictedChannel = MutableStateFlow<TransportChannel?>(null)
    init {
        viewModelScope.launch {
            val first = group.value ?: groups.getGroup(groupId)
            val contact = first?.members?.firstOrNull()?.let { contactRepository.getContact(it) }
            if (contact != null && !contact.isSelf) predictedChannel.value = channelSelector.selectChannel(contact)
        }
    }

    /** Основной канал группы для значка в шапке. */
    val activeChannel: StateFlow<TransportChannel?> = combine(group, channelTracker.channels, predictedChannel) { g, actual, predicted ->
        GroupChatPresenter.channel(g?.members.orEmpty(), actual, predicted)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _events = Channel<String>(Channel.BUFFERED)
    val events: Flow<String> = _events.receiveAsFlow()

    var draftText by mutableStateOf("")
        private set

    /** Изменение текста в поле ввода: та же автокапитализация, что в личном чате. */
    fun onDraftChanged(text: String) { draftText = ChatInputCapitalizer.apply(draftText, text) }

    /** Отправка: как в личном чате поле очищается сразу; если группа отклонила текст (слишком длинный, некому слать) — текст возвращается и показывается причина. */
    fun sendDraft() {
        val text = draftText.trim()
        if (text.isEmpty()) return
        draftText = ""
        viewModelScope.launch {
            try {
                service.sendText(groupId, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (draftText.isEmpty()) draftText = text
                _events.trySend(e.userText())
            }
        }
    }

    /** Тап по ✗: повторить доставку. */
    fun retryMessage(messageId: String) { viewModelScope.launch { service.retry(messageId) } }

    /** 🗑️ Удалить у меня: сообщение и его очередь отправки. Остальные участники ничего не узнают. */
    fun deleteMessageLocally(messageId: String) { viewModelScope.launch { service.deleteMessageLocally(messageId) } }

    /** 📋 Копировать: только текст, помечен как чувствительный (как в личном чате). */
    fun copyMessage(message: Message) {
        val text = (message.body as? MessageBody.Text)?.text ?: return
        copyText(text)
    }

    fun copyText(text: String) {
        val manager = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("message", text)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        try {
            manager.setPrimaryClip(clip)
        } catch (e: Exception) {
            _events.trySend("Не удалось скопировать")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) _events.trySend("Скопировано")
    }

    fun onChatShown() {
        activeChat.onChatShown(chatKey)
        viewModelScope.launch { service.markRead(groupId) }
    }

    fun onChatHidden() {
        viewModelScope.launch {
            service.markRead(groupId)
            activeChat.onChatHidden(chatKey)
        }
    }

    override fun onCleared() {
        activeChat.onChatHidden(chatKey)
        super.onCleared()
    }

    private fun Throwable.userText() = if (this is GroupException) message.orEmpty() else "Не получилось. Попробуйте ещё раз."
}

/** Экран «О группе»: участники и связь, создатель, дата, «Связать», «Покинуть группу». */
@HiltViewModel
class GroupInfoViewModel @Inject constructor(
    savedState: SavedStateHandle,
    groups: GroupRepository,
    private val service: GroupService,
    contactRepository: ContactRepository
) : ViewModel() {
    private val groupId: String = savedState.get<String>("groupId").orEmpty()

    val group: StateFlow<Group?> = groups.observeGroup(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val contacts: StateFlow<List<Contact>> = contactRepository.observeContacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    /** Связать участника группы с вашим контактом: ему пакеты группы пойдут напрямую. */
    fun bind(memberId: String, contactId: String) {
        viewModelScope.launch { runCatching { service.bindMember(groupId, memberId, contactId) }.onFailure { _error.value = it.message ?: "Не получилось связать" } }
    }
    fun unbind(memberId: String) { viewModelScope.launch { service.unbindMember(groupId, memberId) } }

    /** Локально удаляет группу и ключ; остальные не уведомляются. */
    fun leave(onDone: () -> Unit) { viewModelScope.launch { service.leaveGroup(groupId); onDone() } }

    fun clearError() { _error.value = null }
}
