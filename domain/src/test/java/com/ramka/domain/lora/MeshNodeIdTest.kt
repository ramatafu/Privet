package com.ramka.domain.lora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshNodeIdTest {
    @Test fun `valid and invalid ids`() {
        assertTrue(MeshNodeId.isValid("!a1b2c3d4"))
        assertFalse(MeshNodeId.isValid("a1b2c3d4"))
        assertFalse(MeshNodeId.isValid("!A1B2C3D4"))
        assertFalse(MeshNodeId.isValid("!a1b2c3"))
        assertFalse(MeshNodeId.isValid("!a1b2c3d4e"))
        assertFalse(MeshNodeId.isValid("!g1b2c3d4"))
    }

    @Test fun `parse and format are inverse, including the sign bit`() {
        assertEquals(0xa1b2c3d4.toInt(), MeshNodeId.parse("!a1b2c3d4"))
        assertEquals("!a1b2c3d4", MeshNodeId.format(0xa1b2c3d4.toInt()))
        assertEquals("!00000001", MeshNodeId.format(1))
        assertNull(MeshNodeId.parse("bad"))
    }

    @Test fun `normalize accepts user input`() {
        assertEquals("!a1b2c3d4", MeshNodeId.normalize("  !A1B2C3D4 "))
        assertNull(MeshNodeId.normalize("xyz"))
    }
}
