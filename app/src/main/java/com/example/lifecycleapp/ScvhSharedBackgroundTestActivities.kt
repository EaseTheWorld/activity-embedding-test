package com.example.lifecycleapp

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.SurfaceControlViewHost
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.window.SurfaceSyncGroup
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.window.layout.WindowMetricsCalculator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val SCVH_TAG = "ScvhBgTest"

/**
 * Pure PUBLIC API (no HiddenApiBypass, no ISurfaceSyncGroup) controller that owns:
 * 1. Host internal Activity views (List, Detail1 BG Picker)
 * 2. SurfaceControlViewHost instances embedded inside External APK <SurfaceView>s (Detail2)
 *
 * Because EVERY surface (both Host Activities and External APK's embedded background Surface)
 * lives inside the Host process, public [SurfaceSyncGroup] synchronizes them atomically (0-frame desync)!
 */
object HostScvhController {
    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var styleIndex: Int = 0
        private set

    data class HostedBgEntry(
        val id: String,
        val host: SurfaceControlViewHost,
        val view: View,
        @Volatile var isVisible: Boolean = true
    )

    private val visibleInternalViews = CopyOnWriteArrayList<View>()
    private val hostedExternalBgs = ConcurrentHashMap<String, HostedBgEntry>()

    fun registerInternalView(view: View) {
        if (!visibleInternalViews.contains(view)) {
            visibleInternalViews.add(view)
        }
    }

    fun unregisterInternalView(view: View) {
        visibleInternalViews.remove(view)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun createHostedSurface(
        context: Context,
        hostToken: IBinder,
        displayId: Int,
        width: Int,
        height: Int,
        offsetX: Int,
        offsetY: Int
    ): Pair<String, SurfaceControlViewHost.SurfacePackage>? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(displayId) ?: dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return null

        val maxBounds = WindowMetricsCalculator.getOrCreate()
            .computeMaximumWindowMetrics(context).bounds
        val fullW = maxBounds.width().toFloat()
        val fullH = maxBounds.height().toFloat()

        val id = UUID.randomUUID().toString()
        val scvh = SurfaceControlViewHost(context, display, hostToken)
        val bgView = ScvhCanvasBackgroundView(
            context = context,
            fixedOffsetX = offsetX.toFloat(),
            fixedOffsetY = offsetY.toFloat(),
            fixedFullW = fullW,
            fixedFullH = fullH
        )
        scvh.setView(bgView, width, height)
        val pkg = scvh.surfacePackage ?: run {
            scvh.release()
            return null
        }

        hostedExternalBgs[id] = HostedBgEntry(id = id, host = scvh, view = bgView, isVisible = true)
        Log.d(
            SCVH_TAG,
            "[Host PID=${android.os.Process.myPid()}] Created SCVH id=$id size=${width}x${height} offset=($offsetX,$offsetY)"
        )
        return id to pkg
    }

    fun setHostedSurfaceVisible(id: String, visible: Boolean) {
        hostedExternalBgs[id]?.let { entry ->
            entry.isVisible = visible
            if (visible) {
                Handler(Looper.getMainLooper()).post { entry.view.invalidate() }
            }
            Log.d(SCVH_TAG, "[Host] SCVH id=$id isVisible=$visible")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun releaseHostedSurface(id: String) {
        hostedExternalBgs.remove(id)?.let { entry ->
            Handler(Looper.getMainLooper()).post {
                entry.host.release()
                Log.d(SCVH_TAG, "[Host] Released SCVH id=$id")
            }
        }
    }

    fun toggleEnabled() {
        isEnabled = !isEnabled
        Log.d(
            SCVH_TAG,
            "[HostController] toggleEnabled -> isEnabled=$isEnabled " +
                "(internal=${visibleInternalViews.size}, externalScvh=${hostedExternalBgs.size})"
        )
        invalidateAllSynchronized()
    }

    fun cycleStyle() {
        styleIndex = (styleIndex + 1) % 2
        if (!isEnabled) isEnabled = true
        Log.d(
            SCVH_TAG,
            "[HostController] cycleStyle -> styleIndex=$styleIndex " +
                "(internal=${visibleInternalViews.size}, externalScvh=${hostedExternalBgs.size})"
        )
        invalidateAllSynchronized()
    }

    private fun invalidateAllSynchronized() {
        val internalTargets = visibleInternalViews.filter { it.isAttachedToWindow && it.visibility == View.VISIBLE }
        val activeExternal = hostedExternalBgs.values.filter { it.isVisible }
        val stoppedExternal = hostedExternalBgs.values.filter { !it.isVisible }

        // Stopped external SCVHs (e.g. Detail2 underneath Detail1): invalidate immediately so
        // their buffer is already up-to-date the instant Back reveals Detail2!
        stoppedExternal.forEach { entry ->
            entry.view.invalidate()
            Log.d(SCVH_TAG, "[HostController] Pre-invalidated stopped SCVH id=${entry.id}")
        }

        val totalActive = internalTargets.size + activeExternal.size
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && totalActive > 1) {
            val syncGroup = SurfaceSyncGroup("HostScvhPublicSync")
            var addedCount = 0
            for (v in internalTargets) {
                val asc = v.rootSurfaceControl
                if (asc != null && syncGroup.add(asc, Runnable { v.invalidate() })) {
                    addedCount++
                } else {
                    v.invalidate()
                }
            }
            for (entry in activeExternal) {
                val asc = entry.view.rootSurfaceControl
                if (asc != null && syncGroup.add(asc, Runnable { entry.view.invalidate() })) {
                    addedCount++
                } else {
                    entry.view.invalidate()
                }
            }
            syncGroup.markSyncReady()
            Log.d(
                SCVH_TAG,
                "[HostController] Public SurfaceSyncGroup.markSyncReady() " +
                    "(added=$addedCount, internal=${internalTargets.size}, activeScvh=${activeExternal.size})"
            )
        } else {
            internalTargets.forEach { it.invalidate() }
            activeExternal.forEach { it.view.invalidate() }
        }
    }
}

/**
 * Shared drawing logic used by both internal Activities and external SurfaceControlViewHost views.
 */
private fun drawSharedBackgroundCanvas(
    canvas: Canvas,
    offsetX: Float,
    offsetY: Float,
    fullW: Float,
    fullH: Float
) {
    if (!HostScvhController.isEnabled) {
        canvas.drawColor(Color.parseColor("#FFF5F5F5"))
        return
    }

    val gradPaint = Paint()
    val linePaint = Paint().apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 12f
    }
    val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 72f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    canvas.save()
    canvas.translate(-offsetX, -offsetY)

    val colors = if (HostScvhController.styleIndex == 0) {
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

    gradPaint.shader = LinearGradient(0f, 0f, fullW, fullH, colors, null, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, fullW, fullH, gradPaint)

    var x = -fullH
    while (x < fullW) {
        canvas.drawLine(x, 0f, x + fullH, fullH, linePaint)
        x += 180f
    }

    canvas.drawText(
        "SCVH HOST-OWNED BG (${fullW.toInt()}x${fullH.toInt()})",
        fullW / 2f,
        fullH / 2f,
        textPaint
    )

    canvas.restore()
}

class ScvhCanvasBackgroundView(
    context: Context,
    private val fixedOffsetX: Float? = null,
    private val fixedOffsetY: Float? = null,
    private val fixedFullW: Float? = null,
    private val fixedFullH: Float? = null
) : View(context) {
    private val loc = IntArray(2)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val ox: Float
        val oy: Float
        val fw: Float
        val fh: Float
        if (fixedOffsetX != null && fixedOffsetY != null && fixedFullW != null && fixedFullH != null) {
            ox = fixedOffsetX
            oy = fixedOffsetY
            fw = fixedFullW
            fh = fixedFullH
        } else {
            val maxBounds = WindowMetricsCalculator.getOrCreate()
                .computeMaximumWindowMetrics(context).bounds
            getLocationOnScreen(loc)
            ox = loc[0].toFloat()
            oy = loc[1].toFloat()
            fw = maxBounds.width().toFloat()
            fh = maxBounds.height().toFloat()
        }
        drawSharedBackgroundCanvas(canvas, ox, oy, fw, fh)
    }
}

/**
 * Exported ContentProvider in Host app allowing external APKs to request a
 * Host-rendered [SurfaceControlViewHost.SurfacePackage] for their background SurfaceView.
 */
class HostSharedBackgroundProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.example.lifecycleapp.bg_provider"
        const val METHOD_CREATE_BG_SURFACE = "create_bg_surface"
        const val METHOD_SET_SURFACE_VISIBLE = "set_surface_visible"
        const val METHOD_RELEASE_BG_SURFACE = "release_bg_surface"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null

        when (method) {
            METHOD_CREATE_BG_SURFACE -> {
                val hostToken = extras?.getBinder("host_token") ?: return null
                val displayId = extras.getInt("display_id", Display.DEFAULT_DISPLAY)
                val width = extras.getInt("width", 0)
                val height = extras.getInt("height", 0)
                val offsetX = extras.getInt("offset_x", 0)
                val offsetY = extras.getInt("offset_y", 0)
                if (width <= 0 || height <= 0) return null

                val latch = CountDownLatch(1)
                var resultPair: Pair<String, SurfaceControlViewHost.SurfacePackage>? = null
                Handler(Looper.getMainLooper()).post {
                    try {
                        resultPair = HostScvhController.createHostedSurface(
                            context = ctx,
                            hostToken = hostToken,
                            displayId = displayId,
                            width = width,
                            height = height,
                            offsetX = offsetX,
                            offsetY = offsetY
                        )
                    } catch (t: Throwable) {
                        Log.e(SCVH_TAG, "[Provider] createHostedSurface failed: $t", t)
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(500, TimeUnit.MILLISECONDS)
                val pair = resultPair ?: return null
                return Bundle().apply {
                    putString("token_id", pair.first)
                    putParcelable("surface_package", pair.second)
                }
            }
            METHOD_SET_SURFACE_VISIBLE -> {
                val tokenId = extras?.getString("token_id") ?: return null
                val visible = extras.getBoolean("visible", true)
                HostScvhController.setHostedSurfaceVisible(tokenId, visible)
                return Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_RELEASE_BG_SURFACE -> {
                val tokenId = extras?.getString("token_id") ?: return null
                HostScvhController.releaseHostedSurface(tokenId)
                return Bundle().apply { putBoolean("ok", true) }
            }
        }
        return super.call(method, arg, extras)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/**
 * Left 35% Host List Activity for SCVH experiment.
 */
class ScvhListActivity : AppCompatActivity() {

    private lateinit var bgView: ScvhCanvasBackgroundView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(SCVH_TAG, "[ScvhListActivity PID=${android.os.Process.myPid()}] onCreate")
        SplitInitializer.ensureInitialized(this, targetOverlayMode = false)

        val frame = android.widget.FrameLayout(this)
        bgView = ScvhCanvasBackgroundView(this)
        frame.addView(bgView, android.widget.FrameLayout.LayoutParams(-1, -1))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ScvhListActivity).apply {
                text = "LEFT LIST (Host PID=${android.os.Process.myPid()}, SCVH)"
                textSize = 24f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                setPadding(24, 24, 24, 24)
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "Toggle Shared BG (from List)"
                setOnClickListener { HostScvhController.toggleEnabled() }
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "Cycle Style (from List)"
                setOnClickListener { HostScvhController.cycleStyle() }
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "Push Detail 1 (Internal BG Picker)"
                setOnClickListener {
                    startActivity(Intent(this@ScvhListActivity, ScvhBgPickerDetail1Activity::class.java))
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })
        }
        frame.addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)

        if (savedInstanceState == null) {
            // Start with External Detail 2 first so we can push Internal Detail 1 (BG Picker) on top!
            val extIntent = Intent().setComponent(
                ComponentName(
                    "com.example.carsettings.light",
                    "com.example.feature.light.ScvhExternalDetail2Activity"
                )
            )
            startActivity(extIntent)
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onStart() {
        super.onStart()
        HostScvhController.registerInternalView(bgView)
        bgView.invalidate()
    }

    override fun onStop() {
        HostScvhController.unregisterInternalView(bgView)
        super.onStop()
    }
}

/**
 * Right 65% Internal Detail 1 Activity containing the Background Picker UI!
 * Pushed on top of External Detail 2 -> user changes BG here -> presses Back -> External Detail 2 shows new BG!
 */
class ScvhBgPickerDetail1Activity : AppCompatActivity() {

    private lateinit var bgView: ScvhCanvasBackgroundView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(SCVH_TAG, "[ScvhBgPickerDetail1Activity PID=${android.os.Process.myPid()}] onCreate")

        val frame = android.widget.FrameLayout(this)
        bgView = ScvhCanvasBackgroundView(this)
        frame.addView(bgView, android.widget.FrameLayout.LayoutParams(-1, -1))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(80, 120, 80, 80)

            addView(TextView(this@ScvhBgPickerDetail1Activity).apply {
                text = "INTERNAL DETAIL 1 — BACKGROUND PICKER UI (Stacked over External Detail 2)"
                textSize = 26f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(190, 25, 25, 112))
                setPadding(28, 28, 28, 28)
            })

            addView(Button(this@ScvhBgPickerDetail1Activity).apply {
                text = "BG PICKER: Toggle ON / OFF"
                textSize = 20f
                setOnClickListener { HostScvhController.toggleEnabled() }
            })

            addView(Button(this@ScvhBgPickerDetail1Activity).apply {
                text = "BG PICKER: Switch Style (0 / 1)"
                textSize = 20f
                setOnClickListener { HostScvhController.cycleStyle() }
            })

            addView(Button(this@ScvhBgPickerDetail1Activity).apply {
                text = "Back to External Detail 2"
                textSize = 20f
                setOnClickListener { finish() }
            })
        }
        frame.addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
    }

    override fun onStart() {
        super.onStart()
        Log.d(SCVH_TAG, "[ScvhBgPickerDetail1Activity] onStart")
        HostScvhController.registerInternalView(bgView)
        bgView.invalidate()
    }

    override fun onStop() {
        Log.d(SCVH_TAG, "[ScvhBgPickerDetail1Activity] onStop")
        HostScvhController.unregisterInternalView(bgView)
        super.onStop()
    }
}
