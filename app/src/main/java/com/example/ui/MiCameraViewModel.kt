package com.example.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.cloud.CloudAuthExpiredException
import com.example.data.cloud.QrPollResult
import com.example.data.cloud.XiaomiCloudApi
import com.example.data.cloud.XiaomiQrAuthClient
import com.example.data.vault.CameraRecord
import com.example.data.vault.TinkVaultStore
import com.example.data.vault.VaultState
import com.example.data.vault.XiaomiSession
import com.example.hotkey.HotkeyAction
import com.example.hotkey.HotkeyActionMapper
import com.example.hotkey.HotkeyController
import com.example.hotkey.PipCameraTarget
import com.example.media.AuthRefreshCoordinator
import com.example.media.CameraStreamSession
import com.example.media.CameraStreamUiState
import com.example.protocol.miss.PtzDirection
import com.example.security.MicamTrace
import com.example.ui.pip.OverlayPipController
import com.example.updater.AppUpdater
import com.example.updater.UpdateCheckResult
import com.example.updater.UpdateDownloadResult
import com.example.updater.UpdateManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin reference-identity surface tracker so an old destroyed TextureView can never
 * detach a newer live Surface (e.g., when transitioning into floating Overlay PiP).
 */
internal class SurfaceTracker<S : Any> {
    data class OverlayDetachResult<S : Any>(
        val changed: Boolean,
        val fallbackSurface: S?,
    )

    private val surfaces = HashMap<String, S>()
    private val overlaySurfaces = HashMap<String, S>()

    @Synchronized
    fun attach(cameraId: String, surface: S): Boolean {
        surfaces[cameraId] = surface
        return !overlaySurfaces.containsKey(cameraId)
    }

    @Synchronized
    fun attachOverlay(cameraId: String, surface: S) {
        overlaySurfaces[cameraId] = surface
    }

    @Synchronized
    fun detachIfSame(cameraId: String, surface: S): Boolean {
        val current = surfaces[cameraId] ?: return false
        if (current !== surface) return false
        surfaces.remove(cameraId)
        return !overlaySurfaces.containsKey(cameraId)
    }

    @Synchronized
    fun detachOverlayIfSame(cameraId: String, surface: S): OverlayDetachResult<S> {
        val current = overlaySurfaces[cameraId] ?: return OverlayDetachResult(changed = false, fallbackSurface = null)
        if (current !== surface) return OverlayDetachResult(changed = false, fallbackSurface = null)
        overlaySurfaces.remove(cameraId)
        return OverlayDetachResult(changed = true, fallbackSurface = surfaces[cameraId])
    }

    @Synchronized
    fun remove(cameraId: String): S? {
        surfaces.remove(cameraId)
        return overlaySurfaces[cameraId]
    }

    @Synchronized
    fun removeOverlay(cameraId: String): S? {
        overlaySurfaces.remove(cameraId)
        return surfaces[cameraId]
    }

    @Synchronized
    fun get(cameraId: String): S? = overlaySurfaces[cameraId] ?: surfaces[cameraId]

    @Synchronized
    fun clear() {
        surfaces.clear()
        overlaySurfaces.clear()
    }
}

/**
 * Pure-Kotlin transition planner for global remote hotkeys (unit-testable on JVM).
 */
internal object HotkeyTransitionPlanner {
    sealed interface Step {
        data object DismissOverlay : Step
        data class StopCamera(val cameraId: String) : Step
        data class StartPip360p(val cameraId: String) : Step
        data object StartSpotlight360p : Step
    }

    fun planOpenSpotlight(overlayActive: Boolean): List<Step> = buildList {
        if (overlayActive) add(Step.DismissOverlay)
        add(Step.StartSpotlight360p)
    }

    fun planPipSwitch(
        targetCameraId: String,
        allCameraIds: List<String>,
        overlayActive: Boolean,
        activeOverlayCameraId: String?,
        inNativePip: Boolean,
        activeScreenCameraId: String?,
    ): List<Step> {
        val alreadySameInOverlay = overlayActive && activeOverlayCameraId == targetCameraId
        val alreadySameInNativePip = inNativePip && activeScreenCameraId == targetCameraId
        if (alreadySameInOverlay || alreadySameInNativePip) {
            return emptyList()
        }
        return buildList {
            for (id in allCameraIds) {
                if (id != targetCameraId) {
                    add(Step.StopCamera(id))
                }
            }
            add(Step.StartPip360p(targetCameraId))
        }
    }
}

sealed interface TvScreen {
    data object Welcome : TvScreen
    data object QrLogin : TvScreen
    data object Spotlight : TvScreen
    data class Fullscreen(val cameraId: String) : TvScreen
    data class Ptz(val cameraId: String) : TvScreen
}

data class QrUiState(
    val loading: Boolean = false,
    val qrBitmap: Bitmap? = null,
    val remainingSec: Int = 0,
    val expired: Boolean = false,
    val errorMessage: String? = null,
)

data class UpdateDialogState(
    val manifest: UpdateManifest,
    val downloading: Boolean = false,
    val progress: Float = 0f,
    val errorMessage: String? = null,
)

data class MainUiState(
    val screen: TvScreen = TvScreen.Welcome,
    val cameras: List<CameraRecord> = emptyList(),
    val primaryCameraIndex: Int = 0,
    val streamStates: Map<String, CameraStreamUiState> = emptyMap(),
    val qrState: QrUiState = QrUiState(),
    val isRefreshingCameras: Boolean = false,
    val cameraLoadError: String? = null,
    val utilityMenuOpen: Boolean = false,
    val updateDialog: UpdateDialogState? = null,
    val toastMessage: String? = null,
    val isInPipMode: Boolean = false,
    val suppressControlsForDirectPip: Boolean = false,
    val accessibilityEnabled: Boolean = true,
    val accessibilityDialogOpen: Boolean = false,
) {
    val primaryCamera: CameraRecord?
        get() = cameras.getOrNull(primaryCameraIndex.coerceIn(0, (cameras.size - 1).coerceAtLeast(0)))

    val secondaryCamera: CameraRecord?
        get() = if (cameras.size >= 2) cameras[(primaryCameraIndex + 1) % cameras.size] else null
}

sealed interface MainEffect {
    data object EnterPictureInPicture : MainEffect
    data class LaunchIntent(val intent: Intent) : MainEffect
}

class MiCameraViewModel(
    private val vaultStore: TinkVaultStore,
    private val qrAuthClient: XiaomiQrAuthClient,
    private val cloudApi: XiaomiCloudApi,
    private val appUpdater: AppUpdater,
    private val overlayPipController: OverlayPipController? = null,
) : ViewModel() {

    private var vaultState: VaultState = vaultStore.load()

    private val _uiState = MutableStateFlow(
        MainUiState(
            screen = if (vaultState.session != null) TvScreen.Spotlight else TvScreen.Welcome,
            cameras = vaultState.cameras,
        ),
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<MainEffect>(extraBufferCapacity = 4)
    val effects: SharedFlow<MainEffect> = _effects.asSharedFlow()

    private val sessions = ConcurrentHashMap<String, CameraStreamSession>()
    private val stateCollectorJobs = ConcurrentHashMap<String, Job>()
    private val surfaceTracker = SurfaceTracker<Surface>()

    private val authRefreshCoordinator = AuthRefreshCoordinator()
    private val refreshInFlight = AtomicBoolean(false)
    private var refreshJob: Job? = null

    private val vaultMutex = Mutex()
    @Volatile
    private var vaultGeneration: Long = 0L

    private var qrFlowJob: Job? = null
    private var qrCountdownJob: Job? = null
    private var autoUpdateCheckedThisSession = false
    private var pendingPipCameraId: String? = null
    private var pendingEnterPipOnResume = false
    private var pendingColdStartHotkey: HotkeyAction? = null
    private var lastHotkeyStartSignature: String? = null
    @Volatile
    var isSwitchingPipCamera: Boolean = false
        private set
    @Volatile
    private var stoppedByHotkey: Boolean = false

    init {
        HotkeyController.registerProcessStopCallback(owner = this) {
            handleHotkeyAction(HotkeyAction.STOP_ALL, currentlyInPip = HotkeyController.isActivityInPip)
        }
        if (vaultState.session != null) {
            ensureSessionsCreated(vaultState.cameras)
        }
    }

    private fun screenLabel(screen: TvScreen): String = when (screen) {
        TvScreen.Welcome -> "Welcome"
        TvScreen.QrLogin -> "QrLogin"
        TvScreen.Spotlight -> "Spotlight"
        is TvScreen.Fullscreen -> "Fullscreen"
        is TvScreen.Ptz -> "Ptz"
    }

    private fun saveVaultAsync(snapshot: VaultState) {
        val gen = vaultGeneration
        viewModelScope.launch(Dispatchers.IO) {
            vaultMutex.withLock {
                if (vaultGeneration == gen) {
                    vaultStore.save(snapshot)
                }
            }
        }
    }

    private fun executeCameraAction(action: CameraAction, site: String = "policy") {
        val session = sessions[action.cameraId] ?: return
        when (action.type) {
            CameraAction.Type.STOP_AND_RELEASE -> {
                session.stopStreaming(sendStopCommand = true, reason = action.reason, site = site)
            }
            CameraAction.Type.START_SPOTLIGHT_360P -> {
                session.startSpotlight360p(site = site)
            }
            CameraAction.Type.DOWNGRADE_SPOTLIGHT_360P -> {
                session.downgradeToSpotlight360p(site = site)
            }
            CameraAction.Type.SWITCH_FULLSCREEN_2K -> {
                session.startFullscreen2K(site = site)
            }
        }
    }

    /**
     * Handles the 4 TCL BT_RC833A_B4 remote hotkey actions.
     * Returns true when MainActivity should enter PiP once resumed.
     */
    fun handleHotkeyAction(action: HotkeyAction, currentlyInPip: Boolean): Boolean {
        val session = vaultState.session
        when (action) {
            HotkeyAction.STOP_ALL -> {
                stoppedByHotkey = true
                pendingEnterPipOnResume = false
                pendingPipCameraId = null
                pendingColdStartHotkey = null
                lastHotkeyStartSignature = null
                isSwitchingPipCamera = false
                overlayPipController?.dismiss()
                cancelQrFlow()
                stopAllStreams(sendStopCommand = true, site = "hotkey_red")
                return false
            }

            HotkeyAction.OPEN_SPOTLIGHT -> {
                val overlayActive = overlayPipController?.isShowing == true
                val from = if (overlayActive) "OverlayPiP" else screenLabel(_uiState.value.screen)
                stoppedByHotkey = false
                pendingEnterPipOnResume = false
                pendingPipCameraId = null
                isSwitchingPipCamera = false
                HotkeyTransitionPlanner.planOpenSpotlight(overlayActive = overlayActive).forEach { step ->
                    when (step) {
                        HotkeyTransitionPlanner.Step.DismissOverlay -> overlayPipController?.dismiss()
                        HotkeyTransitionPlanner.Step.StartSpotlight360p -> Unit
                        else -> Unit
                    }
                }
                if (session == null) {
                    pendingColdStartHotkey = null
                    lastHotkeyStartSignature = null
                    _uiState.update { it.copy(screen = TvScreen.Welcome, suppressControlsForDirectPip = false, isInPipMode = false) }
                    MicamTrace.logScreen(from, "Welcome", "hotkey_blue_unauthed")
                    return false
                }
                ensureSessionsCreated(vaultState.cameras)
                _uiState.update {
                    it.copy(
                        screen = TvScreen.Spotlight,
                        suppressControlsForDirectPip = false,
                        isInPipMode = false,
                        utilityMenuOpen = false,
                    )
                }
                MicamTrace.logScreen(from, "Spotlight", "hotkey_blue")
                val needsRefresh = vaultState.cameras.isEmpty() ||
                    vaultState.cameras.any { it.ticket == null || it.ticket.needsRefresh() }
                lastHotkeyStartSignature = "SPOTLIGHT"
                if (needsRefresh) {
                    pendingColdStartHotkey = HotkeyAction.OPEN_SPOTLIGHT
                    refreshCameras(session, manual = false)
                } else {
                    pendingColdStartHotkey = null
                    startSpotlightStreams(site = "hotkey_blue")
                }
                return false
            }

            HotkeyAction.PIP_GROUND -> {
                return handleDirectPipHotkey(HotkeyAction.PIP_GROUND, PipCameraTarget.GROUND, currentlyInPip)
            }

            HotkeyAction.PIP_MAIN -> {
                return handleDirectPipHotkey(HotkeyAction.PIP_MAIN, PipCameraTarget.MAIN, currentlyInPip)
            }
        }
    }

    private fun handleDirectPipHotkey(
        action: HotkeyAction,
        target: PipCameraTarget,
        currentlyInPip: Boolean,
    ): Boolean {
        stoppedByHotkey = false
        val session = vaultState.session
        if (session == null) {
            pendingEnterPipOnResume = false
            pendingColdStartHotkey = null
            _uiState.update { it.copy(screen = TvScreen.Welcome, suppressControlsForDirectPip = false) }
            return false
        }
        val cams = vaultState.cameras
        if (cams.isEmpty()) {
            pendingEnterPipOnResume = false
            pendingColdStartHotkey = action
            _uiState.update { it.copy(screen = TvScreen.Spotlight, suppressControlsForDirectPip = false) }
            refreshCameras(session, manual = false)
            return false
        }
        val idx = HotkeyActionMapper.resolveCameraTargetIndex(cams.map { it.name }, target) ?: return false
        val targetCam = cams[idx]

        val overlayActive = overlayPipController?.isShowing == true
        val inPipNow = currentlyInPip || overlayActive
        ensureSessionsCreated(cams)

        val steps = HotkeyTransitionPlanner.planPipSwitch(
            targetCameraId = targetCam.did,
            allCameraIds = sessions.keys.toList(),
            overlayActive = overlayActive,
            activeOverlayCameraId = overlayPipController?.currentCameraId,
            inNativePip = currentlyInPip,
            activeScreenCameraId = (_uiState.value.screen as? TvScreen.Fullscreen)?.cameraId,
        )
        if (steps.isEmpty()) {
            // Strict no-op when the same camera is already active in OverlayPiP/PiP.
            pendingColdStartHotkey = null
            return false
        }

        if (targetCam.ticket == null || targetCam.ticket.needsRefresh()) {
            pendingColdStartHotkey = action
            pendingPipCameraId = targetCam.did
            pendingEnterPipOnResume = !inPipNow
            lastHotkeyStartSignature = "PIP:${targetCam.did}"
            _uiState.update {
                it.copy(
                    screen = TvScreen.Fullscreen(targetCam.did),
                    utilityMenuOpen = false,
                    suppressControlsForDirectPip = true,
                    isInPipMode = inPipNow,
                )
            }
            refreshCameras(session, forceTicketRefreshForDid = targetCam.did, manual = false)
            return false
        }

        pendingColdStartHotkey = null
        if (inPipNow) {
            isSwitchingPipCamera = true
        }
        pendingPipCameraId = targetCam.did
        pendingEnterPipOnResume = !inPipNow
        lastHotkeyStartSignature = "PIP:${targetCam.did}"

        val from = if (overlayActive) "OverlayPiP" else screenLabel(_uiState.value.screen)
        val to = if (overlayActive || pendingEnterPipOnResume) "OverlayPiP" else "Fullscreen"
        _uiState.update {
            it.copy(
                screen = TvScreen.Fullscreen(targetCam.did),
                utilityMenuOpen = false,
                suppressControlsForDirectPip = true,
                isInPipMode = inPipNow,
            )
        }

        // Stop outgoing camera(s) strictly BEFORE starting incoming target camera at 360p.
        MicamTrace.logScreen(from, to, "hotkey_pip")
        steps.forEach { step ->
            when (step) {
                is HotkeyTransitionPlanner.Step.StopCamera -> {
                    sessions[step.cameraId]?.stopStreaming(
                        sendStopCommand = true,
                        reason = "pip_free_decoder",
                        site = "hotkey_pip",
                    )
                }
                is HotkeyTransitionPlanner.Step.StartPip360p -> {
                    sessions[step.cameraId]?.startPip360pOnly(site = "hotkey_pip")
                }
                else -> Unit
            }
        }

        if (overlayActive) {
            tryEnterOverlayPip(targetCam.did)
            isSwitchingPipCamera = false
            return false
        }

        if (currentlyInPip) {
            isSwitchingPipCamera = false
            return false
        }
        return true
    }

    fun isOverlayPipActive(): Boolean = overlayPipController?.isShowing == true

    fun hasPendingEnterPipOnResume(): Boolean = pendingEnterPipOnResume

    fun tryEnterOverlayPip(cameraId: String? = null): Boolean {
        val controller = overlayPipController ?: return false
        val targetId = cameraId
            ?: pendingPipCameraId
            ?: (_uiState.value.screen as? TvScreen.Fullscreen)?.cameraId
            ?: (_uiState.value.screen as? TvScreen.Ptz)?.cameraId
            ?: _uiState.value.primaryCamera?.did
            ?: return false
        val cam = vaultState.cameras.firstOrNull { it.did == targetId } ?: return false
        ensureSessionsCreated(vaultState.cameras)
        sessions.forEach { (id, camSession) ->
            if (id != targetId) {
                camSession.stopStreaming(sendStopCommand = true, reason = "pip_free_decoder", site = "overlay_pip")
            }
        }
        sessions[targetId]?.startPip360pOnly(site = "overlay_pip")
        val ok = controller.showOrSwitch(
            cameraId = cam.did,
            label = cam.name,
            onSurfaceChanged = { id, s -> attachOverlayCameraSurface(id, s) },
            onSurfaceDestroyed = { id -> markCameraSurfaceDestroyed(id) },
            onSurfaceDetached = { id, s -> detachOverlayCameraSurface(id, s) },
        )
        if (ok) {
            pendingPipCameraId = cam.did
            pendingEnterPipOnResume = false
            HotkeyController.updatePipState(true)
            _uiState.update { it.copy(isInPipMode = true, suppressControlsForDirectPip = true) }
        }
        return ok
    }

    fun dismissOverlayPipIfActive(): Boolean {
        val controller = overlayPipController ?: return false
        if (!controller.isShowing) return false
        controller.dismiss()
        HotkeyController.updatePipState(false)
        return true
    }

    fun consumePendingEnterPipOnResume(): Boolean {
        if (stoppedByHotkey) {
            pendingEnterPipOnResume = false
            return false
        }
        val shouldEnter = pendingEnterPipOnResume
        pendingEnterPipOnResume = false
        return shouldEnter
    }

    fun onAppStarted(returningFromPip: Boolean) {
        if (stoppedByHotkey) return
        val session = vaultState.session ?: return
        if (returningFromPip) {
            val screen = _uiState.value.screen
            val activeId = pendingPipCameraId
                ?: (screen as? TvScreen.Fullscreen)?.cameraId
                ?: (screen as? TvScreen.Ptz)?.cameraId
            _uiState.update { it.copy(isInPipMode = false, suppressControlsForDirectPip = false) }
            if (activeId != null && (screen is TvScreen.Fullscreen || screen is TvScreen.Ptz)) {
                sessions[activeId]?.exitPipTo2K(site = "onStart")
            } else if (screen == TvScreen.Spotlight) {
                startSpotlightStreams(site = "onStart")
            }
            return
        }

        // Reconnect using cached Tink tickets (zero cloud calls unless 0x101 rejects auth).
        ensureSessionsCreated(vaultState.cameras)
        val directPipId = pendingPipCameraId
        if (directPipId != null && _uiState.value.suppressControlsForDirectPip) {
            val sig = "PIP:$directPipId"
            if (lastHotkeyStartSignature == sig) {
                // Already started by consumeHotkeyExtra() during this cold start.
                return
            }
            // Cold-start / direct-PiP launch: keep ONLY the target camera at 360p muted.
            sessions.forEach { (id, camSession) ->
                if (id != directPipId) {
                    camSession.stopStreaming(sendStopCommand = true, reason = "pip_free_decoder", site = "onStart")
                }
            }
            sessions[directPipId]?.startPip360pOnly(site = "onStart")
            return
        }

        when (val screen = _uiState.value.screen) {
            TvScreen.Spotlight -> {
                if (lastHotkeyStartSignature != "SPOTLIGHT") {
                    startSpotlightStreams(site = "onStart")
                }
            }
            is TvScreen.Fullscreen -> {
                NavigationAndQualityPolicy.planEnterFullscreen(screen.cameraId, sessions.keys.toList())
                    .forEach { executeCameraAction(it, site = "onStart") }
            }
            is TvScreen.Ptz -> {
                NavigationAndQualityPolicy.planEnterFullscreen(screen.cameraId, sessions.keys.toList())
                    .forEach { executeCameraAction(it, site = "onStart") }
            }
            else -> Unit
        }

        if (vaultState.cameras.isEmpty()) {
            refreshCameras(session, manual = false)
        }
        maybeScheduleSilentUpdateCheck()
    }

    fun onAppStopped(isInPip: Boolean, isChangingConfigurations: Boolean) {
        if (isInPip || isChangingConfigurations || isSwitchingPipCamera) return
        lastHotkeyStartSignature = null
        // Cancel any active QR long-polling when backgrounded so zero network polling continues.
        if (_uiState.value.screen == TvScreen.QrLogin) {
            cancelQrFlow()
            _uiState.update {
                it.copy(qrState = it.qrState.copy(loading = false, expired = true, remainingSec = 0))
            }
        }
        // Aggressive anti-heat & zero background session cleanup
        stopAllStreams(sendStopCommand = true, site = "onStop")
    }

    fun onPictureInPictureChanged(inPip: Boolean) {
        HotkeyController.updatePipState(inPip)
        _uiState.update {
            it.copy(
                isInPipMode = inPip,
                suppressControlsForDirectPip = if (inPip) it.suppressControlsForDirectPip else false,
            )
        }
        if (!inPip) {
            val activeId = pendingPipCameraId
                ?: (_uiState.value.screen as? TvScreen.Fullscreen)?.cameraId
                ?: (_uiState.value.screen as? TvScreen.Ptz)?.cameraId
                ?: _uiState.value.primaryCamera?.did
            val screen = _uiState.value.screen
            if (activeId != null && (screen is TvScreen.Fullscreen || screen is TvScreen.Ptz)) {
                sessions[activeId]?.exitPipTo2K(site = "pip_exit")
            }
            pendingPipCameraId = null
        }
    }

    fun onLoginClicked() {
        _uiState.update { it.copy(screen = TvScreen.QrLogin) }
        startQrLoginFlow()
    }

    fun onRefreshQrClicked() {
        startQrLoginFlow()
    }

    fun onBackFromQrLogin() {
        cancelQrFlow()
        _uiState.update { it.copy(screen = TvScreen.Welcome, qrState = QrUiState()) }
        MicamTrace.logScreen("QrLogin", "Welcome", "back_qr_to_welcome")
    }

    fun attachCameraSurface(cameraId: String, surface: Surface?) {
        if (surface != null) {
            if (surfaceTracker.attach(cameraId, surface)) {
                sessions[cameraId]?.attachSurface(surface)
            }
        } else {
            val activeOverlay = surfaceTracker.remove(cameraId)
            if (activeOverlay == null) {
                sessions[cameraId]?.attachSurface(null)
            }
        }
    }

    fun attachOverlayCameraSurface(cameraId: String, surface: Surface?) {
        if (surface != null) {
            surfaceTracker.attachOverlay(cameraId, surface)
            sessions[cameraId]?.attachSurface(surface, step = "overlay_available")
        } else {
            val fallback = surfaceTracker.removeOverlay(cameraId)?.takeIf { it.isValid }
            sessions[cameraId]?.attachSurface(
                fallback,
                step = if (fallback != null) "restore_base" else "null",
            )
        }
    }

    fun detachCameraSurface(cameraId: String, surface: Surface) {
        if (surfaceTracker.detachIfSame(cameraId, surface)) {
            sessions[cameraId]?.attachSurface(null)
        }
    }

    fun detachOverlayCameraSurface(cameraId: String, surface: Surface) {
        val result = surfaceTracker.detachOverlayIfSame(cameraId, surface)
        if (result.changed) {
            val fallback = result.fallbackSurface?.takeIf { it.isValid }
            sessions[cameraId]?.attachSurface(
                fallback,
                step = if (fallback != null) "restore_base" else "null",
            )
        }
    }

    fun markCameraSurfaceDestroyed(cameraId: String) {
        sessions[cameraId]?.logSurfaceDestroyed()
    }

    fun swapSpotlightCameras() {
        val visibleCount = minOf(_uiState.value.cameras.size, 2)
        if (visibleCount < 2) return
        _uiState.update { it.copy(primaryCameraIndex = (it.primaryCameraIndex + 1) % visibleCount) }
    }

    fun openFullscreen(cameraId: String) {
        val startNs = System.nanoTime()
        val from = screenLabel(_uiState.value.screen)
        MicamTrace.section("ui.switch_fullscreen") {
            _uiState.update { it.copy(screen = TvScreen.Fullscreen(cameraId), utilityMenuOpen = false) }
            // Stop and release secondary hidden camera FIRST, THEN upgrade active camera to 2K.
            NavigationAndQualityPolicy.planEnterFullscreen(cameraId, sessions.keys.toList())
                .forEach { executeCameraAction(it, site = "open_fullscreen") }
        }
        val durMs = (System.nanoTime() - startNs) / 1_000_000L
        MicamTrace.logScreen(from, "Fullscreen", "open_fullscreen", durMs)
    }

    fun returnToSpotlight() {
        val startNs = System.nanoTime()
        val fromScreen = _uiState.value.screen
        val from = screenLabel(fromScreen)
        val currentCamId = (fromScreen as? TvScreen.Fullscreen)?.cameraId
            ?: (fromScreen as? TvScreen.Ptz)?.cameraId
        pendingPipCameraId = null
        pendingEnterPipOnResume = false
        MicamTrace.section("ui.switch_spotlight") {
            _uiState.update { it.copy(screen = TvScreen.Spotlight, suppressControlsForDirectPip = false) }
            // FIRST downgrade active camera to 360p (and mute/release audio), THEN reconnect secondary at 360p.
            val visibleIds = _uiState.value.cameras.map { it.did }
            NavigationAndQualityPolicy.planReturnToSpotlight(currentCamId, visibleIds)
                .forEach { executeCameraAction(it, site = "return_spotlight") }
        }
        val durMs = (System.nanoTime() - startNs) / 1_000_000L
        MicamTrace.logScreen(from, "Spotlight", "back_fullscreen_to_spotlight", durMs)
    }

    fun enterPtzMode(cameraId: String) {
        sessions[cameraId]?.setMuted(true)
        _uiState.update { it.copy(screen = TvScreen.Ptz(cameraId)) }
        MicamTrace.logScreen("Fullscreen", "Ptz", "enter_ptz")
    }

    fun exitPtzMode(cameraId: String) {
        _uiState.update { it.copy(screen = TvScreen.Fullscreen(cameraId)) }
        MicamTrace.logScreen("Ptz", "Fullscreen", "back_ptz_to_fullscreen")
    }

    fun toggleAudio(cameraId: String) {
        val session = sessions[cameraId] ?: return
        session.setMuted(!session.state.value.isMuted)
    }

    fun sendPtz(cameraId: String, direction: PtzDirection) {
        sessions[cameraId]?.sendPtz(direction)
    }

    fun requestEnterPip(cameraId: String) {
        pendingPipCameraId = cameraId
        // Stop secondary cameras immediately, mute audio, force active camera to lightweight 360p.
        MicamTrace.logScreen(screenLabel(_uiState.value.screen), "PiP", "request_pip")
        sessions.forEach { (id, session) ->
            if (id != cameraId) {
                session.stopStreaming(sendStopCommand = true, reason = "pip_free_decoder", site = "request_pip")
            }
        }
        sessions[cameraId]?.forcePip360p(site = "request_pip")
        _effects.tryEmit(MainEffect.EnterPictureInPicture)
    }

    fun openUtilityMenu() {
        _uiState.update { it.copy(utilityMenuOpen = true) }
    }

    fun closeUtilityMenu() {
        _uiState.update { it.copy(utilityMenuOpen = false) }
    }

    fun updateAccessibilityEnabled(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                accessibilityEnabled = enabled,
                accessibilityDialogOpen = if (enabled) false else state.accessibilityDialogOpen,
            )
        }
    }

    fun openAccessibilityDialog() {
        _uiState.update { it.copy(utilityMenuOpen = false, accessibilityDialogOpen = true) }
    }

    fun closeAccessibilityDialog() {
        _uiState.update { it.copy(accessibilityDialogOpen = false) }
    }

    fun openAccessibilitySettings() {
        _uiState.update { it.copy(accessibilityDialogOpen = false) }
        _effects.tryEmit(MainEffect.LaunchIntent(HotkeyController.buildAccessibilitySettingsIntent()))
    }

    fun refreshCamerasManual() {
        _uiState.update { it.copy(utilityMenuOpen = false) }
        val session = vaultState.session ?: return
        refreshCameras(session, manual = true)
    }

    fun checkUpdatesManual() {
        _uiState.update { it.copy(utilityMenuOpen = false, toastMessage = "Checking for updates…") }
        viewModelScope.launch {
            runUpdateCheck(manual = true)
        }
    }

    fun dismissUpdateDialog() {
        _uiState.update { it.copy(updateDialog = null) }
    }

    fun skipUpdate(manifest: UpdateManifest) {
        vaultState = vaultState.copy(
            updaterPrefs = vaultState.updaterPrefs.copy(skippedVersionCode = manifest.versionCode),
        )
        saveVaultAsync(vaultState)
        _uiState.update { it.copy(updateDialog = null) }
    }

    fun downloadAndInstallUpdate(manifest: UpdateManifest) {
        _uiState.update {
            it.copy(updateDialog = UpdateDialogState(manifest, downloading = true, progress = 0f))
        }
        viewModelScope.launch {
            when (
                val result = appUpdater.downloadAndVerify(manifest) { progress ->
                    _uiState.update { state ->
                        val dlg = state.updateDialog ?: return@update state
                        state.copy(updateDialog = dlg.copy(progress = progress))
                    }
                }
            ) {
                is UpdateDownloadResult.ReadyToInstall -> {
                    _uiState.update { it.copy(updateDialog = null) }
                    _effects.tryEmit(MainEffect.LaunchIntent(appUpdater.buildInstallIntent(result.apkFile)))
                }
                is UpdateDownloadResult.NeedsInstallPermission -> {
                    _uiState.update {
                        it.copy(
                            updateDialog = UpdateDialogState(
                                manifest = manifest,
                                errorMessage = "Allow Mi Camera to install updates in TV Settings, then retry.",
                            ),
                        )
                    }
                    _effects.tryEmit(MainEffect.LaunchIntent(result.settingsIntent))
                }
                is UpdateDownloadResult.Failed -> {
                    _uiState.update {
                        it.copy(updateDialog = UpdateDialogState(manifest, errorMessage = result.message))
                    }
                }
            }
        }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    fun signOut() {
        cancelQrFlow()
        refreshJob?.cancel()
        refreshJob = null
        authRefreshCoordinator.reset()
        stopAllStreams(sendStopCommand = true, site = "sign_out")
        sessions.values.forEach { it.release(site = "sign_out") }
        sessions.clear()
        stateCollectorJobs.values.forEach { it.cancel() }
        stateCollectorJobs.clear()
        surfaceTracker.clear()
        pendingPipCameraId = null
        vaultGeneration++
        vaultState = VaultState()
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            vaultMutex.withLock {
                vaultStore.clear()
            }
        }
        _uiState.value = MainUiState(screen = TvScreen.Welcome)
    }

    private fun startQrLoginFlow() {
        cancelQrFlow()
        _uiState.update { it.copy(qrState = QrUiState(loading = true)) }
        qrFlowJob = viewModelScope.launch {
            val initResult = qrAuthClient.requestQrLogin()
            val ticket = initResult.getOrElse { err ->
                _uiState.update {
                    it.copy(
                        qrState = QrUiState(
                            loading = false,
                            errorMessage = err.message ?: "Unable to fetch QR code",
                        ),
                    )
                }
                return@launch
            }
            val bitmap = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(ticket.qrPngBytes, 0, ticket.qrPngBytes.size)
            }
            if (bitmap == null) {
                _uiState.update {
                    it.copy(
                        qrState = QrUiState(
                            loading = false,
                            expired = true,
                            errorMessage = "Invalid QR image received from Xiaomi",
                        ),
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(
                    qrState = QrUiState(
                        loading = false,
                        qrBitmap = bitmap,
                        remainingSec = ticket.timeoutSec,
                    ),
                )
            }
            startQrCountdown(ticket.timeoutSec)

            when (val poll = qrAuthClient.awaitQrConfirmation(ticket.longPollUrl)) {
                is QrPollResult.Authenticated -> {
                    qrCountdownJob?.cancel()
                    vaultState = vaultState.copy(session = poll.session)
                    saveVaultAsync(vaultState)
                    _uiState.update { it.copy(screen = TvScreen.Spotlight, qrState = QrUiState()) }
                    MicamTrace.logScreen("QrLogin", "Spotlight", "qr_authenticated")
                    refreshCameras(poll.session)
                    maybeScheduleSilentUpdateCheck()
                }
                QrPollResult.Expired -> {
                    qrCountdownJob?.cancel()
                    _uiState.update {
                        it.copy(
                            qrState = it.qrState.copy(expired = true, remainingSec = 0),
                        )
                    }
                }
                is QrPollResult.Failed -> {
                    qrCountdownJob?.cancel()
                    if (poll.message != "Cancelled") {
                        _uiState.update {
                            it.copy(
                                qrState = it.qrState.copy(
                                    errorMessage = poll.message,
                                    expired = true,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startQrCountdown(initialSec: Int) {
        qrCountdownJob?.cancel()
        qrCountdownJob = viewModelScope.launch {
            var remaining = initialSec
            while (remaining > 0) {
                delay(1_000L)
                remaining--
                _uiState.update { it.copy(qrState = it.qrState.copy(remainingSec = remaining)) }
            }
            _uiState.update { it.copy(qrState = it.qrState.copy(expired = true)) }
        }
    }

    private fun cancelQrFlow() {
        qrAuthClient.cancelActivePoll()
        qrFlowJob?.cancel()
        qrCountdownJob?.cancel()
        qrFlowJob = null
        qrCountdownJob = null
    }

    private fun refreshCameras(
        session: XiaomiSession,
        forceTicketRefreshForDid: String? = null,
        manual: Boolean = false,
    ) {
        if (!authRefreshCoordinator.tryBegin(forceTicketRefreshForDid, manual = manual)) {
            return
        }
        refreshJob?.cancel()
        refreshInFlight.set(true)
        refreshJob = viewModelScope.launch {
            var gotValidTicket = false
            try {
                _uiState.update { it.copy(isRefreshingCameras = true) }
                var activeSession = session
                var camResult = cloudApi.fetchCameras(activeSession)
                val authErr = camResult.exceptionOrNull()
                if (authErr is CloudAuthExpiredException) {
                    val refreshed = qrAuthClient.refreshServiceToken(activeSession)
                    if (refreshed != null) {
                        activeSession = refreshed
                        vaultState = vaultState.copy(session = refreshed)
                        saveVaultAsync(vaultState)
                        camResult = cloudApi.fetchCameras(activeSession)
                    } else {
                        val msg = authErr.message?.takeIf { it.isNotBlank() }
                            ?: "Re-login required. Sign out and sign in again."
                        vaultState = vaultState.copy(session = null)
                        saveVaultAsync(vaultState)
                        _uiState.update {
                            it.copy(
                                isRefreshingCameras = false,
                                cameraLoadError = msg,
                                toastMessage = msg,
                            )
                        }
                        return@launch
                    }
                }

                val fetched = camResult.getOrElse { err ->
                    _uiState.update {
                        it.copy(
                            isRefreshingCameras = false,
                            cameraLoadError = err.message ?: "Unable to load cameras from Xiaomi Cloud",
                        )
                    }
                    return@launch
                }
                val existingByDid = vaultState.cameras.associateBy { it.did }
                val merged = fetched.mapIndexed { index, cam ->
                    val camLabel = "cam$index"
                    val prevTicket = existingByDid[cam.did]?.ticket
                    val needsTicket = prevTicket == null ||
                        prevTicket.needsRefresh() ||
                        cam.did == forceTicketRefreshForDid
                    val ticket = if (needsTicket) {
                        val t0 = System.currentTimeMillis()
                        val res = cloudApi.fetchMissTicket(
                            session = activeSession,
                            did = cam.did,
                            model = cam.model,
                            deviceToken = cam.token,
                            onAttemptTrace = { step, code, attemptDurMs ->
                                MicamTrace.logCs2(camLabel, step, code = code, durMs = attemptDurMs)
                            },
                        )
                        val dur = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                        res.fold(
                            onSuccess = { fetchedTicket -> fetchedTicket },
                            onFailure = { err ->
                                val (shortCode, detail) = extractSanitizedTicketError(err)
                                MicamTrace.logCs2(camLabel, "ticket_err", code = shortCode, durMs = dur, err = detail)
                                prevTicket
                            },
                        )
                    } else {
                        prevTicket
                    }
                    cam.copy(ticket = ticket)
                }

                gotValidTicket = if (forceTicketRefreshForDid != null) {
                    val updated = merged.firstOrNull { it.did == forceTicketRefreshForDid }
                    val prev = existingByDid[forceTicketRefreshForDid]?.ticket
                    val next = updated?.ticket
                    next != null && next.sessionKeyHex.length == 64 && next != prev
                } else {
                    merged.any { it.ticket != null && it.ticket.sessionKeyHex.length == 64 }
                }

                vaultState = vaultState.copy(cameras = merged)
                saveVaultAsync(vaultState)
                val changedAny = reconcileSessions(merged)
                _uiState.update { ui ->
                    val activeCamId = (ui.screen as? TvScreen.Fullscreen)?.cameraId
                        ?: (ui.screen as? TvScreen.Ptz)?.cameraId
                    val nextScreen = if (activeCamId != null && merged.none { it.did == activeCamId }) {
                        TvScreen.Spotlight
                    } else {
                        ui.screen
                    }
                    val safePrimaryIdx = if (merged.isEmpty()) 0 else ui.primaryCameraIndex.coerceIn(0, minOf(merged.size, 2) - 1)
                    ui.copy(
                        screen = nextScreen,
                        cameras = merged,
                        primaryCameraIndex = safePrimaryIdx,
                        isRefreshingCameras = false,
                        cameraLoadError = null,
                    )
                }
                val pendingColdAction = pendingColdStartHotkey
                if (pendingColdAction != null && merged.isNotEmpty() && !stoppedByHotkey) {
                    pendingColdStartHotkey = null
                    when (pendingColdAction) {
                        HotkeyAction.OPEN_SPOTLIGHT -> {
                            startSpotlightStreams(site = "cold_start_replay")
                        }
                        HotkeyAction.PIP_GROUND,
                        HotkeyAction.PIP_MAIN,
                        -> {
                            val target = if (pendingColdAction == HotkeyAction.PIP_GROUND) {
                                PipCameraTarget.GROUND
                            } else {
                                PipCameraTarget.MAIN
                            }
                            val idx = HotkeyActionMapper.resolveCameraTargetIndex(merged.map { it.name }, target)
                            val cam = idx?.let { merged.getOrNull(it) }
                            if (cam != null && cam.ticket != null) {
                                pendingPipCameraId = cam.did
                                pendingEnterPipOnResume = !HotkeyController.isActivityInPip
                                val overlayActive = overlayPipController?.isShowing == true
                                if (overlayActive) {
                                    tryEnterOverlayPip(cam.did)
                                } else {
                                    sessions.forEach { (id, s) ->
                                        if (id != cam.did) {
                                            s.stopStreaming(sendStopCommand = true, reason = "pip_free_decoder", site = "cold_start_replay")
                                        }
                                    }
                                    sessions[cam.did]?.startPip360pOnly(site = "cold_start_replay")
                                    if (!HotkeyController.isActivityInPip) {
                                        _effects.tryEmit(MainEffect.EnterPictureInPicture)
                                    }
                                }
                            }
                        }
                        HotkeyAction.STOP_ALL -> Unit
                    }
                } else if (changedAny || manual) {
                    val overlayActive = overlayPipController?.isShowing == true
                    val pipTargetId = pendingPipCameraId
                    if (overlayActive) {
                        tryEnterOverlayPip(pipTargetId)
                    } else if (pipTargetId != null && _uiState.value.suppressControlsForDirectPip) {
                        sessions.forEach { (id, s) ->
                            if (id != pipTargetId) {
                                s.stopStreaming(sendStopCommand = true, reason = "pip_free_decoder", site = "refresh")
                            }
                        }
                        sessions[pipTargetId]?.startPip360pOnly(site = "refresh")
                    } else {
                        when (val currentScreen = _uiState.value.screen) {
                            TvScreen.Spotlight -> startSpotlightStreams(site = "refresh")
                            is TvScreen.Fullscreen -> {
                                NavigationAndQualityPolicy.planEnterFullscreen(currentScreen.cameraId, sessions.keys.toList())
                                    .forEach { executeCameraAction(it, site = "refresh") }
                            }
                            is TvScreen.Ptz -> {
                                NavigationAndQualityPolicy.planEnterFullscreen(currentScreen.cameraId, sessions.keys.toList())
                                    .forEach { executeCameraAction(it, site = "refresh") }
                            }
                            else -> Unit
                        }
                    }
                }
            } finally {
                refreshInFlight.set(false)
                authRefreshCoordinator.finish(forceTicketRefreshForDid, successWithValidTicket = gotValidTicket)
                refreshJob = null
            }
        }
    }

    private fun ensureSessionsCreated(cameras: List<CameraRecord>) {
        cameras.forEachIndexed { index, cam ->
            if (!sessions.containsKey(cam.did)) {
                createSessionForCamera(cam, index)
            }
        }
    }

    /**
     * Non-destructive session reconciliation: keeps existing sessions running when their
     * ticket and local IP have not changed, preventing `release (0x103) <-> start (0x102)` loops.
     */
    private fun reconcileSessions(cameras: List<CameraRecord>): Boolean {
        var changed = false
        val validDids = cameras.map { it.did }.toSet()
        sessions.keys.toList().filter { it !in validDids }.forEach { oldId ->
            stateCollectorJobs.remove(oldId)?.cancel()
            sessions.remove(oldId)?.release(site = "refresh_removed")
            changed = true
        }
        cameras.forEachIndexed { index, cam ->
            val existing = sessions[cam.did]
            if (existing != null &&
                existing.camera.ticket == cam.ticket &&
                existing.camera.localIp == cam.localIp
            ) {
                return@forEachIndexed
            }
            if (existing != null) {
                stateCollectorJobs.remove(cam.did)?.cancel()
                sessions.remove(cam.did)?.release(site = "refresh_ticket")
            }
            createSessionForCamera(cam, index)
            changed = true
        }
        return changed
    }

    private fun createSessionForCamera(cam: CameraRecord, index: Int) {
        val session = CameraStreamSession(
            camera = cam,
            camLabel = "cam$index",
            isRefreshInFlight = { refreshInFlight.get() },
            onAuthRejected = { did ->
                if (stoppedByHotkey) return@CameraStreamSession
                val s = vaultState.session ?: return@CameraStreamSession
                refreshCameras(s, forceTicketRefreshForDid = did, manual = false)
            },
        )
        sessions[cam.did] = session
        surfaceTracker.get(cam.did)?.let { session.attachSurface(it) }
        stateCollectorJobs[cam.did] = viewModelScope.launch {
            session.state.collect { streamState ->
                _uiState.update { ui ->
                    if (ui.streamStates[cam.did] == streamState) {
                        ui
                    } else {
                        ui.copy(streamStates = ui.streamStates + (cam.did to streamState))
                    }
                }
            }
        }
    }

    private fun startSpotlightStreams(site: String = "policy") {
        val cams = _uiState.value.cameras
        MicamTrace.section("ui.switch_spotlight") {
            // Dual-camera Spotlight is strictly capped at 360p (never 2K).
            NavigationAndQualityPolicy.planSpotlight(cams.map { it.did })
                .forEach { executeCameraAction(it, site = site) }
        }
    }

    private fun stopAllStreams(sendStopCommand: Boolean, site: String = "policy") {
        sessions.values.forEach { it.stopStreaming(sendStopCommand, reason = "stop_all", site = site) }
    }

    private fun maybeScheduleSilentUpdateCheck() {
        if (autoUpdateCheckedThisSession) return
        autoUpdateCheckedThisSession = true
        viewModelScope.launch {
            delay(6_000L) // Wait until after streams connect
            runUpdateCheck(manual = false)
        }
    }

    private suspend fun runUpdateCheck(manual: Boolean) {
        val prefs = vaultState.updaterPrefs
        when (
            val result = appUpdater.checkForUpdates(
                lastCheckedAtMs = prefs.lastCheckedAtEpochMs,
                cachedEtag = prefs.cachedEtag,
                skippedVersionCode = prefs.skippedVersionCode,
                manual = manual,
            )
        ) {
            is UpdateCheckResult.Available -> {
                vaultState = vaultState.copy(
                    updaterPrefs = prefs.copy(
                        lastCheckedAtEpochMs = System.currentTimeMillis(),
                        cachedEtag = result.etag,
                    ),
                )
                saveVaultAsync(vaultState)
                _uiState.update {
                    it.copy(
                        updateDialog = UpdateDialogState(result.manifest),
                        toastMessage = null,
                    )
                }
            }
            is UpdateCheckResult.UpToDate -> {
                vaultState = vaultState.copy(
                    updaterPrefs = prefs.copy(
                        lastCheckedAtEpochMs = System.currentTimeMillis(),
                        cachedEtag = result.etag,
                    ),
                )
                saveVaultAsync(vaultState)
                if (manual) {
                    _uiState.update {
                        it.copy(
                            toastMessage = "You are on the latest version (v${com.example.BuildConfig.VERSION_NAME})",
                        )
                    }
                }
            }
            UpdateCheckResult.Throttled -> Unit
            is UpdateCheckResult.Error -> {
                if (manual) {
                    _uiState.update { it.copy(toastMessage = result.message) }
                }
            }
        }
    }

    override fun onCleared() {
        cancelQrFlow()
        refreshJob?.cancel()
        refreshJob = null
        overlayPipController?.dismiss()
        stopAllStreams(sendStopCommand = true, site = "onCleared")
        sessions.values.forEach { it.release(site = "onCleared") }
        sessions.clear()
        HotkeyController.clearProcessStopCallback(owner = this)
        super.onCleared()
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
    }

    private fun extractSanitizedTicketError(err: Throwable): Pair<String, String> =
        extractSanitizedTicketErrorParts(err)

    companion object {
        internal fun extractSanitizedTicketErrorParts(err: Throwable): Pair<String, String> {
            if (err is CloudAuthExpiredException) return "auth_expired" to ""
            val sanitizedMsg = com.example.security.LogSanitizer.sanitize(err.message.orEmpty())
            val detailAfterCode = Regex("""code=-?\d+\s*:\s*(.+)""")
                .find(sanitizedMsg)?.groupValues?.get(1)
                ?.trim()
                ?.replace(Regex("""\s+"""), "_")
                ?.replace(Regex("""[^A-Za-z0-9_:.\[\]-]+"""), "")
                ?.take(40)
                .orEmpty()
            Regex("""HTTP\s*(\d{3})""").find(sanitizedMsg)?.let {
                return "http_${it.groupValues[1]}" to detailAfterCode
            }
            Regex("""code=(-?\d+)""").find(sanitizedMsg)?.let {
                return "code_${it.groupValues[1]}" to detailAfterCode
            }
            if (sanitizedMsg.contains("Invalid MISS ticket", ignoreCase = true)) {
                val afterParen = sanitizedMsg.substringAfter("(", "")
                val fieldHint = afterParen.substringBefore(")", afterParen)
                    .replace(Regex("""\s+"""), ",")
                    .take(40)
                return "invalid_fields" to fieldHint
            }
            if (sanitizedMsg.contains("Missing MISS vendor", ignoreCase = true)) {
                return "missing_vendor" to ""
            }
            return err.javaClass.simpleName to ""
        }
    }

    class Factory(private val app: com.example.MiCameraApp) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = MiCameraViewModel(
            vaultStore = app.vaultStore,
            qrAuthClient = app.qrAuthClient,
            cloudApi = app.cloudApi,
            appUpdater = app.appUpdater,
            overlayPipController = app.overlayPipController,
        ) as T
    }
}
