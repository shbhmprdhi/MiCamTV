package com.example.hotkey

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.example.MainActivity
import com.example.security.MicamTrace

/**
 * Global TCL BT_RC833A_B4 4-button hotkey AccessibilityService.
 *
 * - canRetrieveWindowContent="false" (never reads screen content)
 * - Returns false immediately for all unmapped keys (including KEYCODE_BACK) so D-pad, Back,
 *   Home, Volume, and streaming apps behave identically.
 * - Holds zero network sockets, decoders, or background loops.
 */
class RemoteHotkeyService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        MicamTrace.logHotkey("service_connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        MicamTrace.logHotkey("service_unbind")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: zero screen reading.
    }

    override fun onInterrupt() {
        MicamTrace.logHotkey("service_interrupt")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val hotkey = HotkeyActionMapper.mapKey(event.keyCode, event.scanCode) ?: return false

        // Consume both ACTION_DOWN (including repeats) and ACTION_UP for the 4 mapped buttons,
        // firing each action strictly once on the initial ACTION_DOWN.
        if (!HotkeyActionMapper.shouldTriggerAction(event.action, event.repeatCount, hotkey)) {
            return true
        }

        Log.d(TAG, "action=${hotkey.name} key=${event.keyCode} scan=${event.scanCode}")
        MicamTrace.logHotkey("key_action", "action=${hotkey.name} key=${event.keyCode} scan=${event.scanCode}")

        try {
            when (hotkey) {
                HotkeyAction.STOP_ALL -> {
                    HotkeyController.stopAllAndCloseUi(context = this)
                }
                HotkeyAction.OPEN_SPOTLIGHT -> {
                    // If currently in PiP, launching MainActivity with SINGLE_TOP/CLEAR_TOP
                    // smoothly expands the PiP window back to fullscreen Spotlight.
                    if (HotkeyController.isActivityInPip || !HotkeyController.dispatchActionIfActive(hotkey)) {
                        launchMainActivity(hotkey)
                    }
                }
                HotkeyAction.PIP_GROUND,
                HotkeyAction.PIP_MAIN,
                -> {
                    if (!HotkeyController.dispatchActionIfActive(hotkey)) {
                        launchMainActivity(hotkey)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Hotkey dispatch error: ${t.javaClass.simpleName}")
        }
        return true
    }

    private fun launchMainActivity(action: HotkeyAction) {
        HotkeyController.setPendingAction(action)
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            putExtra(HotkeyActionMapper.EXTRA_HOTKEY_ACTION, action.name)
        }
        runCatching { startActivity(intent) }
    }

    companion object {
        private const val TAG = "MiCamHotkey"
    }
}
