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
import kotlinx.coroutines.flow.mapNotNull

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

    override suspend fun sendEncryptedPacket(contact: Contact, packet: ByteArray): Boolean {
        val frames = when (val encoded = envelope.encode(packet)) {
            is LoraEncodeResult.Ok -> encoded.frames
            is LoraEncodeResult.Unsupported -> { log("LoRa: пакет не передаётся (${encoded.reason})"); return false }
            is LoraEncodeResult.TooLong -> { log("LoRa: текст ${encoded.textBytes} Б длиннее лимита ${encoded.maxTextBytes} Б"); return false }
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
        val nodeId = contact.nodeId ?: return false
        if (radio.state.value !is RadioState.Ready) return false
        val cipher = keys.cipherFor(contact.localId) ?: return false
        try {
            frames.forEachIndexed { i, frame ->
                if (i > 0 && interFrameDelayMs > 0) delay(interFrameDelayMs)
                val sealed = cipher.seal(frame.type, frame.inner, EPOCH)
                if (radio.send(nodeId, sealed) !is RadioSendResult.Accepted) return false
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("LoRa: ошибка отправки: ${e.javaClass.simpleName}")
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
                log("LoRa: ошибка разбора входящего кадра: ${e.javaClass.simpleName}")
                null
            }
        }

    private suspend fun handle(packet: RadioPacket): Pair<ByteArray, ByteArray>? {
        val frame = packet.payload
        if (frame.size < LoraFrame.OVERHEAD) return null
        val nonce = frame.copyOfRange(LoraFrame.HEADER_SIZE, LoraFrame.HEADER_SIZE + LoraFrame.NONCE_SIZE)

        val candidates = directory.contacts().filter { keys.hasPairing(it.localId) }
            .sortedByDescending { it.nodeId == packet.fromNodeId }
        for (contact in candidates) {
            val cipher = keys.cipherFor(contact.localId) ?: continue
            val opened = try { cipher.open(frame) } finally { cipher.wipe() }
            if (opened == null) continue
            // Дубль (ретрансляция Meshtastic) отбрасываем только ПОСЛЕ проверки тега: подделка не может «занять» чужой nonce.
            if (!recentFrames.markSeen(contact.localId, nonce)) return null
            return deliver(contact, opened.type, opened.plaintext)
        }
        return acceptHelloFromPending(frame, nonce)
    }

    private suspend fun deliver(contact: Contact, type: Int, inner: ByteArray): Pair<ByteArray, ByteArray>? =
        when (val decoded = envelope.decode(type, inner)) {
            is LoraDecoded.Message -> contact.publicKey to decoded.message.encode()
            is LoraDecoded.Fragment -> reassembler.offer(contact.localId, decoded)
                ?.let { envelope.assemble(it) }
                ?.let { contact.publicKey to it.encode() }
            is LoraDecoded.Hello -> {
                if (decoded.nodeId != contact.nodeId) directory.bindNode(contact.localId, decoded.nodeId)
                null
            }
            null -> null
        }

    /** Первый кадр от собеседника, отсканировавшего наш QR: создаём контакт и закрепляем секрет за ним. */
    private suspend fun acceptHelloFromPending(frame: ByteArray, nonce: ByteArray): Pair<ByteArray, ByteArray>? {
        val match = keys.openFromPending(frame) ?: return null
        if (!recentFrames.markSeen("pending:" + match.inviteId, nonce)) return null
        val hello = envelope.decode(match.opened.type, match.opened.plaintext) as? LoraDecoded.Hello ?: return null
        val identity = keys.pendingIdentity(match.inviteId) ?: return null
        try {
            val contact = directory.createContactFromHello(hello.name, hello.nodeId, identity)
            keys.promotePending(match.inviteId, contact.localId)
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
