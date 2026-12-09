package com.ramka.network.ble

import com.ramka.crypto.keys.KeyManager
import com.ramka.crypto.noise.IkHandshake
import com.ramka.crypto.padding.FramePadding
import com.ramka.crypto.ratchet.SessionCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Постоянная защищённая сессия поверх одного BLE-соединения ([BlePipe]). Рукопожатие — то же Noise IK, что и у LAN (`IkHandshake`,
 * взаимная аутентификация по ключам контактов), но в отличие от LAN соединение живёт долго и несёт много сообщений в обе стороны:
 * после рукопожатия данные идут как `[0x04][счётчик 8][шифртекст]` с защитой от повтора (`SessionCipher.decryptIfFresh`) и тем же
 * выравниванием размера (`FramePadding`), что и в LAN. Сообщение режется на кадры GATT ([BleFrames]).
 *
 * Типы сообщений: 0x01 M1, 0x02 M2, 0x03 M3 (рукопожатие), 0x04 данные. Любая ошибка (чужой ключ, подделка, повтор, неверный размер) закрывает сессию.
 */
class SecureBleSession(
    private val pipe: BlePipe,
    private val scope: CoroutineScope,
    private val keyManager: KeyManager,
    private val note: (String) -> Unit = {}
) {
    private val reassembler = BleFrames.Reassembler()
    private val inbox = Channel<ByteArray>(Channel.UNLIMITED)
    private val sendLock = Mutex()
    private var seq = 0
    private var cipher: SessionCipher? = null
    private val closed = CompletableDeferred<Unit>()

    /** Расшифрованные пакеты от собеседника (после рукопожатия). */
    val data = Channel<ByteArray>(Channel.UNLIMITED)

    /** Статический ключ собеседника — известен после успешного рукопожатия. */
    @Volatile var remoteStatic: ByteArray? = null; private set
    /** Статический ключ того, кто начал рукопожатие (нужен, чтобы выбрать одну из двух одновременных сессий). */
    @Volatile var initiatorStatic: ByteArray? = null; private set
    val remoteId: String get() = pipe.remoteId
    val isOpen: Boolean get() = !closed.isCompleted && pipe.isOpen

    init {
        pipe.incoming
            .onEach { chunk -> reassembler.feed(chunk)?.let { inbox.trySend(it) } }
            .onCompletion { close() }
            .launchIn(scope)
    }

    suspend fun awaitClosed() = closed.await()

    fun close() {
        if (closed.isCompleted) return
        runCatching { pipe.close() }
        cipher?.wipe(); cipher = null
        inbox.close(); data.close()
        closed.complete(Unit)
    }

    /** Мы подключились сами: знаем ключи контакта. `true` — сессия установлена. */
    suspend fun handshakeAsInitiator(localStatic: ByteArray, remoteStaticPublic: ByteArray, remoteSigningPublic: ByteArray, timeoutMs: Long): Boolean {
        val session = try { IkHandshake.startInitiator(keyManager, remoteStaticPublic) } catch (e: IllegalStateException) { note("некорректный ключ собеседника"); close(); return false }
        if (!sendMessage(M1, session.message1)) { close(); return false }
        val m2 = await(M2, timeoutMs) ?: run { note("нет ответа на рукопожатие"); close(); return false }
        val (m3, result) = session.consumeMessage2(m2, remoteSigningPublic, keyManager) ?: run { note("рукопожатие отклонено (ключ или подпись)"); close(); return false }
        if (!sendMessage(M3, m3)) { result.wipe(); close(); return false }
        cipher = SessionCipher(result.sendKey, result.recvKey)
        remoteStatic = remoteStaticPublic; initiatorStatic = localStatic
        startReading()
        return true
    }

    /** К нам подключились: собеседника ищем по ключу из M1 ([lookupSigning] вернёт подписной ключ контакта или `null` для чужого). */
    suspend fun handshakeAsResponder(lookupSigning: suspend (staticPublic: ByteArray) -> ByteArray?, timeoutMs: Long): Boolean {
        val m1 = await(M1, timeoutMs) ?: run { note("входящее подключение без рукопожатия"); close(); return false }
        val session = IkHandshake.startResponder(keyManager, m1) ?: run { note("входящее рукопожатие повреждено"); close(); return false }
        val signing = lookupSigning(session.remoteStaticPublic) ?: run { note("подключился не контакт — отклонено"); close(); return false }
        if (!sendMessage(M2, session.buildMessage2(keyManager))) { close(); return false }
        val m3 = await(M3, timeoutMs) ?: run { note("нет завершения рукопожатия"); close(); return false }
        val result = session.consumeMessage3(m3, signing, keyManager) ?: run { note("рукопожатие отклонено (подпись)"); close(); return false }
        cipher = SessionCipher(result.sendKey, result.recvKey)
        remoteStatic = session.remoteStaticPublic; initiatorStatic = session.remoteStaticPublic
        startReading()
        return true
    }

    /** Шифрует и отправляет пакет; `false` — сессия закрыта или не удалось записать. */
    suspend fun send(packet: ByteArray): Boolean {
        if (!isOpen) return false
        return sendLock.withLock {
            val c = cipher ?: return@withLock false
            val frame = c.encryptNext(FramePadding.pad(packet))
            sendMessageLocked(DATA, ByteArray(8) { i -> (frame.counter ushr (56 - 8 * i)).toByte() } + frame.ciphertext)
        }
    }

    private suspend fun sendMessage(type: Int, body: ByteArray): Boolean = sendLock.withLock { sendMessageLocked(type, body) }

    private suspend fun sendMessageLocked(type: Int, body: ByteArray): Boolean {
        val message = byteArrayOf(type.toByte()) + body
        val chunks = try { BleFrames.split(message, seq, pipe.maxChunk) } catch (e: IllegalArgumentException) { note(e.message ?: "слишком большое сообщение"); return false }
        seq = (seq + 1) and 0xFF
        for (c in chunks) if (!pipe.send(c)) { close(); return false }
        return true
    }

    private suspend fun await(type: Int, timeoutMs: Long): ByteArray? {
        val m = withTimeoutOrNull(timeoutMs) { inbox.receiveCatching().getOrNull() } ?: return null
        if (m.isEmpty() || (m[0].toInt() and 0xFF) != type) return null
        return m.copyOfRange(1, m.size)
    }

    private fun startReading() {
        scope.launch {
            try {
                while (true) {
                    val m = inbox.receiveCatching().getOrNull() ?: break
                    if (m.size < 1 + 8 + 16 || (m[0].toInt() and 0xFF) != DATA) { note("неожиданное сообщение — сессия закрыта"); break }
                    var counter = 0L
                    for (i in 0 until 8) counter = (counter shl 8) or (m[1 + i].toLong() and 0xFF)
                    val plain = cipher?.decryptIfFresh(counter, m.copyOfRange(9, m.size))
                    if (plain == null) { note("пакет не прошёл проверку (подделка или повтор) — сессия закрыта"); break }
                    val un = FramePadding.unpad(plain)
                    if (un == null) { note("повреждённый размер — сессия закрыта"); break }
                    if (un.flags and FramePadding.FLAG_COVER == 0) data.trySend(un.payload)
                }
            } catch (e: CancellationException) { throw e } finally { close() }
        }
    }

    private companion object {
        const val M1 = 0x01; const val M2 = 0x02; const val M3 = 0x03; const val DATA = 0x04
    }
}
