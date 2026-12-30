package com.example

import com.example.hotkey.HotkeyAction
import com.example.hotkey.HotkeyActionMapper
import com.example.hotkey.PipCameraTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HotkeyActionMapperTest {

    @Test
    fun mapKey_mapsAllFourTclColorKeyCodesAndScanCodes() {
        // Keycode-only match
        assertEquals(HotkeyAction.STOP_ALL, HotkeyActionMapper.mapKey(183, 0))
        assertEquals(HotkeyAction.PIP_GROUND, HotkeyActionMapper.mapKey(184, 0))
        assertEquals(HotkeyAction.PIP_MAIN, HotkeyActionMapper.mapKey(185, 0))
        assertEquals(HotkeyAction.OPEN_SPOTLIGHT, HotkeyActionMapper.mapKey(186, 0))

        // ScanCode-only match (BT_RC833A_B4 keylayout)
        assertEquals(HotkeyAction.STOP_ALL, HotkeyActionMapper.mapKey(0, 398))
        assertEquals(HotkeyAction.PIP_GROUND, HotkeyActionMapper.mapKey(0, 399))
        assertEquals(HotkeyAction.PIP_MAIN, HotkeyActionMapper.mapKey(0, 400))
        assertEquals(HotkeyAction.OPEN_SPOTLIGHT, HotkeyActionMapper.mapKey(0, 401))

        // Both keyCode and scanCode match
        assertEquals(HotkeyAction.STOP_ALL, HotkeyActionMapper.mapKey(183, 398))
        assertEquals(HotkeyAction.PIP_GROUND, HotkeyActionMapper.mapKey(184, 399))
        assertEquals(HotkeyAction.PIP_MAIN, HotkeyActionMapper.mapKey(185, 400))
        assertEquals(HotkeyAction.OPEN_SPOTLIGHT, HotkeyActionMapper.mapKey(186, 401))
    }

    @Test
    fun mapKey_returnsNullForUnrelatedNavigationAndSystemKeys() {
        // DPAD_UP(19), DOWN(20), LEFT(21), RIGHT(22), CENTER(23), HOME(3), BACK(4), VOL_UP(24), VOL_DOWN(25), MUTE(164)
        val unrelatedKeyCodes = listOf(19, 20, 21, 22, 23, 3, 4, 24, 25, 164, 82, 66)
        for (code in unrelatedKeyCodes) {
            assertNull("Expected null for keyCode=$code", HotkeyActionMapper.mapKey(code, 0))
        }
    }

    @Test
    fun shouldTriggerAction_firesOnlyOnceOnInitialActionDown() {
        val action = HotkeyAction.PIP_GROUND
        assertTrue(HotkeyActionMapper.shouldTriggerAction(HotkeyActionMapper.KEY_ACTION_DOWN, 0, action))
        assertFalse(HotkeyActionMapper.shouldTriggerAction(HotkeyActionMapper.KEY_ACTION_DOWN, 1, action))
        assertFalse(HotkeyActionMapper.shouldTriggerAction(HotkeyActionMapper.KEY_ACTION_DOWN, 5, action))
        assertFalse(HotkeyActionMapper.shouldTriggerAction(HotkeyActionMapper.KEY_ACTION_UP, 0, action))
        assertFalse(HotkeyActionMapper.shouldTriggerAction(HotkeyActionMapper.KEY_ACTION_DOWN, 0, null))
    }

    @Test
    fun parseAction_validatesOnlyKnownEnumValues() {
        assertEquals(HotkeyAction.OPEN_SPOTLIGHT, HotkeyActionMapper.parseAction("OPEN_SPOTLIGHT"))
        assertEquals(HotkeyAction.PIP_GROUND, HotkeyActionMapper.parseAction("PIP_GROUND"))
        assertEquals(HotkeyAction.PIP_MAIN, HotkeyActionMapper.parseAction("PIP_MAIN"))
        assertEquals(HotkeyAction.STOP_ALL, HotkeyActionMapper.parseAction("STOP_ALL"))
        assertNull(HotkeyActionMapper.parseAction(null))
        assertNull(HotkeyActionMapper.parseAction(""))
        assertNull(HotkeyActionMapper.parseAction("UNKNOWN_ACTION"))
    }

    @Test
    fun resolveCameraTargetIndex_handlesNormalReversedMixedCaseFallbackSingleAndEmpty() {
        // Normal order
        val normal = listOf("Ground Floor", "Main Floor")
        assertEquals(0, HotkeyActionMapper.resolveCameraTargetIndex(normal, PipCameraTarget.GROUND))
        assertEquals(1, HotkeyActionMapper.resolveCameraTargetIndex(normal, PipCameraTarget.MAIN))

        // Reversed order + mixed case
        val reversed = listOf("MAIN HALL", "gRoUnD gate")
        assertEquals(1, HotkeyActionMapper.resolveCameraTargetIndex(reversed, PipCameraTarget.GROUND))
        assertEquals(0, HotkeyActionMapper.resolveCameraTargetIndex(reversed, PipCameraTarget.MAIN))

        // Fallback indices when names don't contain keywords
        val generic = listOf("Porch Cam", "Living Room")
        assertEquals(0, HotkeyActionMapper.resolveCameraTargetIndex(generic, PipCameraTarget.GROUND))
        assertEquals(1, HotkeyActionMapper.resolveCameraTargetIndex(generic, PipCameraTarget.MAIN))

        // Single camera always maps to 0
        val single = listOf("Front Cam")
        assertEquals(0, HotkeyActionMapper.resolveCameraTargetIndex(single, PipCameraTarget.GROUND))
        assertEquals(0, HotkeyActionMapper.resolveCameraTargetIndex(single, PipCameraTarget.MAIN))

        // Empty list returns null
        assertNull(HotkeyActionMapper.resolveCameraTargetIndex(emptyList(), PipCameraTarget.GROUND))
        assertNull(HotkeyActionMapper.resolveCameraTargetIndex(emptyList(), PipCameraTarget.MAIN))
    }
}
