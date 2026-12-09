package com.ramka.app.ui.groups

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.domain.group.GroupException
import com.ramka.domain.group.GroupMessage
import com.ramka.domain.group.GroupService
import com.ramka.domain.group.PendingGroupInvite
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private fun Throwable.userText() = if (this is GroupException) message.orEmpty() else "Не получилось. Попробуйте ещё раз."

/** Список групп (в разделе контактов) и приглашения, ожидающие решения. */
@HiltViewModel
class GroupListViewModel @Inject constructor(
    groupRepository: GroupRepository,
    private val service: GroupService
) : ViewModel() {
    val groups: StateFlow<List<Group>> = groupRepository.observeGroups().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val invites: StateFlow<List<PendingGroupInvite>> = groupRepository.observeInvites().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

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

@HiltViewModel
class GroupViewModel @Inject constructor(
    savedState: SavedStateHandle,
    groups: GroupRepository,
    private val service: GroupService,
    contacts: ContactRepository
) : ViewModel() {
    private val groupId: String = savedState.get<String>("groupId").orEmpty()

    val group: StateFlow<Group?> = groups.observeGroup(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val messages: StateFlow<List<GroupMessage>> = groups.observeMessages(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val contacts: StateFlow<List<Contact>> = contacts.observeContacts().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun send(text: String, onSent: () -> Unit) {
        viewModelScope.launch {
            runCatching { service.sendText(groupId, text) }.onSuccess { onSent() }.onFailure { _error.value = it.userText() }
        }
    }

    /** Тап по ✗: повторить доставку проваленному сообщению. */
    fun retry(messageId: String) { viewModelScope.launch { service.retry(messageId) } }

    /** Локально удаляет группу и ключ; остальные не уведомляются. */
    fun leave(onDone: () -> Unit) { viewModelScope.launch { service.leaveGroup(groupId); onDone() } }

    /** Связать участника группы с вашим контактом: ему пакеты группы пойдут напрямую. */
    fun bind(memberId: String, contactId: String) {
        viewModelScope.launch { runCatching { service.bindMember(groupId, memberId, contactId) }.onFailure { _error.value = it.userText() } }
    }
    fun unbind(memberId: String) { viewModelScope.launch { service.unbindMember(groupId, memberId) } }

    fun clearError() { _error.value = null }
}
