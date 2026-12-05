package com.ramka.app.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** UUID сверены с официальным клиентом meshtastic/python и прошивкой; тест не даёт им незаметно измениться. */
class MeshtasticBleTest {
    @Test fun `uuids match the official Meshtastic GATT profile`() {
        assertEquals("6ba1b218-15a8-461f-9fa8-5dcae273eafd", MeshtasticBle.SERVICE.toString())
        assertEquals("f75c76d2-129e-4dad-a1dd-7866124401e7", MeshtasticBle.TO_RADIO.toString())
        assertEquals("2c55e69e-4993-11ed-b878-0242ac120002", MeshtasticBle.FROM_RADIO.toString())
        assertEquals("ed9da18c-a800-4f66-a670-aa7547e34453", MeshtasticBle.FROM_NUM.toString())
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", MeshtasticBle.CCCD.toString())
        assertEquals(512, MeshtasticBle.MTU)
    }

    @Test fun `user-facing errors are the agreed texts`() {
        assertEquals("Ноды Meshtastic не найдены. Убедитесь, что нода включена и рядом.", BleError.NO_NODES.message)
        assertEquals("Неверный PIN. Проверьте код на экране ноды.", BleError.PAIRING_FAILED.message)
        assertEquals("Включите Bluetooth.", BleError.BLUETOOTH_OFF.message)
        assertTrue(BleError.PAIRING_FAILED.needsUserAction)
        assertTrue(!BleError.CONNECT_FAILED.needsUserAction)
    }
}
