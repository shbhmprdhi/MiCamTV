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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.hotkey.HotkeyAction
import com.example.hotkey.HotkeyActionMapper
import com.example.hotkey.HotkeyController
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        HotkeyController.updateActivityVisibility(
            visibleOrPip = true,
            inPip = isInPictureInPictureMode,
        )
        viewModel.onAppStarted(returningFromPip = wasInPip)
        wasInPip = false
    }

    override fun onResume() {
        super.onResume()
        HotkeyController.updateActivityVisibility(
            visibleOrPip = true,
            inPip = isInPictureInPictureMode,
        )
        viewModel.updateAccessibilityEnabled(HotkeyController.isAccessibilityServiceEnabled(this))
        if (!isInPictureInPictureMode && viewModel.consumePendingEnterPipOnResume()) {
            // Enter native API 34 PiP cleanly once the activity is resumed.
            enterTvPip()
        }
    }

    override fun onStop() {
        super.onStop()
        HotkeyController.updateActivityVisibility(
            visibleOrPip = isInPictureInPictureMode,
            inPip = isInPictureInPictureMode,
        )
        viewModel.onAppStopped(
            isInPip = isInPictureInPictureMode,
            isChangingConfigurations = isChangingConfigurations,
        )
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            HotkeyController.detachActivity()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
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
        wasInPip = isInPictureInPictureMode
        viewModel.onPictureInPictureChanged(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            hideSystemBars()
        }
    }

    private fun attachHotkeyController() {
        HotkeyController.attachActivity(
            inPip = isInPictureInPictureMode,
            onAction = { action ->
                val shouldEnterPip = viewModel.handleHotkeyAction(
                    action = action,
                    currentlyInPip = isInPictureInPictureMode,
                )
                if (shouldEnterPip && !isInPictureInPictureMode) {
                    viewModel.consumePendingEnterPipOnResume()
                    enterTvPip()
                }
            },
            onCloseUi = {
                if (!isFinishing && !isDestroyed) {
                    finishAndRemoveTask()
                }
            },
        )
    }

    private fun consumeHotkeyExtra(targetIntent: Intent?): Boolean {
        val raw = targetIntent?.getStringExtra(HotkeyActionMapper.EXTRA_HOTKEY_ACTION) ?: return false
        // Remove immediately so configuration changes never re-trigger the hotkey.
        targetIntent.removeExtra(HotkeyActionMapper.EXTRA_HOTKEY_ACTION)
        val action = HotkeyActionMapper.parseAction(raw) ?: return false
        if (action == HotkeyAction.STOP_ALL) {
            viewModel.handleHotkeyAction(action, currentlyInPip = isInPictureInPictureMode)
            finishAndRemoveTask()
            return true
        }
        viewModel.handleHotkeyAction(action, currentlyInPip = isInPictureInPictureMode)
        return true
    }

    private fun enterTvPip() {
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setSeamlessResizeEnabled(true)
            .build()
        runCatching { enterPictureInPictureMode(params) }
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
