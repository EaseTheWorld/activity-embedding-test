package com.example.feature.light

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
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
import androidx.window.layout.WindowMetricsCalculator

private const val EXT_SCVH_TAG = "ScvhBgTest"

/**
 * External APK Detail 2 Activity (Compose UI):
 * - Bottom layer: <SurfaceView> hosting Host-rendered SurfaceControlViewHost background.
 * - Top layer: ComposeView (transparent) with a Compose TitleBar whose left slot renders
 *   the Host [RemoteViews] received directly in `startActivity(intent)` extras.
 * - Automatically shows the leading RemoteViews ("More icon + Title") when display width is
 *   narrow (< breakpointDp, List hidden) and hides it when wide (>= breakpointDp, List visible),
 *   pulling/pushing the right title area automatically.
 */
@SuppressLint("NewApi")
class ScvhExternalDetail2Activity : AppCompatActivity() {

    private companion object {
        val HOST_BG_URI: Uri = Uri.parse("content://com.example.lifecycleapp.bg_provider")
        const val EXTRA_HEADER_REMOTE_VIEWS = "extra_header_remote_views"
        const val EXTRA_HEADER_BREAKPOINT_DP = "extra_header_breakpoint_dp"
        const val DEFAULT_BREAKPOINT_DP = 840
    }

    private lateinit var bgSurfaceView: SurfaceView
    private var currentTokenId: String? = null
    private val loc = IntArray(2)

    private var headerRemoteViews: RemoteViews? = null
    private var headerBreakpointDp: Int = DEFAULT_BREAKPOINT_DP
    private val isNarrowState = mutableStateOf(false)

    private fun updateNarrowState() {
        val maxWidthPx = WindowMetricsCalculator.getOrCreate()
            .computeMaximumWindowMetrics(this).bounds.width()
        val maxWidthDp = (maxWidthPx / resources.displayMetrics.density).toInt()
        isNarrowState.value = maxWidthDp < headerBreakpointDp
        Log.d(
            EXT_SCVH_TAG,
            "[External Detail2 PID=${android.os.Process.myPid()}] " +
                "updateNarrowState: maxWidthDp=$maxWidthDp < $headerBreakpointDp -> isNarrow=${isNarrowState.value}"
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(EXT_SCVH_TAG, "[ScvhExternalDetail2Activity PID=${android.os.Process.myPid()}] onCreate")

        headerRemoteViews = intent?.getParcelableExtra(EXTRA_HEADER_REMOTE_VIEWS, RemoteViews::class.java)
        headerBreakpointDp = intent?.getIntExtra(EXTRA_HEADER_BREAKPOINT_DP, DEFAULT_BREAKPOINT_DP)
            ?: DEFAULT_BREAKPOINT_DP
        updateNarrowState()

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

        val composeView = ComposeView(this).apply {
            setContent {
                ExternalDetail2ComposeContent(
                    pid = android.os.Process.myPid(),
                    showLeadingRemoteViews = isNarrowState.value,
                    remoteViews = headerRemoteViews
                )
            }
        }
        root.addView(composeView, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNarrowState()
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

@Composable
private fun ExternalDetail2ComposeContent(
    pid: Int,
    showLeadingRemoteViews: Boolean,
    remoteViews: RemoteViews?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Transparent)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xCC111827))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showLeadingRemoteViews && remoteViews != null) {
                AndroidView(
                    modifier = Modifier.wrapContentSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                            addView(remoteViews.apply(ctx, this))
                        }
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
                    text = "Detail 2 (External PID=$pid — Right Area)",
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
                text = "EXTERNAL APK DETAIL 2 (PID=$pid)\nisNarrow=$showLeadingRemoteViews",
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
