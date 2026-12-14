package dev.miubridge.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayTargetTest {
    @Test
    fun defaultsToBackgroundDisplay() {
        assertFalse(PhoneController.parseDisplay(JSONObject()))
        assertFalse(PhoneController.parseDisplay(JSONObject().put("display", JSONObject.NULL)))
        assertFalse(PhoneController.parseDisplay(JSONObject().put("display", "")))
        assertFalse(PhoneController.parseDisplay(JSONObject().put("display", "background")))
        assertFalse(PhoneController.parseDisplay(JSONObject().put("display", "bg")))
        assertFalse(PhoneController.parseDisplay(JSONObject().put("display", "virtual")))
    }

    @Test
    fun acceptsMainForegroundAliases() {
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", "main")))
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", "MAIN")))
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", "foreground")))
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", "fg")))
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", "0")))
        assertTrue(PhoneController.parseDisplay(JSONObject().put("display", 0)))
    }

    @Test
    fun rejectsUnknownDisplayValues() {
        for (bad in listOf<Any>("secondary", "1", 1, 2, true)) {
            val threw = runCatching { PhoneController.parseDisplay(JSONObject().put("display", bad)) }.isFailure
            assertTrue("expected rejection for display=$bad", threw)
        }
    }

    @Test
    fun specsDeclareDisplayParamForAllDisplayCommands() {
        for (name in PhoneController.DISPLAY_COMMANDS) {
            val spec = PhoneSpecs.all[name] ?: error("missing spec $name")
            assertTrue("spec $name should declare optional display param", "display" in spec.optional)
        }
        assertEquals(10, PhoneController.DISPLAY_COMMANDS.size)
    }
}
