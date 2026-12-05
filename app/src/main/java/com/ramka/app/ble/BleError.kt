package com.ramka.app.ble

/** Ошибки BLE-слоя с текстами для пользователя. */
enum class BleError(val message: String) {
    UNSUPPORTED("На этом устройстве нет Bluetooth LE."),
    BLUETOOTH_OFF("Включите Bluetooth."),
    PERMISSION("Нужно разрешение на Bluetooth. Разрешите доступ и повторите."),
    NO_NODES("Ноды Meshtastic не найдены. Убедитесь, что нода включена и рядом."),
    SCAN_FAILED("Не удалось начать сканирование Bluetooth. Попробуйте ещё раз."),
    PAIRING_FAILED("Неверный PIN. Проверьте код на экране ноды."),
    NOT_MESHTASTIC("Это устройство не похоже на ноду Meshtastic (нет нужных характеристик)."),
    CONNECT_FAILED("Не удалось подключиться к ноде."),
    CONNECTION_LOST("Связь с нодой потеряна, переподключиться не удалось.");

    /** Повторные попытки с этой ошибкой бессмысленны: нужно действие пользователя (PIN, Bluetooth, разрешение). */
    val needsUserAction: Boolean
        get() = this == PAIRING_FAILED || this == BLUETOOTH_OFF || this == PERMISSION || this == NOT_MESHTASTIC || this == UNSUPPORTED
}
