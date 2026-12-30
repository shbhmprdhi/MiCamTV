package com.example

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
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
        MicamTrace.logLifecycle("onStart", "inPip=$isInPictureInPictureMode")
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = true,
            inPip = isInPictureInPictureMode,
        )
        viewModel.onAppStarted(returningFromPip = wasInPip)
        wasInPip = false
    }

    override fun onResume() {
        super.onResume()
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = true,
            inPip = isInPictureInPictureMode,
        )
        viewModel.updateAccessibilityEnabled(HotkeyController.isAccessibilityServiceEnabled(this))
        if (!isFinishing && !isDestroyed && !isInPictureInPictureMode) {
            scheduleEnterPipWhenResumed()
        }
    }

    override fun onStop() {
        super.onStop()
        MicamTrace.logLifecycle("onStop", "inPip=$isInPictureInPictureMode finishing=$isFinishing")
        HotkeyController.updateActivityVisibility(
            owner = this,
            visibleOrPip = isInPictureInPictureMode,
            inPip = isInPictureInPictureMode,
        )
        viewModel.onAppStopped(
            isInPip = isInPictureInPictureMode,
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
        MicamTrace.section("ui.switch_pip") {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setSeamlessResizeEnabled(true)
                .build()
            try {
                val entered = enterPictureInPictureMode(params)
                MicamTrace.logLifecycle("enterPip", "ok=$entered")
            } catch (t: Throwable) {
                MicamTrace.logLifecycle("enterPip", "ok=false err=${t.javaClass.simpleName}")
            }
        }
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
