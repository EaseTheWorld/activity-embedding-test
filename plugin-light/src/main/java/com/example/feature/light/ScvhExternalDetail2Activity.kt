package com.example.feature.light

import android.annotation.SuppressLint
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

private const val EXT_SCVH_TAG = "ScvhBgTest"

/**
 * External APK Detail 2 Activity (Compose UI):
 * - Bottom layer: <SurfaceView> hosting Host-rendered SurfaceControlViewHost background.
 * - Top layer: ComposeView (transparent) with a Compose TitleBar whose left slot renders
 *   a Host-provided [RemoteViews] (Image + TextButton -> PendingIntent to ListOverlayActivity).
 *   When Host updates RemoteViews text or visibility (VISIBLE <-> GONE), the right side of the
 *   Compose TitleBar automatically reflows (pushes/pulls).
 */
@SuppressLint("NewApi")
class ScvhExternalDetail2Activity : AppCompatActivity() {

    private companion object {
        val HOST_BG_URI: Uri = Uri.parse("content://com.example.lifecycleapp.bg_provider")
        val HOST_TITLE_RV_URI: Uri = Uri.parse("content://com.example.lifecycleapp.bg_provider/title_leading")
    }

    private lateinit var bgSurfaceView: SurfaceView
    private var currentTokenId: String? = null
    private val loc = IntArray(2)

    private val titleRemoteViewsState = mutableStateOf<Pair<Int, RemoteViews?>>(0 to null)
    private var rvVersion = 0

    private val titleRvObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            fetchTitleRemoteViewsFromHost()
        }
    }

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

        fetchTitleRemoteViewsFromHost()
        contentResolver.registerContentObserver(HOST_TITLE_RV_URI, false, titleRvObserver)

        val composeView = ComposeView(this).apply {
            setContent {
                val (version, remoteViews) = titleRemoteViewsState.value
                ExternalDetail2ComposeContent(
                    pid = android.os.Process.myPid(),
                    rvVersion = version,
                    remoteViews = remoteViews
                )
            }
        }
        root.addView(composeView, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun fetchTitleRemoteViewsFromHost() {
        runCatching {
            val res = contentResolver.call(HOST_BG_URI, "get_title_remote_views", null, null)
            val rv = res?.getParcelable("remote_views", RemoteViews::class.java)
            rvVersion++
            titleRemoteViewsState.value = rvVersion to rv
            Log.d(EXT_SCVH_TAG, "[External PID=${android.os.Process.myPid()}] Fetched Host RemoteViews v$rvVersion (nonNull=${rv != null})")
        }.onFailure { e ->
            Log.e(EXT_SCVH_TAG, "[External] Failed to fetch Host RemoteViews: $e", e)
        }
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
        contentResolver.unregisterContentObserver(titleRvObserver)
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

@Composable
private fun ExternalDetail2ComposeContent(
    pid: Int,
    rvVersion: Int,
    remoteViews: RemoteViews?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Transparent)
    ) {
        // Compose TitleBar: Left = Host RemoteViews (wrap_content), Right = Auto-reflowing Title Box
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xCC111827))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (remoteViews != null) {
                AndroidView(
                    modifier = Modifier.wrapContentSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        }
                    },
                    update = { container ->
                        val applied = remoteViews.apply(container.context, container)
                        container.removeAllViews()
                        container.addView(applied)
                        container.visibility = applied.visibility
                        container.requestLayout()
                        Log.d(EXT_SCVH_TAG, "[External Detail2 TitleBar] Applied RemoteViews v$rvVersion (vis=${applied.visibility})")
                    }
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0x55FFFFFF), RoundedCornerShape(10.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "Detail 2 (External PID=$pid Compose TitleBar — Right Area Reflows)",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "EXTERNAL APK DETAIL 2 (PID=$pid)\nTap RemoteViews button on top-left -> launches ListOverlayActivity!",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(Color(0xBB065F46), RoundedCornerShape(12.dp))
                    .padding(24.dp)
            )
        }
    }
}
