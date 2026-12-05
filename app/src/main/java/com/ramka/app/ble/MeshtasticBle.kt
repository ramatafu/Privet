package com.ramka.app.ble

import java.util.UUID

/**
 * GATT-профиль ноды Meshtastic. UUID сверены с официальным клиентом (`meshtastic/python`, `ble_interface.py`) и прошивкой
 * (`src/nimble/NimbleBluetooth.cpp`): ToRadio — только WRITE, FromRadio — только READ, FromNum — NOTIFY|READ.
 *
 * Обмен: каждая запись в ToRadio — ОДНО целое сообщение `ToRadio` (его нельзя резать на куски: нода разбирает protobuf по записи);
 * FromRadio читают повторно после уведомления FromNum, пока не вернётся пустой ответ.
 */
object MeshtasticBle {
    val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    val TO_RADIO: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    val FROM_RADIO: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    val FROM_NUM: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")

    /** Client Characteristic Configuration Descriptor — включение уведомлений. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Максимальный размер сообщения Meshtastic; MTU запрашиваем под него, чтобы запись не дробилась на уровне ATT. */
    const val MTU = 512
}
