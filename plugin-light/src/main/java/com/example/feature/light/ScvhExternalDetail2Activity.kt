package com.example.feature.light

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.window.layout.WindowMetricsCalculator
import com.example.lifecycleapp.IBackgroundSurfaceService

private const val EXT_SCVH_TAG = "ScvhBgTest"

/**
 * External APK Detail 2 Activity (Compose UI) using textbook `bindService` + AIDL:
 * - Binds to Host `HostBackgroundSurfaceService` with `Context.BIND_AUTO_CREATE` so Host
 *   stays elevated while External Detail 2 is foreground (Narrow mode LMK protection).
 * - Coordinates async `onServiceConnected()` and `surfaceChanged()` cleanly via `syncSurfaceWithService()`.
 * - Auto-rebinds and re-attaches `SurfacePackage` on `onBindingDied()` if Host ever crashes.
 * - Renders Host leading [RemoteViews] from `startActivity` Intent extra in Narrow mode.
 */
@SuppressLint("NewApi")
class ScvhExternalDetail2Activity : AppCompatActivity() {

    private companion object {
        const val HOST_PACKAGE = "com.example.lifecycleapp"
        const val ACTION_BG_SURFACE_SERVICE = "com.example.lifecycleapp.ACTION_BG_SURFACE_SERVICE"
        const val EXTRA_HEADER_REMOTE_VIEWS = "extra_header_remote_views"
        const val EXTRA_HEADER_BREAKPOINT_DP = "extra_header_breakpoint_dp"
        const val DEFAULT_BREAKPOINT_DP = 840
    }

    private lateinit var bgSurfaceView: SurfaceView
    private var bgService: IBackgroundSurfaceService? = null
    private var isServiceBound: Boolean = false
    private var currentTokenId: String? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var isStartedNow: Boolean = false
    private val loc = IntArray(2)

    private var headerRemoteViews: RemoteViews? = null
    private var headerBreakpointDp: Int = DEFAULT_BREAKPOINT_DP
    private val isNarrowState = mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bgService = IBackgroundSurfaceService.Stub.asInterface(service)
            Log.d(EXT_SCVH_TAG, "[External PID=${android.os.Process.myPid()}] onServiceConnected -> syncing surface")
            syncSurfaceWithService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(EXT_SCVH_TAG, "[External PID=${android.os.Process.myPid()}] onServiceDisconnected")
            bgService = null
            currentTokenId = null
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(EXT_SCVH_TAG, "[External PID=${android.os.Process.myPid()}] onBindingDied -> auto rebinding Host service")
            bgService = null
            currentTokenId = null
            unbindHostService()
            if (!isFinishing && !isDestroyed) {
                bindHostService()
            }
        }
    }

    private fun bindHostService() {
        if (isServiceBound) return
        val bindIntent = Intent(ACTION_BG_SURFACE_SERVICE).setPackage(HOST_PACKAGE)
        isServiceBound = bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        Log.d(EXT_SCVH_TAG, "[External PID=${android.os.Process.myPid()}] bindService(BIND_AUTO_CREATE) -> $isServiceBound")
    }

    private fun unbindHostService() {
        if (!isServiceBound) return
        isServiceBound = false
        runCatching { unbindService(serviceConnection) }
    }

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
                    surfaceWidth = width
                    surfaceHeight = height
                    syncSurfaceWithService()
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
        bindHostService()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNarrowState()
    }

    /**
     * Called when EITHER `onServiceConnected()` OR `surfaceChanged()` completes.
     * Ensures creation or relayout happens reliably regardless of callback ordering.
     */
    private fun syncSurfaceWithService() {
        val service = bgService ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val hostToken = bgSurfaceView.hostToken ?: return
        bgSurfaceView.getLocationOnScreen(loc)

        val existingToken = currentTokenId
        try {
            if (existingToken == null) {
                val result = service.createBgSurface(
                    hostToken,
                    display?.displayId ?: 0,
                    surfaceWidth,
                    surfaceHeight,
                    loc[0],
                    loc[1]
                )
                val tokenId = result?.getString("token_id")
                val surfacePackage = result?.getParcelable(
                    "surface_package",
                    SurfaceControlViewHost.SurfacePackage::class.java
                )
                if (tokenId != null && surfacePackage != null) {
                    currentTokenId = tokenId
                    bgSurfaceView.setChildSurfacePackage(surfacePackage)
                    service.setSurfaceVisible(tokenId, isStartedNow)
                    Log.d(
                        EXT_SCVH_TAG,
                        "[External PID=${android.os.Process.myPid()}] Attached AIDL SurfacePackage " +
                            "token=$tokenId size=${surfaceWidth}x${surfaceHeight} offset=(${loc[0]},${loc[1]})"
                    )
                }
            } else {
                service.relayoutBgSurface(existingToken, surfaceWidth, surfaceHeight, loc[0], loc[1])
            }
        } catch (t: Throwable) {
            Log.e(EXT_SCVH_TAG, "[External] AIDL syncSurfaceWithService failed: $t", t)
        }
    }

    private fun notifyVisibilityToHost(visible: Boolean) {
        val tokenId = currentTokenId ?: return
        runCatching { bgService?.setSurfaceVisible(tokenId, visible) }
    }

    override fun onStart() {
        super.onStart()
        isStartedNow = true
        notifyVisibilityToHost(true)
    }

    override fun onStop() {
        isStartedNow = false
        notifyVisibilityToHost(false)
        super.onStop()
    }

    override fun onDestroy() {
        val tokenId = currentTokenId
        currentTokenId = null
        if (tokenId != null) {
            runCatching { bgService?.releaseBgSurface(tokenId) }
        }
        bgService = null
        unbindHostService()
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

        var showLocalDialog by remember { mutableStateOf(false) }
        var lastDialogResult by remember { mutableStateOf("None") }

        val fullTaskDialogLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val choice = result.data?.getStringExtra("extra_result_choice") ?: "NONE"
            lastDialogResult = "resultCode=${result.resultCode}, choice=$choice"
            Log.d(EXT_SCVH_TAG, "[External Detail2] FullTaskDialog result -> $lastDialogResult")
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "EXTERNAL APK DETAIL 2 (PID=$pid, AIDL Bound Service)\nisNarrow=$showLeadingRemoteViews\nLast Dialog Result: $lastDialogResult",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(Color(0xBB065F46), RoundedCornerShape(12.dp))
                    .padding(24.dp)
            )
            Spacer(modifier = Modifier.height(20.dp))
            Button(onClick = { showLocalDialog = true }) {
                Text("1. Show Local Compose AlertDialog (Right 65% only)")
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(onClick = {
                val intent = Intent("com.example.carsettings.ACTION_FULL_TASK_DIALOG").apply {
                    setPackage("com.example.lifecycleapp")
                    putExtra("extra_title", "Reset Vehicle Lights?")
                    putExtra(
                        "extra_message",
                        "Launched from External APK Detail 2 via ActivityResultLauncher.\n" +
                            "Dim covers BOTH List + Detail, centered across the full app!"
                    )
                }
                fullTaskDialogLauncher.launch(intent)
            }) {
                Text("2. Show Full-Task DialogActivity (List + Detail Centered)")
            }
        }

        if (showLocalDialog) {
            AlertDialog(
                onDismissRequest = { showLocalDialog = false },
                title = { Text("Local Compose AlertDialog") },
                text = { Text("Notice: only Right 65% Detail pane is dimmed & centered; Left List is untouched!") },
                confirmButton = {
                    TextButton(onClick = {
                        lastDialogResult = "LOCAL_CONFIRMED"
                        showLocalDialog = false
                    }) { Text("OK") }
                },
                dismissButton = {
                    TextButton(onClick = { showLocalDialog = false }) { Text("Cancel") }
                }
            )
        }
    }
}
