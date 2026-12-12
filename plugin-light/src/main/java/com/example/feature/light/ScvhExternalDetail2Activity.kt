package com.example.feature.light

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

private const val EXT_SCVH_TAG = "ScvhBgTest"

/**
 * Clean minimal External APK Detail 2 Activity using Host-rendered SurfaceControlViewHost.
 *
 * - Zero background drawing code, zero Drawable resources, zero Hidden APIs.
 * - Activity remains OPAQUE (normal onStop() lifecycle).
 * - Handles initial creation, resize/rotation relayout, visibility sync, and release cleanly.
 */
@SuppressLint("NewApi")
class ScvhExternalDetail2Activity : AppCompatActivity() {

    private companion object {
        val HOST_BG_URI: Uri = Uri.parse("content://com.example.lifecycleapp.bg_provider")
    }

    private lateinit var bgSurfaceView: SurfaceView
    private var currentTokenId: String? = null
    private val loc = IntArray(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(EXT_SCVH_TAG, "[ScvhExternalDetail2Activity PID=${android.os.Process.myPid()}] onCreate")

        val root = FrameLayout(this)

        bgSurfaceView = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    if (width <= 0 || height <= 0) return
                    val existingToken = currentTokenId
                    if (existingToken == null) {
                        requestHostBackgroundSurface(width, height)
                    } else {
                        relayoutHostBackgroundSurface(existingToken, width, height)
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            })
        }
        root.addView(bgSurfaceView, FrameLayout.LayoutParams(-1, -1))

        // Foreground UI overlay (in Compose: ComposeView with Scaffold/Surface containerColor = Color.Transparent)
        val foregroundUi = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ScvhExternalDetail2Activity).apply {
                text = "EXTERNAL APK DETAIL 2 (PID=${android.os.Process.myPid()}, Host-rendered Single Drawable SCVH)"
                textSize = 26f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(190, 0, 100, 0))
                setPadding(24, 24, 24, 24)
            })
        }
        root.addView(foregroundUi, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun requestHostBackgroundSurface(width: Int, height: Int) {
        val hostToken = bgSurfaceView.hostToken ?: return
        bgSurfaceView.getLocationOnScreen(loc)

        try {
            val args = Bundle().apply {
                putBinder("host_token", hostToken)
                putInt("display_id", display?.displayId ?: 0)
                putInt("width", width)
                putInt("height", height)
                putInt("offset_x", loc[0])
                putInt("offset_y", loc[1])
            }
            val result = contentResolver.call(HOST_BG_URI, "create_bg_surface", null, args)
            val tokenId = result?.getString("token_id")
            val surfacePackage = result?.getParcelable(
                "surface_package",
                SurfaceControlViewHost.SurfacePackage::class.java
            )

            if (tokenId != null && surfacePackage != null) {
                currentTokenId = tokenId
                bgSurfaceView.setChildSurfacePackage(surfacePackage)
                Log.d(
                    EXT_SCVH_TAG,
                    "[External PID=${android.os.Process.myPid()}] Attached host SurfacePackage " +
                        "token=$tokenId size=${width}x${height} offset=(${loc[0]},${loc[1]})"
                )
            }
        } catch (t: Throwable) {
            Log.e(EXT_SCVH_TAG, "[External] Failed to request SurfacePackage: $t", t)
        }
    }

    private fun relayoutHostBackgroundSurface(tokenId: String, width: Int, height: Int) {
        bgSurfaceView.getLocationOnScreen(loc)
        runCatching {
            contentResolver.call(
                HOST_BG_URI,
                "relayout_bg_surface",
                null,
                Bundle().apply {
                    putString("token_id", tokenId)
                    putInt("width", width)
                    putInt("height", height)
                    putInt("offset_x", loc[0])
                    putInt("offset_y", loc[1])
                }
            )
        }
    }

    private fun notifyVisibilityToHost(visible: Boolean) {
        val tokenId = currentTokenId ?: return
        runCatching {
            contentResolver.call(
                HOST_BG_URI,
                "set_surface_visible",
                null,
                Bundle().apply {
                    putString("token_id", tokenId)
                    putBoolean("visible", visible)
                }
            )
        }
    }

    override fun onStart() {
        super.onStart()
        notifyVisibilityToHost(true)
    }

    override fun onStop() {
        notifyVisibilityToHost(false)
        super.onStop()
    }

    override fun onDestroy() {
        val tokenId = currentTokenId
        currentTokenId = null
        if (tokenId != null) {
            runCatching {
                contentResolver.call(
                    HOST_BG_URI,
                    "release_bg_surface",
                    null,
                    Bundle().apply { putString("token_id", tokenId) }
                )
            }
        }
        super.onDestroy()
    }
}
