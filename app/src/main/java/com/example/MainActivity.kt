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
import com.example.ui.MainEffect
import com.example.ui.MiCameraRoot
import com.example.ui.MiCameraViewModel
import com.example.ui.theme.MiCameraTheme

/**
 * Single-task landscape Android TV / Google TV Activity.
 * - Does NOT set FLAG_KEEP_SCREEN_ON (TV Ambient Mode operates normally).
 * - Aggressive anti-heat cleanup in onStop() when not in PiP.
 * - Native 16:9 Picture-in-Picture (360p only).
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
        viewModel.onAppStarted(returningFromPip = wasInPip)
        wasInPip = false
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppStopped(
            isInPip = isInPictureInPictureMode,
            isChangingConfigurations = isChangingConfigurations,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!isInPictureInPictureMode) {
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
