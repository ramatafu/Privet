package com.ramka.domain.lora

/**
 * Лимиты LoRa-канала (LORA_PROTOCOL.md §1, §3, §5). Размер кадра зависит от прошивки Meshtastic, поэтому это параметры, а не
 * «зашитые» числа: [maxFrameBytes] уточняется замером на Heltec V3 (до замера — консервативные 200; `Data.payload` ≤ 233).
 *
 * @param maxFrameBytes максимум байт в одном `Data.payload` (весь кадр: заголовок, nonce, шифртекст, тег)
 * @param frameOverheadBytes накладные расходы шифрованного кадра (`1 + 1 + 24 + 16 = 42`, сверяется тестом с `LoraFrame.OVERHEAD`)
 * @param maxFragments максимум кадров на одно сообщение (формат допускает до 16)
 */
data class LoraLimits(
    val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    val frameOverheadBytes: Int = FRAME_OVERHEAD_BYTES,
    val maxFragments: Int = DEFAULT_MAX_FRAGMENTS
) {
    init {
        require(maxFragments in 1..MAX_FRAGMENTS_IN_FORMAT) { "maxFragments должен быть в 1..16" }
        require(maxInnerBytes >= MIN_INNER_BYTES) { "Кадр слишком мал для заголовков" }
    }

    /** Сколько байт открытого текста помещается в один кадр. */
    val maxInnerBytes: Int get() = maxFrameBytes - frameOverheadBytes

    /** Байт текста в одиночном сообщении: внутренний вид `[kind 1][messageId 16][текст]`. */
    val singleTextCapacity: Int get() = maxInnerBytes - SINGLE_HEADER_BYTES

    /** Байт потока (`messageId 16 ‖ текст`) в одном фрагменте: `[kind 1][group 4][idx|total 1][данные]`. */
    val fragmentChunkCapacity: Int get() = maxInnerBytes - FRAGMENT_HEADER_BYTES

    /** Максимум байт UTF-8 в тексте одного сообщения (с учётом фрагментации). Длиннее — отказ. */
    val maxTextBytes: Int get() = maxOf(singleTextCapacity, maxFragments * fragmentChunkCapacity - MESSAGE_ID_BYTES)

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES = 200
        const val FRAME_OVERHEAD_BYTES = 42
        /** 6 кадров по 152 Б данных: до 896 Б текста (≈ 440 символов кириллицы). Каждый кадр — отдельная передача в эфире, поэтому предел конечен. */
        const val DEFAULT_MAX_FRAGMENTS = 6
        const val MAX_FRAGMENTS_IN_FORMAT = 16

        const val MESSAGE_ID_BYTES = 16
        const val SINGLE_HEADER_BYTES = 1 + MESSAGE_ID_BYTES
        const val FRAGMENT_HEADER_BYTES = 1 + 4 + 1
        private const val MIN_INNER_BYTES = 32
    }
}
