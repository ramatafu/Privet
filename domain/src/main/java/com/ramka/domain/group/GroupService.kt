package com.ramka.domain.group

import com.ramka.domain.model.AppMessage
import com.ramka.domain.model.DeliveryFailure
import com.ramka.domain.model.Group
import com.ramka.domain.model.MessageStatus
import com.ramka.domain.model.OutboxPolicy
import com.ramka.domain.model.OutboxPolicyResolver
import com.ramka.domain.repository.ContactRepository
import com.ramka.domain.repository.GroupRepository
import com.ramka.domain.util.RetryBackoff
import java.util.UUID

/** Ошибки проверки действий пользователя; [message] можно показывать на экране. */
class GroupException(message: String) : Exception(message)

/**
 * Вся логика групп L8 (создание, приглашение, вступление, сообщения, пересылка, привязка участников, выход) поверх существующего
 * конвейера: пакеты уходят тем же [send] (`AttemptDeliveryUseCase`: LAN/LoRa, шифрование канала 1-на-1, фрагментация), доставка по
 * участникам — своя очередь (`group_deliveries`), потому что личный Outbox хранит одно сообщение на одного контакта и менять его нельзя.
 *
 * Рассылка прямая: автор шлёт сообщение КАЖДОМУ участнику, с которым связан (см. [Group] — привязка участник ↔ контакт), отдельной
 * записью очереди для каждого. Офлайн-участник не задерживает остальных. Создатель нужен только для приглашения. Если автор не связан
 * с каким-то участником, пакет доходит через общего участника: получатель пересылает его тем, кому он ещё не отправляется
 * ([GroupPacket.Text.targeted]). Без сети и Android: тестируется pure-JVM.
 */
class GroupService(
    private val repo: GroupRepository,
    private val contacts: ContactRepository,
    private val keys: GroupKeyStore,
    cipher: GroupCipher,
    /** Отправка готового `AppMessage` контакту; `true` — транспорт принял. */
    private val send: suspend (contactId: String, payload: ByteArray) -> Boolean,
    private val policy: OutboxPolicyResolver = OutboxPolicyResolver.BACKOFF,
    private val failure: () -> DeliveryFailure? = { null },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val newKey: () -> ByteArray = cipher::newKey,
    /** Новое (не дубликат) входящее сообщение группы сохранено — для уведомления. */
    private val onIncomingText: suspend (GroupMessage) -> Unit = {},
    /** Пришло новое приглашение — для уведомления. */
    private val onInviteReceived: suspend (PendingGroupInvite) -> Unit = {},
    /**
     * «Помощь пересылкой»: при первой неудаче прямой отправки участнику автор сразу просит тех, кому отправил успешно, переслать пакет дальше
     * (иначе маска `targeted` велит им считать его «обслуженным автором»). Нужна там, где недоступность — вопрос дальности (прямой BLE), и вредна
     * там, где «недоступен» значит «офлайн» для всех сразу (LoRa, LAN): лишние пакеты. Включается, пока прямой BLE активен.
     */
    private val assistRelay: () -> Boolean = { false },
    /**
     * Через сколько мс повторить отправку, если подтверждения нет (0 — не повторять, как раньше). Нужен там, где пакет мог уйти в соединение,
     * которое собеседник закрыл, не прочитав (прямой BLE с лимитом соединений): «ушло» ещё не значит «дошло». Повторов не больше [MAX_UNACKED_SENDS] всего;
     * дубликаты у получателя отбрасываются, подтверждение он шлёт на каждый.
     */
    private val ackTimeoutMs: () -> Long = { 0L }
) {
    private val codec = GroupMessageCodec(cipher)

    // ---------- создание и приглашения ----------

    /** Создаёт группу: ключ, ростер, сохранение, приглашения всем выбранным контактам (с повторами, если кто-то офлайн). */
    suspend fun createGroup(name: String, contactIds: List<String>): Group {
        val ids = contactIds.distinct()
        if (name.isBlank()) throw GroupException("Введите название группы")
        if (ids.size < GroupWire.MIN_OTHER_MEMBERS) throw GroupException("Выберите минимум ${GroupWire.MIN_OTHER_MEMBERS} участников")
        if (ids.size + 1 > GroupWire.MAX_MEMBERS) throw GroupException("В группе не больше ${GroupWire.MAX_MEMBERS} участников")
        val chosen = ids.map { contacts.getContact(it) ?: throw GroupException("Контакт не найден") }
        if (chosen.any { it.isSelf }) throw GroupException("«Избранное» нельзя добавить в группу")

        val groupId = newId(); val selfId = newId()
        val memberIds = chosen.associate { it.localId to newId() }
        val roster = listOf(RosterEntry(selfId, "Создатель", joined = true)) +
            chosen.map { RosterEntry(memberIds.getValue(it.localId), displayName(it.alias)) }
        val group = Group(
            groupId, name.trim().take(MAX_NAME_CHARS), ids, ByteArray(0), EPOCH, now(), isCreator = true, creatorContactId = null,
            selfMemberId = selfId, creatorMemberId = selfId, contactMemberIds = memberIds, roster = roster
        )
        repo.insertGroup(group)
        keys.putKey(groupId, EPOCH, newKey())
        ids.forEach { enqueue(GroupDelivery(newId(), it, groupId, DeliveryKind.INVITE, DeliveryState.PENDING, 0, now())) }
        processDue()
        return repo.getGroup(groupId) ?: group
    }

    /** Принять приглашение: группа и ключ сохраняются, создателю уходит подтверждение. */
    suspend fun acceptInvite(groupId: String): Group {
        val pending = repo.getInvite(groupId) ?: throw GroupException("Приглашение не найдено")
        val packet = keys.getInvite(groupId)?.let { GroupWire.decode(it) } as? GroupPacket.Invite
            ?: run { repo.removeInvite(groupId); throw GroupException("Приглашение повреждено") }
        val inv = packet.invite
        if (contacts.getContact(pending.creatorContactId) == null) { discardInvite(groupId); throw GroupException("Контакт создателя удалён") }
        val roster = inv.roster.map { it.copy(joined = it.memberId == inv.yourMemberId || it.memberId == inv.creatorMemberId) }
        val group = Group(
            groupId, inv.groupName, listOf(pending.creatorContactId), ByteArray(0), inv.epoch, now(), isCreator = false,
            creatorContactId = pending.creatorContactId, selfMemberId = inv.yourMemberId, creatorMemberId = inv.creatorMemberId,
            contactMemberIds = mapOf(pending.creatorContactId to inv.creatorMemberId), roster = roster
        )
        keys.putKey(groupId, inv.epoch, inv.groupKey)
        repo.insertGroup(group)
        discardInvite(groupId)
        enqueue(GroupDelivery(newId(), pending.creatorContactId, groupId, DeliveryKind.JOIN, DeliveryState.PENDING, 0, now()))
        processDue()
        return group
    }

    suspend fun declineInvite(groupId: String) = discardInvite(groupId)

    private suspend fun discardInvite(groupId: String) { keys.removeInvite(groupId); repo.removeInvite(groupId) }

    // ---------- отправка ----------

    /** Отправляет текст в группу: шифрует ключом группы и ставит в очередь доставки (создатель — всем, участник — создателю). */
    suspend fun sendText(groupId: String, text: String): GroupMessage {
        val group = repo.getGroup(groupId) ?: throw GroupException("Группа не найдена")
        val clean = text.trim()
        if (clean.isEmpty()) throw GroupException("Пустое сообщение")
        if (clean.toByteArray(Charsets.UTF_8).size > GroupWire.MAX_TEXT_BYTES) throw GroupException("Сообщение слишком длинное (до ${GroupWire.MAX_TEXT_BYTES} байт)")
        val key = keys.getKey(groupId, group.keyEpoch) ?: throw GroupException("Ключ группы недоступен")
        if (group.members.isEmpty()) throw GroupException("Свяжите участников с вашими контактами: пока отправлять некому")
        val id = newId()
        val sentAt = now()
        val packet = codec.seal(groupId, group.keyEpoch, key, id, group.selfMemberId, clean, sentAt)
        key.fill(0)
        val message = GroupMessage(id, groupId, group.selfMemberId, clean, packet, true, MessageStatus.SENDING, sentAt)
        repo.insertMessage(message)
        // Прямая рассылка: отдельная запись очереди каждому связанному участнику; маска сообщает им, кого автор уже обслуживает сам.
        val targets = recipients(group, exceptContactId = null)
        val mask = GroupWire.bitOf(group.roster, group.selfMemberId) or targets.fold(0) { m, c -> m or memberBit(group, c) }
        targets.forEach {
            enqueue(GroupDelivery(id, it, groupId, DeliveryKind.TEXT, DeliveryState.PENDING, 0, now(), hop = 0, targeted = mask))
        }
        processDue()
        return repo.getMessage(id) ?: message
    }

    /** Пользователь нажал «повторить» на сообщении со статусом FAILED: проваленные доставки снова в очередь. */
    suspend fun retry(messageId: String) {
        repo.deliveriesOf(messageId).filter { it.state == DeliveryState.FAILED }
            .forEach { repo.upsertDelivery(it.copy(state = DeliveryState.PENDING, attempts = 0, nextAttemptAt = now(), lastError = null)) }
        refreshStatus(messageId)
        processDue()
    }

    private fun recipients(group: Group, exceptContactId: String?): List<String> =
        group.members.filter { it != exceptContactId }

    /** Время для упорядочивания: по часам автора, но не из будущего (чужие часы не должны «закрепить» сообщение внизу навсегда) и не нулевое. */
    private fun orderTime(sentAt: Long): Long = if (sentAt <= 0L) now() else sentAt.coerceAtMost(now())

    private fun memberBit(group: Group, contactId: String): Int =
        group.contactMemberIds[contactId]?.let { GroupWire.bitOf(group.roster, it) } ?: 0

    // ---------- привязка участников к контактам ----------

    /**
     * Связывает участника группы с вашим контактом: ему будут отправляться пакеты группы напрямую. Выбирайте контакт осознанно — пакеты
     * группы шифрованы ключом группы, но сам факт обмена увидит получатель. Один контакт — один участник.
     */
    suspend fun bindMember(groupId: String, memberId: String, contactId: String) {
        val group = repo.getGroup(groupId) ?: throw GroupException("Группа не найдена")
        if (group.roster.none { it.memberId == memberId } || memberId == group.selfMemberId) throw GroupException("Это не другой участник группы")
        val contact = contacts.getContact(contactId) ?: throw GroupException("Контакт не найден")
        if (contact.isSelf) throw GroupException("«Избранное» нельзя связать с участником")
        if (group.contactMemberIds[contactId]?.let { it != memberId } == true) throw GroupException("Этот контакт уже связан с другим участником")
        repo.bindMember(groupId, contactId, memberId)
    }

    suspend fun unbindMember(groupId: String, memberId: String) = repo.unbindMember(groupId, memberId)

    private suspend fun enqueue(d: GroupDelivery) = repo.upsertDelivery(d)

    // ---------- очередь доставки ----------

    /** Одна «заправка» очереди: все доставки, срок которых наступил. Вызывается сразу после постановки и периодически из приложения. */
    suspend fun processDue() {
        val firstFailures = ArrayList<GroupDelivery>()
        for (d in repo.dueDeliveries(now())) {
            val packet = buildPacket(d)
            if (packet == null) { // группа/ключ исчезли — доставлять нечего
                repo.upsertDelivery(d.copy(state = DeliveryState.FAILED, lastError = "нет данных для отправки")); refreshStatus(d.messageId); continue
            }
            val ok = try { send(d.contactId, AppMessage.Text(d.messageId, GroupWire.wrap(packet)).encode()) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
            if (ok) {
                // Подтверждение могло прийти, пока send ещё не вернулся (быстрый LAN): состояние ACKED понижать до SENT нельзя.
                val acked = repo.getDelivery(d.messageId, d.contactId)?.state == DeliveryState.ACKED
                val timeout = ackTimeoutMs()
                val resendAt = if (!acked && timeout > 0 && d.attempts + 1 < MAX_UNACKED_SENDS) now() + timeout else Long.MAX_VALUE
                repo.upsertDelivery(d.copy(state = if (acked) DeliveryState.ACKED else DeliveryState.SENT, attempts = d.attempts + 1, lastError = null, nextAttemptAt = resendAt))
            } else {
                val why = failure()
                val attempts = d.attempts + 1
                val p = policy.policyFor(d.contactId)
                if (d.kind == DeliveryKind.TEXT && d.hop == 0 && d.attempts == 0) firstFailures += d
                val giveUp = why?.permanent == true || (p is OutboxPolicy.Limited && attempts >= p.maxAttempts)
                repo.upsertDelivery(
                    if (giveUp) d.copy(state = DeliveryState.FAILED, attempts = attempts, lastError = why?.reason)
                    else d.copy(attempts = attempts, lastError = why?.reason, nextAttemptAt = now() + when (p) {
                        is OutboxPolicy.Limited -> p.retryDelayMs
                        OutboxPolicy.Backoff -> RetryBackoff.nextDelayMillis(d.attempts)
                    })
                )
            }
            refreshStatus(d.messageId)
        }
        if (assistRelay()) firstFailures.forEach { assist(it) }
    }

    /** Просит достигнутых получателей [failed].messageId переслать пакет участнику, до которого автор не дотянулся (см. [assistRelay]). Один раз, без повторов. */
    private suspend fun assist(failed: GroupDelivery) {
        val group = repo.getGroup(failed.groupId) ?: return
        val message = repo.getMessage(failed.messageId) ?: return
        val reached = repo.deliveriesOf(failed.messageId).filter { it.hop == 0 && it.contactId != failed.contactId && (it.state == DeliveryState.SENT || it.state == DeliveryState.ACKED) }
        if (reached.isEmpty()) return
        val mask = GroupWire.bitOf(group.roster, group.selfMemberId) or reached.fold(0) { m, r -> m or memberBit(group, r.contactId) }
        val packet = GroupWire.rerouted(message.encryptedPayload, 1, mask) ?: return
        val payload = AppMessage.Text(failed.messageId, GroupWire.wrap(packet)).encode()
        reached.forEach { r -> try { send(r.contactId, payload) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { } }
    }

    private suspend fun buildPacket(d: GroupDelivery): ByteArray? {
        val group = repo.getGroup(d.groupId) ?: return null
        return when (d.kind) {
            DeliveryKind.TEXT -> repo.getMessage(d.messageId)?.encryptedPayload?.let { GroupWire.rerouted(it, d.hop, d.targeted) }
            DeliveryKind.JOIN -> GroupWire.encodeJoin(d.groupId, group.selfMemberId)
            DeliveryKind.INVITE -> {
                val key = keys.getKey(d.groupId, group.keyEpoch) ?: return null
                val memberId = group.contactMemberIds[d.contactId] ?: return null
                val inv = GroupInvite(d.groupId, group.name, group.keyEpoch, key, memberId, group.creatorMemberId, group.roster)
                GroupWire.encodeInvite(inv).also { key.fill(0) }
            }
        }
    }

    /** Статус исходящего сообщения по доставкам: любая FAILED → FAILED; все ACKED → DELIVERED; все ушли → SENT. */
    private suspend fun refreshStatus(messageId: String) {
        val message = repo.getMessage(messageId) ?: return
        if (!message.outgoing) return
        val ds = repo.deliveriesOf(messageId)
        if (ds.isEmpty()) return
        val s = when {
            ds.any { it.state == DeliveryState.FAILED } -> MessageStatus.FAILED
            ds.all { it.state == DeliveryState.ACKED } -> MessageStatus.DELIVERED
            ds.all { it.state == DeliveryState.SENT || it.state == DeliveryState.ACKED } -> MessageStatus.SENT
            else -> MessageStatus.SENDING
        }
        if (s != message.status) repo.updateMessageStatus(messageId, s)
    }

    /**
     * Контакт стал доступен (например, по BLE появился рядом): его отложенные доставки становятся «срок наступил» и отправляются сразу,
     * не дожидаясь backoff. Попытки не обнуляются: лимит LoRa-политики по-прежнему считает неудачи.
     */
    suspend fun onContactReachable(contactId: String) {
        repo.pendingDeliveriesTo(contactId).forEach { if (it.nextAttemptAt > now()) repo.upsertDelivery(it.copy(nextAttemptAt = now())) }
        processDue()
    }

    // ---------- приём ----------

    /** Транспортное «доставлено» от контакта [contactId] на пакет [messageId] (общий путь `DeliveredAck`). */
    suspend fun onDeliveredAck(contactId: String, messageId: String) {
        val d = repo.getDelivery(messageId, contactId) ?: return
        if (d.state == DeliveryState.ACKED) return
        repo.upsertDelivery(d.copy(state = DeliveryState.ACKED))
        refreshStatus(messageId)
    }

    /**
     * Разбирает входящий `AppMessage.Text` с групповым пакетом от контакта [contactId]. [acknowledge] — отправить `DeliveredAck`
     * (вызывается на валидный пакет, в том числе на дубликат: у отправителя мог потеряться именно ACK).
     * @return `true` — пакет групповой и обработан здесь (в личный чат он НЕ попадает), даже если отброшен как недействительный.
     */
    suspend fun handleIncoming(contactId: String, text: AppMessage.Text, acknowledge: suspend () -> Unit): Boolean {
        val bytes = GroupWire.unwrap(text.text) ?: return GroupWire.isGroupText(text.text)
        when (val p = GroupWire.decode(bytes)) {
            is GroupPacket.Text -> onText(contactId, text.messageId, p, acknowledge)
            is GroupPacket.Invite -> onInvite(contactId, bytes, p.invite, acknowledge)
            is GroupPacket.Join -> onJoin(contactId, p, acknowledge)
            null -> Unit
        }
        return true
    }

    private suspend fun onText(contactId: String, messageId: String, p: GroupPacket.Text, acknowledge: suspend () -> Unit) {
        val contact = contacts.getContact(contactId)
        if (contact == null || contact.isSelf) return // принимаем только от известных контактов
        val group = repo.getGroup(p.groupId)
        if (group == null) { acknowledge(); return } // мы вышли из группы: подтверждаем и отбрасываем, чтобы у отправителя не копились бесконечные повторы
        val key = keys.getKey(p.groupId, p.epoch) ?: return
        // Корректная расшифровка — доказательство, что отправитель знает ключ группы: поэтому пакет принимается и от контакта, ещё не
        // связанного с участником (так работает и пересылка, и первое сообщение от того, кого вы ещё не связали).
        val opened = try { codec.open(p, key, messageId) } finally { key.fill(0) } ?: return
        if (group.roster.none { it.memberId == opened.senderMemberId }) return
        val isNew = repo.insertMessage(
            GroupMessage(messageId, p.groupId, opened.senderMemberId, opened.text, GroupWire.encodeText(p.epoch, p.groupId, 0, 0, p.sealed), false, MessageStatus.DELIVERED, orderTime(opened.sentAt))
        )
        acknowledge()

        if (isNew) {
            // Автор прислал сам (hop 0) через контакт, который мы ещё ни с кем не связали → запоминаем: дальше шлём ему напрямую.
            if (p.hop == 0 && opened.senderMemberId != group.selfMemberId &&
                opened.senderMemberId !in group.contactMemberIds.values && contactId !in group.contactMemberIds.keys
            ) repo.bindMember(p.groupId, contactId, opened.senderMemberId)
            repo.getMessage(messageId)?.let { onIncomingText(it) }
        }

        // Пересылка тем участникам, которым автор/предыдущий пересылающий пакет не отправляет. Дубликат тоже разбирается: так «помощь пересылкой»
        // автора ([assistRelay]) с сузившейся маской доходит до тех, кого он не достал. Повторно одному контакту не пересылаем (ключ очереди).
        val fresh = repo.getGroup(p.groupId) ?: return
        val mask = p.targeted or GroupWire.bitOf(fresh.roster, fresh.selfMemberId) or GroupWire.bitOf(fresh.roster, opened.senderMemberId)
        val targets = recipients(fresh, exceptContactId = contactId).filter { c ->
            val bit = memberBit(fresh, c); bit != 0 && (mask and bit) == 0 && repo.getDelivery(messageId, c) == null
        }
        if (targets.isEmpty()) return
        val newMask = mask or targets.fold(0) { m, c -> m or memberBit(fresh, c) }
        targets.forEach {
            enqueue(GroupDelivery(messageId, it, p.groupId, DeliveryKind.TEXT, DeliveryState.PENDING, 0, now(), hop = p.hop + 1, targeted = newMask))
        }
        processDue()
    }

    private suspend fun onInvite(contactId: String, raw: ByteArray, inv: GroupInvite, acknowledge: suspend () -> Unit) {
        if (inv.groupKey.size != GroupWire.KEY_SIZE || inv.groupName.isBlank() || inv.roster.none { it.memberId == inv.yourMemberId }) return
        if (contacts.getContact(contactId)?.isSelf != false) return
        if (repo.getGroup(inv.groupId) == null && repo.getInvite(inv.groupId) == null) {
            keys.putInvite(inv.groupId, raw)
            val pending = PendingGroupInvite(inv.groupId, contactId, inv.groupName, now())
            repo.putInvite(pending)
            onInviteReceived(pending)
        }
        acknowledge()
    }

    private suspend fun onJoin(contactId: String, p: GroupPacket.Join, acknowledge: suspend () -> Unit) {
        val group = repo.getGroup(p.groupId) ?: return
        if (!group.isCreator || group.contactMemberIds[contactId] != p.memberId) return // подтверждение принимается только от того, кому выдан этот memberId
        repo.markJoined(p.groupId, p.memberId)
        acknowledge()
    }

    // ---------- чат ----------

    /** 🗑️ Удалить у меня (как в личном чате): сообщение и его очередь отправки. Собеседники ничего не узнают. */
    suspend fun deleteMessageLocally(messageId: String) = repo.deleteMessage(messageId)

    /** Чат открыт/виден: непрочитанные обнуляются. */
    suspend fun markRead(groupId: String) = repo.resetUnread(groupId)

    // ---------- выход ----------

    /** Локально удаляет группу и ключ. Остальные не уведомляются (сервера нет); группа у них продолжает работать. */
    suspend fun leaveGroup(groupId: String) {
        repo.deleteGroup(groupId)
        keys.removeKeys(groupId)
    }

    private fun displayName(alias: String) = String(GroupWire.cut(alias.trim().ifEmpty { "Участник" }, GroupWire.MAX_ROSTER_NAME_BYTES), Charsets.UTF_8)

    private companion object {
        const val MAX_UNACKED_SENDS = 4
        const val EPOCH = 0
        const val MAX_NAME_CHARS = 48
    }
}
