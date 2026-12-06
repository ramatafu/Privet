package com.ramka.data.repository

import com.ramka.crypto.lora.LoraCipher
import com.ramka.crypto.lora.LoraFrame
import com.ramka.crypto.lora.LoraKeyRepository
import com.ramka.domain.lora.InnerFrame
import com.ramka.domain.lora.LoraContactDirectory
import com.ramka.domain.lora.LoraDecoded
import com.ramka.domain.lora.LoraEncodeResult
import com.ramka.domain.lora.LoraEnvelope
import com.ramka.domain.lora.LoraReassembler
import com.ramka.domain.model.DeliveryFailure
import com.ramka.domain.lora.RadioPacket
import com.ramka.domain.lora.RadioSendResult
import com.ramka.domain.lora.RadioState
import com.ramka.domain.lora.RadioTransport
import com.ramka.domain.lora.RecentFrameFilter
import com.ramka.domain.model.Contact
import com.ramka.domain.repository.TransportRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart

/**
 * Транспорт поверх LoRa-ноды Meshtastic (LORA_PROTOCOL.md). Не знает ни про BLE, ни про protobuf: работает с [RadioTransport].
 *
 * Отправка: `AppMessage` → компактный конверт ([LoraEnvelope]) → кадры (одиночный или до N фрагментов) → шифрование
 * ([LoraCipher], XChaCha20-Poly1305) → радио. `true` означает «нода приняла все кадры в очередь», а не «собеседник получил»:
 * подтверждением доставки служит прикладной DELIVERED-ACK. Пакет, который по LoRa не передаётся (файлы, голос, READ-ACK, слишком
 * длинный текст), даёт `false` без обращения к радио.
 *
 * Приём: кадр расшифровывается ключом контакта; кандидаты — контакт с совпавшим `from`, затем остальные (замена ноды), затем
 * ожидающие приглашения (первое «привет» после скана QR). Подлинность отправителя определяет ТОЛЬКО успешная проверка тега:
 * поле `from` подделывается. По тому же правилу nodeId контакта меняется лишь по «привет» с nodeId внутри шифртекста,
 * но не по заголовку (иначе повтор записанного кадра с чужим `from` перенаправил бы исходящие сообщения).
 *
 * @param interFrameDelayMs пауза между кадрами одного сообщения (бережём эфир и ограничение по доле времени передачи)
 */
class MeshtasticTransportRepository(
    private val radio: RadioTransport,
    private val keys: LoraKeyRepository,
    private val directory: LoraContactDirectory,
    private val envelope: LoraEnvelope = LoraEnvelope(),
    private val reassembler: LoraReassembler = LoraReassembler({ System.currentTimeMillis() }),
    private val recentFrames: RecentFrameFilter = RecentFrameFilter(),
    private val interFrameDelayMs: Long = DEFAULT_INTER_FRAME_DELAY_MS,
    private val log: (String) -> Unit = {}
) : TransportRepository {

    private val _diagnostics = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Ход обработки кадров (без содержимого сообщений и имён): для журнала dev-экрана «Радио». Дублируется в [log]. */
    val diagnostics: SharedFlow<String> = _diagnostics

    /** Причина последней неудачной отправки (для `lastError` в Outbox и решения «повторять ли»); `null`, если последняя отправка удалась. */
    @Volatile var lastFailure: DeliveryFailure? = null
        private set

    private fun fail(reason: String, permanent: Boolean = false) {
        lastFailure = DeliveryFailure(reason, permanent)
        note("LoRa: $reason" + if (permanent) " — повтор не поможет" else "")
    }

    private fun note(text: String) {
        _diagnostics.tryEmit(text)
        log(text)
    }

    init {
        reassembler.listener = object : LoraReassembler.Listener {
            override fun onProgress(contactId: String, group: Int, received: Int, total: Int) {
                note(if (received == total) "LoRa: собрано $received/$total — сообщение готово" else "LoRa: собрано $received/$total")
            }

            override fun onDiscarded(contactId: String, group: Int, received: Int, total: Int) {
                note("LoRa: фрагмент потерян — группа не собрана ($received/$total), отброшена")
            }
        }
    }

    override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
        lastFailure = null
        val frames = when (val encoded = envelope.encode(packet)) {
            is LoraEncodeResult.Ok -> encoded.frames
            is LoraEncodeResult.Unsupported -> { fail("пакет не передаётся (${encoded.reason})", permanent = true); return false }
            is LoraEncodeResult.TooLong -> { fail("текст ${encoded.textBytes} Б длиннее лимита ${encoded.maxTextBytes} Б", permanent = true); return false }
        }
        return sendFrames(contact, frames)
    }

    /**
     * Первый кадр ответчика после скана QR: имя и собственный nodeId внутри шифртекста. Нужен и для замены ноды у существующего контакта.
     * Требует подключённой ноды (nodeId берётся из её состояния).
     */
    suspend fun sendHello(contact: Contact, ownName: String): Boolean {
        val ready = radio.state.value as? RadioState.Ready ?: return false
        return sendFrames(contact, listOf(envelope.encodeHello(ready.ownNodeId, ownName)))
    }

    /** Можно ли сейчас отправить этому контакту: нода подключена, у контакта есть nodeId и LoRa-пара. */
    fun isAvailableFor(contact: Contact): Boolean =
        radio.state.value is RadioState.Ready && contact.nodeId != null && keys.hasPairing(contact.localId)

    private suspend fun sendFrames(contact: Contact, frames: List<InnerFrame>): Boolean {
        val nodeId = contact.nodeId ?: run { fail("отправка невозможна — у контакта нет nodeId"); return false }
        if (radio.state.value !is RadioState.Ready) { fail("отправка невозможна — нода не подключена"); return false }
        val cipher = keys.cipherFor(contact.localId) ?: run { fail("отправка невозможна — нет ключа пары"); return false }
        try {
            frames.forEachIndexed { i, frame ->
                if (i > 0 && interFrameDelayMs > 0) delay(interFrameDelayMs)
                val sealed = cipher.seal(frame.type, frame.inner, EPOCH)
                val result = radio.send(nodeId, sealed)
                if (result !is RadioSendResult.Accepted) { fail("нода не приняла кадр ${i + 1}/${frames.size} (${result::class.simpleName})"); return false }
                note("LoRa: кадр ${i + 1}/${frames.size} отправлен")
            }
            note("LoRa: отправлено кадров: ${frames.size}")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("ошибка отправки: ${e.javaClass.simpleName}")
            return false
        } finally {
            cipher.wipe()
        }
    }

    override fun incomingPackets(): Flow<Pair<ByteArray, ByteArray>> =
        radio.incoming.mapNotNull { packet ->
            try {
                handle(packet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note("LoRa: ошибка разбора входящего кадра: ${e.javaClass.simpleName}")
                null
            }
        }
            .onStart { note("LoRa: приём входящих подписан") }
            .onCompletion { e -> note("LoRa: приём входящих завершён" + (e?.let { ": ${it.javaClass.simpleName}" } ?: "")) }

    private suspend fun handle(packet: RadioPacket): Pair<ByteArray, ByteArray>? {
        reassembler.sweep() // просроченные неполные группы выбрасываем (и логируем) при любом входящем кадре
        val frame = packet.payload
        note("LoRa: принят кадр от ${packet.fromNodeId}, ${frame.size} Б")
        if (frame.size < LoraFrame.OVERHEAD) { note("LoRa: кадр короче минимального — отброшен"); return null }
        val nonce = frame.copyOfRange(LoraFrame.HEADER_SIZE, LoraFrame.HEADER_SIZE + LoraFrame.NONCE_SIZE)

        val candidates = directory.contacts().filter { keys.hasPairing(it.localId) }
            .sortedByDescending { it.nodeId == packet.fromNodeId }
        for (contact in candidates) {
            val cipher = keys.cipherFor(contact.localId) ?: continue
            val opened = try { cipher.open(frame) } finally { cipher.wipe() }
            if (opened == null) continue
            note("LoRa: кадр открыт ключом существующей пары")
            // Дубль (ретрансляция Meshtastic) отбрасываем только ПОСЛЕ проверки тега: подделка не может «занять» чужой nonce.
            if (!recentFrames.markSeen(contact.localId, nonce)) return null
            return deliver(contact, opened.type, opened.plaintext)
        }
        note("LoRa: ни одна из пар (${candidates.size}) кадр не открыла; проверяю ожидающие приглашения (${keys.pendingIds().size})")
        return acceptHelloFromPending(frame, nonce)
    }

    private suspend fun deliver(contact: Contact, type: Int, inner: ByteArray): Pair<ByteArray, ByteArray>? =
        when (val decoded = envelope.decode(type, inner)) {
            is LoraDecoded.Message -> contact.publicKey to decoded.message.encode()
            is LoraDecoded.Fragment -> reassembler.offer(contact.localId, decoded)
                ?.let { envelope.assemble(it) }
                ?.let { contact.publicKey to it.encode() }
            is LoraDecoded.Hello -> {
                // «Привет» с nodeId НАШЕЙ ноды — это эхо нашего же «привета» (или повтор записанного кадра): собеседник не может
                // жить на нашей ноде. Привязка к ней перенаправила бы все исходящие сообщения контакту самим себе.
                val ownNodeId = (radio.state.value as? RadioState.Ready)?.ownNodeId
                if (decoded.nodeId == ownNodeId) {
                    note("LoRa: «привет» с nodeId нашей же ноды проигнорирован")
                } else if (decoded.nodeId != contact.nodeId) {
                    directory.bindNode(contact.localId, decoded.nodeId)
                }
                null
            }
            null -> null
        }

    /** Первый кадр от собеседника, отсканировавшего наш QR: создаём контакт и закрепляем секрет за ним. */
    private suspend fun acceptHelloFromPending(frame: ByteArray, nonce: ByteArray): Pair<ByteArray, ByteArray>? {
        val match = keys.openFromPending(frame) ?: run { note("LoRa: ожидающие приглашения кадр не открыли (чужой кадр или приглашение уже использовано)"); return null }
        if (!recentFrames.markSeen("pending:" + match.inviteId, nonce)) { note("LoRa: повтор уже принятого «привет» — отброшен"); return null }
        val hello = envelope.decode(match.opened.type, match.opened.plaintext) as? LoraDecoded.Hello ?: run { note("LoRa: кадр открыт, но это не «привет»"); return null }
        val identity = keys.pendingIdentity(match.inviteId) ?: run { note("LoRa: нет идентификатора ожидающего приглашения"); return null }
        try {
            val contact = directory.createContactFromHello(hello.name, hello.nodeId, identity)
            keys.promotePending(match.inviteId, contact.localId)
            note("LoRa: «привет» принят — контакт создан")
        } finally {
            identity.fill(0)
        }
        return null
    }

    companion object {
        const val DEFAULT_INTER_FRAME_DELAY_MS = 2_000L

        /** Эпоха ключей: в v1 всегда 0 (храповик — вторая версия протокола). */
        private const val EPOCH = 0
    }
}
