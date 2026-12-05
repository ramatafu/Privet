package com.ramka.app.ble

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test fun `succeeds on the first attempt without waiting`() = runBlocking {
        var attempts = 0
        val started = System.currentTimeMillis()
        assertTrue(ReconnectPolicy(3, 400).run { attempts++; true })
        assertEquals(1, attempts)
        assertTrue(System.currentTimeMillis() - started < 300)
    }

    @Test fun `retries up to three times and then gives up`() = runBlocking {
        val seen = mutableListOf<Int>()
        var attempts = 0
        assertFalse(ReconnectPolicy(3, 10).run(onAttempt = { seen += it }) { attempts++; false })
        assertEquals(3, attempts)
        assertEquals(listOf(1, 2, 3), seen)
    }

    @Test fun `succeeds on a later attempt`() = runBlocking {
        var attempts = 0
        assertTrue(ReconnectPolicy(3, 10).run { ++attempts == 3 })
        assertEquals(3, attempts)
    }

    @Test fun `waits the configured delay between attempts`() = runBlocking {
        val started = System.currentTimeMillis()
        ReconnectPolicy(3, 120).run { false }
        assertTrue("две паузы по 120 мс", System.currentTimeMillis() - started >= 220)
    }

    @Test fun `does not retry when the failure needs the user (wrong PIN)`() = runBlocking {
        var attempts = 0
        var failure: BleError? = null
        val ok = ReconnectPolicy(3, 10).run(giveUp = { failure?.needsUserAction == true }) { attempts++; failure = BleError.PAIRING_FAILED; false }
        assertFalse(ok)
        assertEquals(1, attempts)
    }

    @Test fun `default policy is three attempts five seconds apart`() {
        val p = ReconnectPolicy()
        assertEquals(3, p.maxAttempts)
        assertEquals(5_000L, p.delayMs)
    }
}
