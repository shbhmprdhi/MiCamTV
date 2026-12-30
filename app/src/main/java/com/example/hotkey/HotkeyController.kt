package com.example.hotkey

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.lang.ref.WeakReference

/**
 * Lightweight in-process bridge between RemoteHotkeyService, MainActivity, and active streams.
 * Holds zero sockets, decoders, or BroadcastReceivers, and uses WeakReferences so destroyed
 * Activities are never retained.
 */
object HotkeyController {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activityActionRef: WeakReference<(HotkeyAction) -> Unit>? = null

    @Volatile
    private var activityCloseRef: WeakReference<() -> Unit>? = null

    @Volatile
    private var processStopRef: WeakReference<() -> Unit>? = null

    @Volatile
    var isActivityInPip: Boolean = false
        private set

    @Volatile
    private var isActivityVisibleOrPip: Boolean = false

    fun attachActivity(
        inPip: Boolean,
        onAction: (HotkeyAction) -> Unit,
        onCloseUi: () -> Unit,
    ) {
        isActivityInPip = inPip
        activityActionRef = WeakReference(onAction)
        activityCloseRef = WeakReference(onCloseUi)
    }

    fun updateActivityVisibility(visibleOrPip: Boolean, inPip: Boolean) {
        isActivityVisibleOrPip = visibleOrPip
        isActivityInPip = inPip
    }

    fun updatePipState(inPip: Boolean) {
        isActivityInPip = inPip
        if (inPip) {
            isActivityVisibleOrPip = true
        }
    }

    fun detachActivity() {
        isActivityVisibleOrPip = false
        isActivityInPip = false
        activityActionRef = null
        activityCloseRef = null
    }

    fun registerProcessStopCallback(onStopAll: () -> Unit) {
        processStopRef = WeakReference(onStopAll)
    }

    fun clearProcessStopCallback() {
        processStopRef = null
    }

    /**
     * Dispatches a hotkey directly to the active MainActivity on the main thread
     * ONLY when it is currently visible (started/resumed) or in PiP.
     * Returns false when closed or backgrounded (caller should launch MainActivity).
     */
    fun dispatchActionIfActive(action: HotkeyAction): Boolean {
        if (!isActivityVisibleOrPip) return false
        val handler = activityActionRef?.get() ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            handler(action)
        } else {
            mainHandler.post { activityActionRef?.get()?.invoke(action) }
        }
        return true
    }

    /**
     * Immediately stops all active camera streams/sockets/codecs in-process and closes
     * MainActivity's task if open or in PiP. Never launches an Activity and never kills the
     * process (keeping RemoteHotkeyService bound for future button presses).
     */
    fun stopAllAndCloseUi() {
        val stopStreams = processStopRef?.get()
        val closeUi = activityCloseRef?.get()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopStreams?.invoke()
            closeUi?.invoke()
        } else {
            mainHandler.post {
                processStopRef?.get()?.invoke()
                activityCloseRef?.get()?.invoke()
            }
        }
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val targetPackage = context.packageName
        val targetClass = RemoteHotkeyService::class.java.name
        manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { info ->
                val svc = info.resolveInfo?.serviceInfo ?: return@any false
                svc.packageName == targetPackage && svc.name == targetClass
            }
    }.getOrDefault(false)

    fun buildAccessibilitySettingsIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
