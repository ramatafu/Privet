package com.ramka.app.ui.groups

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ramka.domain.model.Contact
import com.ramka.domain.model.Group
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class GroupListViewModel @Inject constructor(groups: GroupRepository) : ViewModel() {
    val groups: StateFlow<List<Group>> = groups.observeGroups().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
}

@HiltViewModel
class GroupCreateViewModel @Inject constructor(
    private val groups: GroupRepository,
    contacts: ContactRepository
) : ViewModel() {
    /** Кандидаты в участники: все контакты, кроме «Избранного». */
    val contacts: StateFlow<List<Contact>> = contacts.observeContacts().map { l -> l.filter { !it.isSelf } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun create(name: String, memberIds: Set<String>, onCreated: (String) -> Unit) {
        viewModelScope.launch { onCreated(groups.createGroup(name, memberIds.toList()).groupId) }
    }
}

@HiltViewModel
class GroupViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val groups: GroupRepository,
    contacts: ContactRepository
) : ViewModel() {
    private val groupId: String = savedState.get<String>("groupId").orEmpty()

    val group: StateFlow<Group?> = groups.observeGroup(groupId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val contacts: StateFlow<List<Contact>> = contacts.observeContacts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun delete(onDone: () -> Unit) {
        viewModelScope.launch { groups.deleteGroup(groupId); onDone() }
    }
}
