package com.example.hotkey

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import com.example.security.MicamTrace
import java.lang.ref.WeakReference

/**
 * Result of executing [HotkeyCoordinator.executeStopAll], useful for logging and unit tests.
 */
data class StopAllReport(
    val hadActivity: Boolean,
    val inPip: Boolean,
    val tasksFound: Int,
    val teardownExecuted: Boolean,
)

/**
 * Pure-Kotlin hotkey state & teardown coordinator (zero `android.*` dependencies so it is
 * directly unit-testable on the JVM without Robolectric).
 */
internal class HotkeyCoordinator {
    private val lock = Any()

    @Volatile
    private var activityOwnerRef: WeakReference<Any>? = null

    @Volatile
    private var activityActionRef: WeakReference<(HotkeyAction) -> Unit>? = null

    @Volatile
    private var activityCloseRef: WeakReference<() -> Unit>? = null

    @Volatile
    private var processStopOwnerRef: WeakReference<Any>? = null

    @Volatile
    private var processStopRef: WeakReference<() -> Unit>? = null

    @Volatile
    var isActivityInPip: Boolean = false
        private set

    @Volatile
    private var isActivityVisibleOrPip: Boolean = false

    @Volatile
    var pendingAction: HotkeyAction? = null
        private set

    private var needsStopTeardown: Boolean = false

    fun attachActivity(
        owner: Any,
        inPip: Boolean,
        onAction: (HotkeyAction) -> Unit,
        onCloseUi: () -> Unit,
    ) {
        synchronized(lock) {
            activityOwnerRef = WeakReference(owner)
            activityActionRef = WeakReference(onAction)
            activityCloseRef = WeakReference(onCloseUi)
            isActivityInPip = inPip
            needsStopTeardown = true
        }
    }

    fun updateActivityVisibility(owner: Any? = null, visibleOrPip: Boolean, inPip: Boolean) {
        synchronized(lock) {
            if (owner != null) {
                val currentOwner = activityOwnerRef?.get()
                if (currentOwner != null && currentOwner !== owner) return
            }
            isActivityVisibleOrPip = visibleOrPip
            isActivityInPip = inPip
            if (visibleOrPip || inPip) {
                needsStopTeardown = true
            }
        }
    }

    fun updatePipState(inPip: Boolean) {
        synchronized(lock) {
            isActivityInPip = inPip
            if (inPip) {
                isActivityVisibleOrPip = true
                needsStopTeardown = true
            }
        }
    }

    /**
     * Unregisters callbacks ONLY when [owner] matches the currently attached Activity instance,
     * preventing an old destroying instance from clearing a newer one.
     */
    fun detachActivity(owner: Any): Boolean {
        synchronized(lock) {
            val currentOwner = activityOwnerRef?.get()
            if (currentOwner !== owner) return false
            activityOwnerRef = null
            activityActionRef = null
            activityCloseRef = null
            isActivityVisibleOrPip = false
            isActivityInPip = false
            return true
        }
    }

    fun registerProcessStopCallback(owner: Any, onStopAll: () -> Unit) {
        synchronized(lock) {
            processStopOwnerRef = WeakReference(owner)
            processStopRef = WeakReference(onStopAll)
            needsStopTeardown = true
        }
    }

    fun clearProcessStopCallback(owner: Any): Boolean {
        synchronized(lock) {
            val currentOwner = processStopOwnerRef?.get()
            if (currentOwner !== owner) return false
            processStopOwnerRef = null
            processStopRef = null
            return true
        }
    }

    fun setPendingAction(action: HotkeyAction?) {
        synchronized(lock) {
            pendingAction = action
            if (action != null && action != HotkeyAction.STOP_ALL) {
                needsStopTeardown = true
            }
        }
    }

    fun clearPendingAction() {
        synchronized(lock) {
            pendingAction = null
        }
    }

    fun consumePendingAction(): HotkeyAction? = synchronized(lock) {
        val current = pendingAction
        pendingAction = null
        current
    }

    fun dispatchActionIfActive(
        action: HotkeyAction,
        runOnMain: (() -> Unit) -> Unit,
    ): Boolean {
        val handler: ((HotkeyAction) -> Unit)?
        synchronized(lock) {
            if (action != HotkeyAction.STOP_ALL) {
                needsStopTeardown = true
            }
            if (!isActivityVisibleOrPip) return false
            handler = activityActionRef?.get()
            if (handler == null) return false
        }
        runOnMain {
            val activeHandler = synchronized(lock) { activityActionRef?.get() }
            activeHandler?.invoke(action)
        }
        return true
    }

    /**
     * Executes STOP_ALL cleanly without killing the process:
     * 1. Clears any pending hotkey action so nothing relaunches or re-enters PiP.
     * 2. Runs stream/resource teardown at most once per active session (no duplicate teardown).
     * 3. Dispatches Activity dismissal + ActivityManager.appTasks cleanup on the main thread.
     */
    fun executeStopAll(
        runOnMain: (() -> Unit) -> Unit,
        finishAppTasks: () -> Int,
        logger: (String) -> Unit,
    ): StopAllReport {
        val hadActivity: Boolean
        val inPip: Boolean
        val shouldTeardown: Boolean
        val stopCallback: (() -> Unit)?
        val closeCallback: (() -> Unit)?

        synchronized(lock) {
            pendingAction = null
            closeCallback = activityCloseRef?.get()
            hadActivity = closeCallback != null
            inPip = isActivityInPip
            shouldTeardown = needsStopTeardown
            needsStopTeardown = false
            stopCallback = if (shouldTeardown) processStopRef?.get() else null
            // Mark UI inactive immediately so a rapid Blue/Green/Yellow press cold-starts cleanly.
            isActivityVisibleOrPip = false
            isActivityInPip = false
        }

        // Stop streams/codecs/sockets promptly.
        stopCallback?.invoke()

        var reportedTasks = 0
        runOnMain {
            runCatching { closeCallback?.invoke() }
            reportedTasks = runCatching { finishAppTasks() }.getOrDefault(0)
            logger("STOP_ALL: hadActivity=$hadActivity inPip=$inPip tasksFound=$reportedTasks")
        }

        return StopAllReport(
            hadActivity = hadActivity,
            inPip = inPip,
            tasksFound = reportedTasks,
            teardownExecuted = stopCallback != null,
        )
    }

    fun resetForTest() {
        synchronized(lock) {
            activityOwnerRef = null
            activityActionRef = null
            activityCloseRef = null
            processStopOwnerRef = null
            processStopRef = null
            isActivityInPip = false
            isActivityVisibleOrPip = false
            pendingAction = null
            needsStopTeardown = false
        }
    }
}

/**
 * Lightweight in-process bridge between RemoteHotkeyService, MainActivity, and active streams.
 * Holds zero sockets, decoders, or BroadcastReceivers, and uses WeakReferences + owner identity
 * checks so destroyed Activities are never retained and old instances never clear newer ones.
 */
object HotkeyController {
    private const val TAG = "MiCamHotkey"
    private val mainHandler = Handler(Looper.getMainLooper())
    internal val coordinator = HotkeyCoordinator()

    val isActivityInPip: Boolean
        get() = coordinator.isActivityInPip

    fun attachActivity(
        owner: Any,
        inPip: Boolean,
        onAction: (HotkeyAction) -> Unit,
        onCloseUi: () -> Unit,
    ) {
        coordinator.attachActivity(owner, inPip, onAction, onCloseUi)
    }

    fun updateActivityVisibility(owner: Any? = null, visibleOrPip: Boolean, inPip: Boolean) {
        coordinator.updateActivityVisibility(owner, visibleOrPip, inPip)
    }

    fun updatePipState(inPip: Boolean) {
        coordinator.updatePipState(inPip)
    }

    fun detachActivity(owner: Any) {
        coordinator.detachActivity(owner)
    }

    fun registerProcessStopCallback(owner: Any, onStopAll: () -> Unit) {
        coordinator.registerProcessStopCallback(owner, onStopAll)
    }

    fun clearProcessStopCallback(owner: Any) {
        coordinator.clearProcessStopCallback(owner)
    }

    fun setPendingAction(action: HotkeyAction?) {
        coordinator.setPendingAction(action)
    }

    fun clearPendingAction() {
        coordinator.clearPendingAction()
    }

    fun consumePendingAction(): HotkeyAction? = coordinator.consumePendingAction()

    /**
     * Dispatches a hotkey directly to the active MainActivity on the main thread
     * ONLY when it is currently visible (started/resumed) or in PiP.
     * Returns false when closed or backgrounded (caller should launch MainActivity).
     */
    fun dispatchActionIfActive(action: HotkeyAction): Boolean =
        MicamTrace.section("hotkey.dispatch") {
            coordinator.dispatchActionIfActive(action, runOnMain = ::runOnMainThread)
        }

    /**
     * Immediately stops all active camera streams/sockets/codecs in-process and closes every
     * fullscreen, PiP, and Recents task owned by this app. Never launches an Activity and never
     * kills the process (keeping RemoteHotkeyService bound for future button presses).
     */
    fun stopAllAndCloseUi(context: Context? = null) {
        MicamTrace.section("hotkey.stop_all") {
            val appContext = context?.applicationContext
            coordinator.executeStopAll(
                runOnMain = ::runOnMainThread,
                finishAppTasks = { finishAllAppTasks(appContext) },
                logger = { msg ->
                    Log.d(TAG, msg)
                    MicamTrace.logHotkey("stop_all", msg)
                },
            )
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun finishAllAppTasks(appContext: Context?): Int {
        if (appContext == null) return 0
        return try {
            val am = appContext.getSystemService(ActivityManager::class.java) ?: return 0
            val tasks = am.appTasks ?: return 0
            var count = 0
            for (task in tasks) {
                count++
                try {
                    task.finishAndRemoveTask()
                } catch (_: Throwable) {
                    // Best-effort per task; keep closing remaining tasks.
                }
            }
            count
        } catch (_: Throwable) {
            0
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
