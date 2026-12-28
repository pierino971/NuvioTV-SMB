package com.nuvio.tv.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HdmiCecControllerTest {

    @Test
    fun `formats exact one-time adb grant command`() {
        assertEquals(
            "adb shell pm grant com.nuvio.tv android.permission.WRITE_SECURE_SETTINGS",
            HdmiCecController.adbGrantCommand("com.nuvio.tv")
        )
    }

    @Test
    fun `interprets raw global setting values`() {
        assertEquals(true, HdmiCecController.interpretSettingValue(1))
        assertEquals(false, HdmiCecController.interpretSettingValue(0))
        assertNull(HdmiCecController.interpretSettingValue(-1))
    }

    @Test
    fun `chooses secure_settings over root over needs_permission`() {
        assertEquals("secure_settings", HdmiCecController.decideToggleStrategy(true, true))
        assertEquals("secure_settings", HdmiCecController.decideToggleStrategy(true, false))
        assertEquals("root", HdmiCecController.decideToggleStrategy(false, true))
        assertEquals("needs_permission", HdmiCecController.decideToggleStrategy(false, false))
    }

    @Test
    fun `combines all three global settings writes into one su command when enabling`() {
        val enableCmd = HdmiCecController.buildSuCommand(true)
        assertTrue(enableCmd.contains("settings put global hdmi_control_enabled 1"))
        assertTrue(enableCmd.contains("settings put global hdmi_control_auto_wakeup_enabled 1"))
        assertTrue(enableCmd.contains("settings put global hdmi_control_auto_device_off_enabled 1"))

        val disableCmd = HdmiCecController.buildSuCommand(false)
        assertEquals("settings put global hdmi_control_enabled 0", disableCmd)
        assertFalse(disableCmd.contains("auto_wakeup"))
    }
}
