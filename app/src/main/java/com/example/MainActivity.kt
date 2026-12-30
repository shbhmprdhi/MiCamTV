package com.example

import android.app.AppOpsManager
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Process
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.hotkey.HotkeyAction
import com.example.hotkey.HotkeyActionMapper
import com.example.hotkey.HotkeyController
import com.example.security.MicamTrace
import com.example.ui.MainEffect
import com.example.ui.MiCameraRoot
import com.example.ui.MiCameraViewModel
import com.example.ui.pip.OverlayPipController
import com.example.ui.theme.MiCameraTheme

/**
 * Single-task landscape Android TV / Google TV Activity.
 * - Does NOT set FLAG_KEEP_SCREEN_ON (TV Ambient Mode operates normally).
 * - Aggressive anti-heat cleanup in onStop() when not in PiP or switching PiP camera.
 * - Native 16:9 Picture-in-Picture (360p only) with zero-flash direct launch from remote hotkeys.
 */
class MainActivity : ComponentActivity() {
    private val viewModel: MiCameraViewModel by viewModels {
        MiCameraViewModel.Factory(application as MiCameraApp)
    }

    private var wasInPip = false

    // Strong Activity-scoped references so HotkeyController's WeakReferences never get GC'd
    // while MainActivity is alive (fixes hadActivity=false on STOP_ALL and missed direct dispatches).
    private val hotkeyActionCallback: (HotkeyAction) -> Unit = { action ->
        val shouldEnterPip = viewModel.handleHotkeyAction(
            action = action,
            currentlyInPip = isInPictureInPictureMode,
        )
        if (shouldEnterPip) {
            scheduleEnterPipWhenResumed()
        }
    }

    private val hotkeyCloseCallback: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            runCatching { finishAndRemoveTask() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MicamTrace.logLifecycle("onCreate", "hasSaved=${savedInstanceState != null}")
        enableEdgeToEdge()
        hideSystemBars()

        attachHotkeyController()
        consumeHotkeyExtra(intent)

        setContent {
            MiCameraTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(Unit) {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            MainEffect.EnterPictureInPicture -> enterTvPip()
                            is MainEffect.LaunchIntent -> runCatching { startActivity(effect.intent) }
                        }
                    }
                }

                MiCameraRoot(uiState = uiState, viewModel = viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val overlayActive = viewModel.isOverlayPipActive()
        MicamTrace.logLifecycle("onStart", "inPip=$isInPictureInPictureMode overlay=$overlayActive")
        val returningFromOverlay = if (overlayActive && !viewModel.hasPendingEnterPipOnResume()) {
            viewModel.dismissOverlayPipIfActive()
        } else {
            false
        }
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = true,
            inPip = isInPictureInPictureMode || viewModel.isOverlayPipActive(),
        )
        viewModel.onAppStarted(returningFromPip = wasInPip || returningFromOverlay)
        wasInPip = false
    }

    override fun onResume() {
        super.onResume()
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = true,
            inPip = isInPictureInPictureMode || viewModel.isOverlayPipActive(),
        )
        viewModel.updateAccessibilityEnabled(HotkeyController.isAccessibilityServiceEnabled(this))
        if (!isFinishing && !isDestroyed && !isInPictureInPictureMode) {
            scheduleEnterPipWhenResumed()
        }
    }

    override fun onStop() {
        super.onStop()
        val overlayActive = viewModel.isOverlayPipActive()
        MicamTrace.logLifecycle("onStop", "inPip=$isInPictureInPictureMode overlay=$overlayActive finishing=$isFinishing")
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = isInPictureInPictureMode || overlayActive,
            inPip = isInPictureInPictureMode || overlayActive,
        )
        viewModel.onAppStopped(
            isInPip = isInPictureInPictureMode || overlayActive,
            isChangingConfigurations = isChangingConfigurations,
        )
    }

    override fun onDestroy() {
        MicamTrace.logLifecycle("onDestroy", "cfg=$isChangingConfigurations")
        // Identity-checked detach so an old destroying instance never clears a newer one.
        HotkeyController.detachActivity(this)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        attachHotkeyController()
        val handledHotkey = consumeHotkeyExtra(intent)
        if (!handledHotkey && !isInPictureInPictureMode) {
            viewModel.onPictureInPictureChanged(false)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        MicamTrace.logLifecycle("onPipChanged", "inPip=$isInPictureInPictureMode")
        wasInPip = isInPictureInPictureMode
        viewModel.onPictureInPictureChanged(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            hideSystemBars()
        }
    }

    private fun attachHotkeyController() {
        HotkeyController.attachActivity(
            owner = this,
            inPip = isInPictureInPictureMode,
            onAction = hotkeyActionCallback,
            onCloseUi = hotkeyCloseCallback,
        )
    }

    private fun consumeHotkeyExtra(targetIntent: Intent?): Boolean {
        val raw = targetIntent?.getStringExtra(HotkeyActionMapper.EXTRA_HOTKEY_ACTION) ?: return false
        // Remove immediately so configuration changes never re-trigger the hotkey.
        targetIntent.removeExtra(HotkeyActionMapper.EXTRA_HOTKEY_ACTION)
        val action = HotkeyActionMapper.parseAction(raw) ?: return false
        HotkeyController.consumePendingAction()
        if (action == HotkeyAction.STOP_ALL) {
            HotkeyController.stopAllAndCloseUi(context = this)
            return true
        }
        val shouldEnterPip = viewModel.handleHotkeyAction(action, currentlyInPip = isInPictureInPictureMode)
        if (shouldEnterPip) {
            scheduleEnterPipWhenResumed()
        }
        return true
    }

    private fun scheduleEnterPipWhenResumed() {
        window.decorView.post {
            if (isFinishing || isDestroyed || isInPictureInPictureMode) return@post
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@post
            if (viewModel.consumePendingEnterPipOnResume()) {
                enterTvPip()
            }
        }
    }

    private fun enterTvPip() {
        if (isFinishing || isDestroyed || isInPictureInPictureMode) return
        val hasPipFeature = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        val opsMode = queryPipAppOpsMode()
        val opsLabel = formatAppOpsMode(opsMode)
        val isResumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val hasFocus = hasWindowFocus()

        if (!hasPipFeature || opsMode == AppOpsManager.MODE_IGNORED || opsMode == AppOpsManager.MODE_ERRORED) {
            if (tryOverlayFallback(hasPipFeature, opsLabel, isResumed, hasFocus)) return
            val canOverlay = android.provider.Settings.canDrawOverlays(this)
            val msg = if (!hasPipFeature) {
                "Enable 'Display over other apps' for Mi Camera to show the mini-window"
            } else {
                "Allow Picture-in-Picture or 'Display over other apps' in TV Settings → Apps → Mi Camera"
            }
            viewModel.showToast(msg)
            if (!canOverlay) {
                runCatching { startActivity(OverlayPipController.buildOverlayPermissionIntent(this)) }
            }
            return
        }

        MicamTrace.section("ui.switch_pip") {
            val seamlessParams = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setSeamlessResizeEnabled(true)
                .build()
            val basicParams = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            try {
                runCatching { setPictureInPictureParams(seamlessParams) }
                var entered = enterPictureInPictureMode(seamlessParams)
                var fallback = false
                if (!entered) {
                    fallback = true
                    runCatching { setPictureInPictureParams(basicParams) }
                    entered = enterPictureInPictureMode(basicParams)
                }
                if (entered) {
                    MicamTrace.logLifecycle(
                        "enterPip",
                        "ok=true mode=native fb=$fallback feat=true ops=$opsLabel resumed=$isResumed focus=$hasFocus",
                    )
                } else if (!tryOverlayFallback(hasPipFeature, opsLabel, isResumed, hasFocus)) {
                    MicamTrace.logLifecycle(
                        "enterPip",
                        "ok=false mode=native fb=$fallback feat=true ops=$opsLabel resumed=$isResumed focus=$hasFocus",
                    )
                    viewModel.showToast("Unable to enter Picture-in-Picture on this screen")
                }
            } catch (t: Throwable) {
                if (!tryOverlayFallback(hasPipFeature, opsLabel, isResumed, hasFocus)) {
                    MicamTrace.logLifecycle(
                        "enterPip",
                        "ok=false feat=true ops=$opsLabel resumed=$isResumed focus=$hasFocus err=${t.javaClass.simpleName}",
                    )
                    viewModel.showToast("Unable to enter Picture-in-Picture on this screen")
                }
            }
        }
    }

    private fun tryOverlayFallback(
        hasPipFeature: Boolean,
        opsLabel: String,
        isResumed: Boolean,
        hasFocus: Boolean,
    ): Boolean {
        val overlayOk = viewModel.tryEnterOverlayPip()
        if (overlayOk) {
            MicamTrace.logLifecycle(
                "enterPip",
                "ok=true mode=overlay feat=$hasPipFeature ops=$opsLabel resumed=$isResumed focus=$hasFocus",
            )
            runCatching { moveTaskToBack(true) }
            return true
        }
        MicamTrace.logLifecycle(
            "enterPip",
            "ok=false mode=overlay_denied feat=$hasPipFeature ops=$opsLabel resumed=$isResumed focus=$hasFocus",
        )
        return false
    }

    @Suppress("DEPRECATION")
    private fun queryPipAppOpsMode(): Int = runCatching {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return -1
        appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
            Process.myUid(),
            packageName,
        )
    }.getOrDefault(-1)

    private fun formatAppOpsMode(mode: Int): String = when (mode) {
        AppOpsManager.MODE_ALLOWED -> "allowed"
        AppOpsManager.MODE_IGNORED -> "ignored"
        AppOpsManager.MODE_ERRORED -> "errored"
        AppOpsManager.MODE_DEFAULT -> "default"
        else -> "unknown_$mode"
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
