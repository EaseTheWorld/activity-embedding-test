package com.example.feature.light

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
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
 * External APK Detail 2 Activity using SurfaceControlViewHost.
 *
 * Notice:
 * - ZERO background drawing code / resources / coordinate math in External APK!
 * - ZERO HiddenApiBypass or ISurfaceSyncGroup needed!
 * - Activity remains OPAQUE (normal onStop() lifecycle when Detail 1 is pushed on top).
 * - Simply places a <SurfaceView> at the bottom of its FrameLayout and attaches the
 *   Host-rendered SurfacePackage via setChildSurfacePackage().
 */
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
            setZOrderOnTop(false)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && currentTokenId == null && width > 0 && height > 0) {
                        requestHostBackgroundSurface(width, height)
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            })
        }
        root.addView(bgSurfaceView, FrameLayout.LayoutParams(-1, -1))

        // Foreground UI overlay (transparent background so the SurfaceView underneath shows through!)
        val foregroundUi = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ScvhExternalDetail2Activity).apply {
                text = "EXTERNAL APK DETAIL 2 (PID=${android.os.Process.myPid()}, Host-rendered SCVH SurfaceView)"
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val hostToken = bgSurfaceView.hostToken ?: return
        bgSurfaceView.getLocationOnScreen(loc)
        val displayId = display?.displayId ?: 0

        try {
            val args = Bundle().apply {
                putBinder("host_token", hostToken)
                putInt("display_id", displayId)
                putInt("width", width)
                putInt("height", height)
                putInt("offset_x", loc[0])
                putInt("offset_y", loc[1])
            }
            val result = contentResolver.call(HOST_BG_URI, "create_bg_surface", null, args)
            val tokenId = result?.getString("token_id")
            val surfacePackage: SurfaceControlViewHost.SurfacePackage? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    result?.getParcelable("surface_package", SurfaceControlViewHost.SurfacePackage::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    result?.getParcelable("surface_package")
                }

            if (tokenId != null && surfacePackage != null) {
                currentTokenId = tokenId
                bgSurfaceView.setChildSurfacePackage(surfacePackage)
                Log.d(
                    EXT_SCVH_TAG,
                    "[External PID=${android.os.Process.myPid()}] Attached host SurfacePackage " +
                        "token=$tokenId size=${width}x${height} offset=(${loc[0]},${loc[1]})"
                )
            } else {
                Log.w(EXT_SCVH_TAG, "[External] Host returned null SurfacePackage")
            }
        } catch (t: Throwable) {
            Log.e(EXT_SCVH_TAG, "[External] Failed to request SurfacePackage: $t", t)
        }
    }

    private fun notifyVisibilityToHost(visible: Boolean) {
        val tokenId = currentTokenId ?: return
        try {
            contentResolver.call(
                HOST_BG_URI,
                "set_surface_visible",
                null,
                Bundle().apply {
                    putString("token_id", tokenId)
                    putBoolean("visible", visible)
                }
            )
        } catch (_: Throwable) {
        }
    }

    override fun onStart() {
        super.onStart()
        Log.d(EXT_SCVH_TAG, "[ScvhExternalDetail2Activity PID=${android.os.Process.myPid()}] onStart")
        notifyVisibilityToHost(true)
    }

    override fun onStop() {
        Log.d(EXT_SCVH_TAG, "[ScvhExternalDetail2Activity PID=${android.os.Process.myPid()}] onStop")
        notifyVisibilityToHost(false)
        super.onStop()
    }

    override fun onDestroy() {
        val tokenId = currentTokenId
        currentTokenId = null
        if (tokenId != null) {
            try {
                contentResolver.call(
                    HOST_BG_URI,
                    "release_bg_surface",
                    null,
                    Bundle().apply { putString("token_id", tokenId) }
                )
            } catch (_: Throwable) {
            }
        }
        Log.d(EXT_SCVH_TAG, "[ScvhExternalDetail2Activity PID=${android.os.Process.myPid()}] onDestroy")
        super.onDestroy()
    }
}
