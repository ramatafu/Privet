package com.ramka.app.ble.direct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Разрешения прямого BLE телефон ↔ телефон. В отличие от связи с нодой (`BlePermissions`: SCAN + CONNECT) нужна ещё реклама: на API 31+
 * SCAN + CONNECT + ADVERTISE; раньше — геолокация (без неё система не отдаёт результаты сканирования). Отдельный объект, чтобы не менять `BlePermissions`.
 */
object DirectBlePermissions {
    fun required(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun missing(context: Context): List<String> =
        required().filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

    fun hasAll(context: Context): Boolean = missing(context).isEmpty()
}
