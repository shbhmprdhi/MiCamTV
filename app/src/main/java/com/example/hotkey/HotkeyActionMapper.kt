package com.example.hotkey

/**
 * Global remote actions mapped from the 4 color buttons on TCL Q6C/C6K (BT_RC833A_B4).
 */
enum class HotkeyAction {
    OPEN_SPOTLIGHT,
    PIP_GROUND,
    PIP_MAIN,
    STOP_ALL,
}

/**
 * Named camera targets for direct 360p Picture-in-Picture launch.
 */
enum class PipCameraTarget {
    GROUND,
    MAIN,
}

/**
 * Pure-Kotlin key mapper and camera target resolver (zero Android imports for pure-JVM tests).
 *
 * Verified from /system/usr/keylayout/Vendor_0417_Product_0304.kl (BT_RC833A_B4):
 * - Red    : KEYCODE_PROG_RED    (183) / scanCode 398 -> STOP_ALL
 * - Green  : KEYCODE_PROG_GREEN  (184) / scanCode 399 -> PIP_GROUND
 * - Yellow : KEYCODE_PROG_YELLOW (185) / scanCode 400 -> PIP_MAIN
 * - Blue   : KEYCODE_PROG_BLUE   (186) / scanCode 401 -> OPEN_SPOTLIGHT
 */
object HotkeyActionMapper {
    const val EXTRA_HOTKEY_ACTION = "com.example.hotkey.ACTION"

    // Matches android.view.KeyEvent constants without importing Android SDK classes.
    const val KEY_ACTION_DOWN = 0
    const val KEY_ACTION_UP = 1

    const val KEYCODE_PROG_RED = 183
    const val KEYCODE_PROG_GREEN = 184
    const val KEYCODE_PROG_YELLOW = 185
    const val KEYCODE_PROG_BLUE = 186

    const val SCANCODE_RED = 398
    const val SCANCODE_GREEN = 399
    const val SCANCODE_YELLOW = 400
    const val SCANCODE_BLUE = 401

    fun mapKey(keyCode: Int, scanCode: Int): HotkeyAction? = when {
        keyCode == KEYCODE_PROG_BLUE || scanCode == SCANCODE_BLUE -> HotkeyAction.OPEN_SPOTLIGHT
        keyCode == KEYCODE_PROG_GREEN || scanCode == SCANCODE_GREEN -> HotkeyAction.PIP_GROUND
        keyCode == KEYCODE_PROG_YELLOW || scanCode == SCANCODE_YELLOW -> HotkeyAction.PIP_MAIN
        keyCode == KEYCODE_PROG_RED || scanCode == SCANCODE_RED -> HotkeyAction.STOP_ALL
        else -> null
    }

    /**
     * Fires an action strictly once on the initial ACTION_DOWN event (never on repeats or ACTION_UP).
     */
    fun shouldTriggerAction(
        eventAction: Int,
        repeatCount: Int,
        mappedAction: HotkeyAction?,
    ): Boolean = mappedAction != null && eventAction == KEY_ACTION_DOWN && repeatCount == 0

    /**
     * Strictly parses an intent extra string against known HotkeyAction enum entries.
     */
    fun parseAction(raw: String?): HotkeyAction? {
        if (raw.isNullOrBlank()) return null
        return HotkeyAction.entries.firstOrNull { it.name == raw }
    }

    /**
     * Resolves camera index for Ground Floor or Main Floor:
     * - Empty list -> null
     * - Single camera -> 0
     * - Case-insensitive "ground" / "main" name match
     * - Fallback index 0 (Ground) / 1 (Main)
     */
    fun resolveCameraTargetIndex(names: List<String>, target: PipCameraTarget): Int? {
        if (names.isEmpty()) return null
        if (names.size == 1) return 0

        val keyword = when (target) {
            PipCameraTarget.GROUND -> "ground"
            PipCameraTarget.MAIN -> "main"
        }
        val matched = names.indexOfFirst { it.contains(keyword, ignoreCase = true) }
        if (matched >= 0) return matched

        return when (target) {
            PipCameraTarget.GROUND -> 0
            PipCameraTarget.MAIN -> 1.coerceAtMost(names.lastIndex)
        }
    }
}
