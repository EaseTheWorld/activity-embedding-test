package com.example.lifecycleapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.window.SurfaceSyncGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.window.layout.WindowMetricsCalculator
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.CopyOnWriteArrayList

private const val OPAQUE_BG_TAG = "OpaqueBgTest"
private const val CROSS_PROC_TAG = "CrossProcBgTest"

/**
 * In-process & cross-process synchronous controller for toggling the shared full-screen background.
 * On API 34+, wraps all visible participating Views' AttachedSurfaceControls in a single
 * [SurfaceSyncGroup] and forwards `mISurfaceSyncGroup` Binder via ContentProvider.call()
 * to external APK processes so Host (Left) and External APK (Right) commit atomically on the same VSYNC.
 */
object SharedBackgroundController {
    var isEnabled: Boolean = false
        private set

    var styleIndex: Int = 0
        private set

    var syncWithExternalApk: Boolean = false

    private val visibleViews = CopyOnWriteArrayList<View>()
    private var bypassInitialized = false

    private fun ensureHiddenApiBypass() {
        if (!bypassInitialized && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/window/")
                bypassInitialized = true
            } catch (e: Throwable) {
                Log.w(CROSS_PROC_TAG, "[Host] HiddenApiBypass init warning: $e")
            }
        }
    }

    fun registerVisibleView(view: View) {
        if (!visibleViews.contains(view)) {
            visibleViews.add(view)
        }
    }

    fun unregisterVisibleView(view: View) {
        visibleViews.remove(view)
    }

    fun toggleEnabled(context: Context) {
        isEnabled = !isEnabled
        Log.d(OPAQUE_BG_TAG, "[Controller] toggleEnabled -> isEnabled=$isEnabled (visibleViews=${visibleViews.size}, ext=$syncWithExternalApk)")
        invalidateAllSynchronized(context)
    }

    fun cycleStyle(context: Context) {
        styleIndex = (styleIndex + 1) % 2
        if (!isEnabled) isEnabled = true
        Log.d(OPAQUE_BG_TAG, "[Controller] cycleStyle -> styleIndex=$styleIndex (visibleViews=${visibleViews.size}, ext=$syncWithExternalApk)")
        invalidateAllSynchronized(context)
    }

    private fun extractSyncGroupBinder(syncGroup: SurfaceSyncGroup): IBinder? {
        ensureHiddenApiBypass()
        return try {
            val field = SurfaceSyncGroup::class.java.getDeclaredField("mISurfaceSyncGroup")
            field.isAccessible = true
            val iSyncGroup = field.get(syncGroup) as? IInterface
            iSyncGroup?.asBinder()
        } catch (t: Throwable) {
            Log.e(CROSS_PROC_TAG, "[Host] Failed to extract mISurfaceSyncGroup binder: $t", t)
            null
        }
    }

    private fun invalidateAllSynchronized(context: Context) {
        val targets = visibleViews.filter { it.isAttachedToWindow && it.visibility == View.VISIBLE }
        val needSyncGroup = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            targets.isNotEmpty()

        if (needSyncGroup) {
            val syncGroup = SurfaceSyncGroup("SharedBgSync")
            var addedCount = 0
            for (view in targets) {
                val asc = view.rootSurfaceControl
                if (asc != null) {
                    val added = syncGroup.add(asc, Runnable {
                        view.invalidate()
                    })
                    if (added) addedCount++
                    Log.d(OPAQUE_BG_TAG, "[Controller] SurfaceSyncGroup.add(${view.context.javaClass.simpleName}) -> $added")
                } else {
                    view.invalidate()
                }
            }

            // Always sync state (and join SurfaceSyncGroup if an external Activity is currently visible)
            val hostBinder = extractSyncGroupBinder(syncGroup)
            try {
                val extras = Bundle().apply {
                    putBoolean("enabled", isEnabled)
                    putInt("style", styleIndex)
                    if (hostBinder != null) {
                        putBinder("sync_group", hostBinder)
                    }
                }
                val res = context.contentResolver.call(
                    Uri.parse("content://com.example.carsettings.provider.light"),
                    "sync_background",
                    null,
                    extras
                )
                val extSynced = res?.getBoolean("synced", false) ?: false
                Log.d(
                    CROSS_PROC_TAG,
                    "[Host PID=${android.os.Process.myPid()}] IPC sync_background -> synced=$extSynced"
                )
            } catch (e: Throwable) {
                Log.d(CROSS_PROC_TAG, "[Host] External light provider unavailable: ${e.message}")
            }

            syncGroup.markSyncReady()
            Log.d(OPAQUE_BG_TAG, "[Controller] SurfaceSyncGroup.markSyncReady() (added=$addedCount)")
        } else {
            targets.forEach { it.invalidate() }
        }
    }
}

/**
 * Draws a single full-screen Drawable aligned to global screen coordinates across
 * separate opaque Split Activity windows (List + Detail) by translating the Canvas
 * by (-viewScreenX, -viewScreenY).
 */
class WindowAlignedBackgroundDrawable(
    private val hostView: View
) : Drawable() {

    private val loc = IntArray(2)
    private val gradPaint = Paint()
    private val linePaint = Paint().apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 12f
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 72f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    override fun draw(canvas: Canvas) {
        if (!SharedBackgroundController.isEnabled) {
            canvas.drawColor(Color.parseColor("#FFF5F5F5"))
            return
        }

        val maxBounds = WindowMetricsCalculator.getOrCreate()
            .computeMaximumWindowMetrics(hostView.context).bounds
        val fullW = maxBounds.width().toFloat()
        val fullH = maxBounds.height().toFloat()

        hostView.getLocationOnScreen(loc)
        val offsetX = loc[0].toFloat()
        val offsetY = loc[1].toFloat()

        canvas.save()
        canvas.translate(-offsetX, -offsetY)

        val colors = if (SharedBackgroundController.styleIndex == 0) {
            intArrayOf(
                Color.parseColor("#FF1A237E"),
                Color.parseColor("#FF00897B"),
                Color.parseColor("#FFFF6F00"),
                Color.parseColor("#FFC2185B")
            )
        } else {
            intArrayOf(
                Color.parseColor("#FF4A148C"),
                Color.parseColor("#FFD50000"),
                Color.parseColor("#FFFFD600"),
                Color.parseColor("#FF00C853")
            )
        }

        gradPaint.shader = LinearGradient(
            0f, 0f, fullW, fullH,
            colors, null, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, fullW, fullH, gradPaint)

        // Continuous diagonal stripes spanning full screen width
        var x = -fullH
        while (x < fullW) {
            canvas.drawLine(x, 0f, x + fullH, fullH, linePaint)
            x += 180f
        }

        canvas.drawText(
            "OPAQUE OFFSET SHARED BG (${fullW.toInt()}x${fullH.toInt()})",
            fullW / 2f,
            fullH / 2f,
            textPaint
        )

        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/**
 * Base class for opaque Activities participating in WindowAlignedBackgroundDrawable.
 */
abstract class BaseOpaqueBgTestActivity : AppCompatActivity() {

    private lateinit var bgRootView: View

    protected fun attachSharedBackground(rootView: View) {
        bgRootView = rootView
        rootView.background = WindowAlignedBackgroundDrawable(rootView)
    }

    override fun onStart() {
        super.onStart()
        Log.d(OPAQUE_BG_TAG, "[${javaClass.simpleName}] onStart")
        if (::bgRootView.isInitialized) {
            SharedBackgroundController.registerVisibleView(bgRootView)
            bgRootView.invalidate()
        }
    }

    override fun onResume() {
        super.onResume()
        Log.d(OPAQUE_BG_TAG, "[${javaClass.simpleName}] onResume")
        if (::bgRootView.isInitialized) bgRootView.invalidate()
    }

    override fun onPause() { super.onPause(); Log.d(OPAQUE_BG_TAG, "[${javaClass.simpleName}] onPause") }

    override fun onStop() {
        if (::bgRootView.isInitialized) {
            SharedBackgroundController.unregisterVisibleView(bgRootView)
        }
        Log.d(OPAQUE_BG_TAG, "[${javaClass.simpleName}] onStop")
        super.onStop()
    }

    override fun onDestroy() {
        if (::bgRootView.isInitialized) {
            SharedBackgroundController.unregisterVisibleView(bgRootView)
        }
        Log.d(OPAQUE_BG_TAG, "[${javaClass.simpleName}] onDestroy")
        super.onDestroy()
    }
}

/**
 * Opaque Primary (Left 35%) Split Activity.
 */
class OpaqueBgListActivity : BaseOpaqueBgTestActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(OPAQUE_BG_TAG, "[OpaqueBgListActivity] onCreate")
        SplitInitializer.ensureInitialized(this, targetOverlayMode = false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@OpaqueBgListActivity).apply {
                text = "LEFT LIST (Host PID=${android.os.Process.myPid()}, Opaque 35%)"
                textSize = 24f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                setPadding(24, 24, 24, 24)
            })

            addView(Button(this@OpaqueBgListActivity).apply {
                text = "Toggle Shared Background"
                setOnClickListener {
                    SharedBackgroundController.toggleEnabled(this@OpaqueBgListActivity)
                }
            })

            addView(Button(this@OpaqueBgListActivity).apply {
                text = "Cycle Style"
                setOnClickListener {
                    SharedBackgroundController.cycleStyle(this@OpaqueBgListActivity)
                }
            })

            addView(Button(this@OpaqueBgListActivity).apply {
                text = "Push External 1"
                setOnClickListener {
                    startActivity(
                        Intent().setComponent(
                            ComponentName(
                                "com.example.carsettings.light",
                                "com.example.feature.light.ExternalOpaqueBgActivity"
                            )
                        )
                    )
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })

            addView(Button(this@OpaqueBgListActivity).apply {
                text = "Push External 2"
                setOnClickListener {
                    startActivity(
                        Intent().setComponent(
                            ComponentName(
                                "com.example.carsettings.light",
                                "com.example.feature.light.ExternalOpaqueBg2Activity"
                            )
                        )
                    )
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })

            addView(Button(this@OpaqueBgListActivity).apply {
                text = "Push Internal 2"
                setOnClickListener {
                    startActivity(Intent(this@OpaqueBgListActivity, OpaqueBgDetail2Activity::class.java))
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })
        }
        setContentView(root)
        attachSharedBackground(root)

        if (savedInstanceState == null) {
            val launchExternal = intent?.getBooleanExtra("launch_external", false) == true
            SharedBackgroundController.syncWithExternalApk = launchExternal
            if (launchExternal) {
                val extIntent = Intent().setComponent(
                    ComponentName(
                        "com.example.carsettings.light",
                        "com.example.feature.light.ExternalOpaqueBgActivity"
                    )
                )
                startActivity(extIntent)
            } else {
                startActivity(Intent(this, OpaqueBgDetailActivity::class.java))
            }
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

/**
 * Opaque Secondary (Right 65%) Split Activity #1.
 */
class OpaqueBgDetailActivity : BaseOpaqueBgTestActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(OPAQUE_BG_TAG, "[OpaqueBgDetailActivity] onCreate")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@OpaqueBgDetailActivity).apply {
                text = "RIGHT DETAIL 1 (Opaque Secondary 65%)"
                textSize = 26f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(180, 0, 0, 128))
                setPadding(24, 24, 24, 24)
            })
        }
        setContentView(root)
        attachSharedBackground(root)
    }
}

/**
 * Opaque Secondary (Right 65%) Split Activity #2 (stacked on Detail #1).
 */
class OpaqueBgDetail2Activity : BaseOpaqueBgTestActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(OPAQUE_BG_TAG, "[OpaqueBgDetail2Activity] onCreate")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(40, 80, 40, 120)

            addView(TextView(this@OpaqueBgDetail2Activity).apply {
                text = "RIGHT DETAIL 2 (Stacked Opaque — Detail 1 should hit onStop!)"
                textSize = 26f
                setTextColor(Color.YELLOW)
                setBackgroundColor(Color.argb(200, 128, 0, 0))
                setPadding(24, 24, 24, 24)
            })
        }
        setContentView(root)
        attachSharedBackground(root)
    }
}
