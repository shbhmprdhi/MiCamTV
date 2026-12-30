package com.example.ui.screens

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Stably-keyed TextureView surface wrapper for a single camera.
 * Caller MUST wrap in `key(cameraId)` so layout swaps never detach or stall MediaCodec.
 */
@Composable
fun CameraVideoSurface(
    cameraId: String,
    cameraName: String,
    onSurfaceChanged: (cameraId: String, surface: Surface?) -> Unit,
    modifier: Modifier = Modifier,
    onSurfaceDestroyed: ((cameraId: String) -> Unit)? = null,
) {
    val holder = remember(cameraId) {
        object {
            var surface: Surface? = null
        }
    }

    DisposableEffect(cameraId) {
        onDispose {
            onSurfaceChanged(cameraId, null)
            holder.surface?.release()
            holder.surface = null
        }
    }

    AndroidView(
        modifier = modifier.semantics {
            contentDescription = "$cameraName live feed"
        },
        factory = { context ->
            TextureView(context).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        holder.surface?.release()
                        val s = Surface(st)
                        holder.surface = s
                        onSurfaceChanged(cameraId, s)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        // MediaCodec scales smoothly to the TextureView surface buffer.
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onSurfaceDestroyed?.invoke(cameraId)
                        onSurfaceChanged(cameraId, null)
                        holder.surface?.release()
                        holder.surface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
    )
}
