package com.ramka.domain.model

/**
 * Почему отправка не удалась. [permanent] — повтор не поможет (сообщение слишком длинное, такой тип не передаётся по каналу):
 * очередь не тратит попытки, а сразу помечает сообщение как не доставленное. Только для диагностики; в сеть не передаётся.
 */
data class DeliveryFailure(val reason: String, val permanent: Boolean = false)
