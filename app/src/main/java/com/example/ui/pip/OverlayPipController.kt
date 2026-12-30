package com.example.ui.pip

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Lightweight 16:9 corner floating mini-window (`TYPE_APPLICATION_OVERLAY`) used when Android TV
 * firmware reports `FEATURE_PICTURE_IN_PICTURE = false` (e.g., TCL Google TV Android 14).
 *
 * - Non-focusable & non-touch-modal so D-pad/OK/Back continue controlling the app underneath.
 * - Does NOT set FLAG_KEEP_SCREEN_ON.
 * - Holds only `applicationContext`, never an Activity reference.
 */
class OverlayPipController(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: FrameLayout? = null
    private var textureView: TextureView? = null
    private var badgeView: TextView? = null
    private var activeSurface: Surface? = null
    private var onSurfaceChangedCb: ((cameraId: String, surface: Surface?) -> Unit)? = null
    private var onSurfaceDestroyedCb: ((cameraId: String) -> Unit)? = null
    private var onSurfaceDetachedCb: ((cameraId: String, surface: Surface) -> Unit)? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    @Volatile
    var currentCameraId: String? = null
        private set

    fun canDrawOverlays(): Boolean = runCatching {
        Settings.canDrawOverlays(appContext)
    }.getOrDefault(false)

    fun showOrSwitch(
        cameraId: String,
        label: String,
        onSurfaceChanged: (cameraId: String, surface: Surface?) -> Unit,
        onSurfaceDestroyed: (cameraId: String) -> Unit,
        onSurfaceDetached: ((cameraId: String, surface: Surface) -> Unit)? = null,
    ): Boolean {
        if (!canDrawOverlays() || windowManager == null) return false

        val execute = {
            val prevCamId = currentCameraId
            val oldChangedCb = onSurfaceChangedCb
            val oldDetachedCb = onSurfaceDetachedCb
            onSurfaceChangedCb = onSurfaceChanged
            onSurfaceDestroyedCb = onSurfaceDestroyed
            onSurfaceDetachedCb = onSurfaceDetached
            currentCameraId = cameraId

            if (rootView == null) {
                createAndAttachWindow(label)
            } else {
                badgeView?.text = formatBadge(label)
                val liveSurface = activeSurface
                if (prevCamId != null && prevCamId != cameraId) {
                    if (liveSurface != null && oldDetachedCb != null) {
                        oldDetachedCb(prevCamId, liveSurface)
                    } else {
                        oldChangedCb?.invoke(prevCamId, null)
                    }
                }
                if (liveSurface != null && liveSurface.isValid) {
                    onSurfaceChanged(cameraId, liveSurface)
                }
            }
            isShowing = rootView != null
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            execute()
        } else {
            mainHandler.post { execute() }
        }
        return true
    }

    fun dismiss() {
        val execute = {
            val prevCamId = currentCameraId
            val changedCb = onSurfaceChangedCb
            val detachedCb = onSurfaceDetachedCb
            val oldSurface = activeSurface
            currentCameraId = null
            onSurfaceChangedCb = null
            onSurfaceDestroyedCb = null
            onSurfaceDetachedCb = null
            activeSurface = null
            isShowing = false

            if (prevCamId != null) {
                if (oldSurface != null && detachedCb != null) {
                    detachedCb(prevCamId, oldSurface)
                } else {
                    changedCb?.invoke(prevCamId, null)
                }
            }
            oldSurface?.let { runCatching { it.release() } }

            val view = rootView
            rootView = null
            textureView = null
            badgeView = null
            if (view != null && windowManager != null) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            execute()
        } else {
            mainHandler.post { execute() }
        }
    }

    private fun createAndAttachWindow(label: String) {
        val dm = appContext.resources.displayMetrics
        val minW = dp(240)
        val maxW = dp(380)
        val winWidth = (dm.widthPixels * 0.26f).toInt().coerceIn(minW, maxW)
        val winHeight = (winWidth * 9) / 16
        val margin = dp(24)
        val radius = dp(10).toFloat()

        val container = FrameLayout(appContext).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = radius
                setStroke(dp(1), Color.argb(96, 255, 255, 255))
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
            clipToOutline = true
        }

        val tv = TextureView(appContext).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    val old = activeSurface
                    val s = Surface(st)
                    activeSurface = s
                    val camId = currentCameraId
                    if (camId != null) {
                        onSurfaceChangedCb?.invoke(camId, s)
                    }
                    old?.let { runCatching { it.release() } }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    val camId = currentCameraId
                    val old = activeSurface
                    activeSurface = null
                    if (camId != null) {
                        onSurfaceDestroyedCb?.invoke(camId)
                        if (old != null && onSurfaceDetachedCb != null) {
                            onSurfaceDetachedCb?.invoke(camId, old)
                        } else {
                            onSurfaceChangedCb?.invoke(camId, null)
                        }
                    }
                    old?.let { runCatching { it.release() } }
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
        }

        val badge = TextView(appContext).apply {
            text = formatBadge(label)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.argb(150, 0, 0, 0))
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            }
        }

        container.addView(tv)
        container.addView(badge)

        val params = WindowManager.LayoutParams(
            winWidth,
            winHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = margin
            y = margin
        }

        try {
            windowManager?.addView(container, params)
            rootView = container
            textureView = tv
            badgeView = badge
        } catch (_: Throwable) {
            rootView = null
            textureView = null
            badgeView = null
        }
    }

    private fun formatBadge(label: String): String {
        val clean = label.trim().ifEmpty { "Mi Cam" }.take(14)
        return "$clean • 360p"
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            appContext.resources.displayMetrics,
        ).toInt()

    companion object {
        fun buildOverlayPermissionIntent(context: Context): Intent {
            val uri = Uri.parse("package:${context.packageName}")
            val overlayIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return if (overlayIntent.resolveActivity(context.packageManager) != null) {
                overlayIntent
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
    }
}
