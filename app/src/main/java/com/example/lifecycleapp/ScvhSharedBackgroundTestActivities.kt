package com.example.lifecycleapp

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.Uri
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.SurfaceSyncGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.window.layout.WindowMetricsCalculator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val SCVH_TAG = "ScvhBgTest"
private val DEFAULT_OFF_COLOR = Color.parseColor("#FFF5F5F5")

/**
 * Production-ready Host-side controller for a single shared background Drawable
 * spanning Left (List) and Right (Internal or External APK Detail) Split panes.
 *
 * - Pure public API (`SurfaceControlViewHost` + `SurfaceSyncGroup`, zero Hidden APIs).
 * - Caches a single [Drawable] instance (zero per-frame allocations in `onDraw`).
 * - Attaches `IBinder.DeathRecipient` (`linkToDeath`) to external `hostToken` so
 *   crashed external APKs never leak a `SurfaceControlViewHost`.
 * - Pre-invalidates stopped external SCVHs so Back navigation shows the new background on frame 0.
 */
@SuppressLint("NewApi")
object HostScvhController {
    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    private var cachedDrawable: Drawable? = null

    data class HostedBgEntry(
        val id: String,
        val host: SurfaceControlViewHost,
        val view: SharedDrawableBackgroundView,
        val hostToken: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
        @Volatile var isVisible: Boolean = true
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val visibleInternalViews = CopyOnWriteArrayList<View>()
    private val hostedExternalBgs = ConcurrentHashMap<String, HostedBgEntry>()

    fun getOrLoadDrawable(context: Context): Drawable? {
        return cachedDrawable ?: AppCompatResources.getDrawable(
            context.applicationContext,
            R.drawable.bg_shared_feature
        )?.also { cachedDrawable = it }
    }

    fun registerInternalView(view: View) {
        if (!visibleInternalViews.contains(view)) {
            visibleInternalViews.add(view)
        }
    }

    fun unregisterInternalView(view: View) {
        visibleInternalViews.remove(view)
    }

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

        val id = UUID.randomUUID().toString()
        val scvh = SurfaceControlViewHost(context, display, hostToken)
        val bgView = SharedDrawableBackgroundView(context).apply {
            updateFixedGeometry(offsetX, offsetY, maxBounds.width(), maxBounds.height())
        }
        scvh.setView(bgView, width, height)

        val pkg = scvh.surfacePackage ?: run {
            scvh.release()
            return null
        }

        val deathRecipient = IBinder.DeathRecipient {
            Log.w(SCVH_TAG, "[Host] External process died -> auto-releasing SCVH id=$id")
            releaseHostedSurface(id)
        }
        try {
            hostToken.linkToDeath(deathRecipient, 0)
        } catch (e: Exception) {
            Log.w(SCVH_TAG, "[Host] hostToken already dead -> aborting SCVH id=$id: $e")
            scvh.release()
            return null
        }

        hostedExternalBgs[id] = HostedBgEntry(
            id = id,
            host = scvh,
            view = bgView,
            hostToken = hostToken,
            deathRecipient = deathRecipient,
            isVisible = true
        )
        Log.d(
            SCVH_TAG,
            "[Host PID=${android.os.Process.myPid()}] Created SCVH id=$id size=${width}x${height} offset=($offsetX,$offsetY)"
        )
        return id to pkg
    }

    fun relayoutHostedSurface(
        context: Context,
        id: String,
        width: Int,
        height: Int,
        offsetX: Int,
        offsetY: Int
    ) {
        val entry = hostedExternalBgs[id] ?: return
        val maxBounds = WindowMetricsCalculator.getOrCreate()
            .computeMaximumWindowMetrics(context).bounds
        mainHandler.post {
            entry.view.updateFixedGeometry(offsetX, offsetY, maxBounds.width(), maxBounds.height())
            entry.host.relayout(width, height)
            entry.view.invalidate()
            Log.d(SCVH_TAG, "[Host] Relayout SCVH id=$id size=${width}x${height} offset=($offsetX,$offsetY)")
        }
    }

    fun setHostedSurfaceVisible(id: String, visible: Boolean) {
        hostedExternalBgs[id]?.let { entry ->
            entry.isVisible = visible
            Log.d(SCVH_TAG, "[Host] SCVH id=$id isVisible=$visible")
        }
    }

    fun releaseHostedSurface(id: String) {
        hostedExternalBgs.remove(id)?.let { entry ->
            runCatching { entry.hostToken.unlinkToDeath(entry.deathRecipient, 0) }
            mainHandler.post {
                entry.host.release()
                Log.d(SCVH_TAG, "[Host] Released SCVH id=$id")
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        isEnabled = enabled
        Log.d(
            SCVH_TAG,
            "[HostController] setEnabled($isEnabled) " +
                "(internal=${visibleInternalViews.size}, externalScvh=${hostedExternalBgs.size})"
        )
        invalidateAllSynchronized()
    }

    fun toggleEnabled() = setEnabled(!isEnabled)

    private fun invalidateAllSynchronized() {
        val activeViews = buildList {
            visibleInternalViews.filterTo(this) { it.isAttachedToWindow && it.visibility == View.VISIBLE }
            hostedExternalBgs.values.forEach { entry ->
                if (entry.isVisible) {
                    add(entry.view)
                } else {
                    // Pre-invalidate stopped external SCVH so Back reveals the new background on frame 0
                    entry.view.invalidate()
                    Log.d(SCVH_TAG, "[HostController] Pre-invalidated stopped SCVH id=${entry.id}")
                }
            }
        }

        if (activeViews.size > 1) {
            val syncGroup = SurfaceSyncGroup("HostScvhPublicSync")
            var addedCount = 0
            for (v in activeViews) {
                val asc = v.rootSurfaceControl
                if (asc != null && syncGroup.add(asc, Runnable { v.invalidate() })) {
                    addedCount++
                } else {
                    v.invalidate()
                }
            }
            syncGroup.markSyncReady()
            Log.d(SCVH_TAG, "[HostController] Public SurfaceSyncGroup.markSyncReady() (added=$addedCount)")
        } else {
            activeViews.forEach { it.invalidate() }
        }
    }
}

/**
 * Draws the single cached full-screen Drawable aligned to global screen coordinates.
 * Used by both Host internal Activities (dynamic `getLocationOnScreen`) and
 * Host-owned `SurfaceControlViewHost` views (fixed geometry from external `SurfaceView`).
 */
class SharedDrawableBackgroundView(context: Context) : View(context) {
    private val loc = IntArray(2)
    private var hasFixedGeometry = false
    private var fixedOffsetX = 0
    private var fixedOffsetY = 0
    private var fixedFullW = 0
    private var fixedFullH = 0

    fun updateFixedGeometry(offsetX: Int, offsetY: Int, fullW: Int, fullH: Int) {
        hasFixedGeometry = true
        fixedOffsetX = offsetX
        fixedOffsetY = offsetY
        fixedFullW = fullW
        fixedFullH = fullH
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!HostScvhController.isEnabled) {
            canvas.drawColor(DEFAULT_OFF_COLOR)
            return
        }

        val drawable = HostScvhController.getOrLoadDrawable(context) ?: run {
            canvas.drawColor(DEFAULT_OFF_COLOR)
            return
        }

        val ox: Int
        val oy: Int
        val fw: Int
        val fh: Int
        if (hasFixedGeometry) {
            ox = fixedOffsetX
            oy = fixedOffsetY
            fw = fixedFullW
            fh = fixedFullH
        } else {
            val maxBounds = WindowMetricsCalculator.getOrCreate()
                .computeMaximumWindowMetrics(context).bounds
            getLocationOnScreen(loc)
            ox = loc[0]
            oy = loc[1]
            fw = maxBounds.width()
            fh = maxBounds.height()
        }

        canvas.save()
        canvas.translate(-ox.toFloat(), -oy.toFloat())
        drawable.setBounds(0, 0, fw, fh)
        drawable.draw(canvas)
        canvas.restore()
    }
}

/**
 * Exported ContentProvider in Host app allowing external APKs to obtain, resize,
 * toggle visibility, and release a Host-rendered [SurfaceControlViewHost.SurfacePackage].
 */
@SuppressLint("NewApi")
class HostSharedBackgroundProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.example.lifecycleapp.bg_provider"
        const val METHOD_CREATE_BG_SURFACE = "create_bg_surface"
        const val METHOD_RELAYOUT_BG_SURFACE = "relayout_bg_surface"
        const val METHOD_SET_SURFACE_VISIBLE = "set_surface_visible"
        const val METHOD_RELEASE_BG_SURFACE = "release_bg_surface"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (extras == null) return null

        return when (method) {
            METHOD_CREATE_BG_SURFACE -> {
                val hostToken = extras.getBinder("host_token") ?: return null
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
                            ctx, hostToken, displayId, width, height, offsetX, offsetY
                        )
                    } catch (t: Throwable) {
                        Log.e(SCVH_TAG, "[Provider] createHostedSurface failed: $t", t)
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(500, TimeUnit.MILLISECONDS)
                val pair = resultPair ?: return null
                Bundle().apply {
                    putString("token_id", pair.first)
                    putParcelable("surface_package", pair.second)
                }
            }
            METHOD_RELAYOUT_BG_SURFACE -> {
                val tokenId = extras.getString("token_id") ?: return null
                val width = extras.getInt("width", 0)
                val height = extras.getInt("height", 0)
                val offsetX = extras.getInt("offset_x", 0)
                val offsetY = extras.getInt("offset_y", 0)
                if (width > 0 && height > 0) {
                    HostScvhController.relayoutHostedSurface(ctx, tokenId, width, height, offsetX, offsetY)
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_SET_SURFACE_VISIBLE -> {
                val tokenId = extras.getString("token_id") ?: return null
                HostScvhController.setHostedSurfaceVisible(tokenId, extras.getBoolean("visible", true))
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_RELEASE_BG_SURFACE -> {
                val tokenId = extras.getString("token_id") ?: return null
                HostScvhController.releaseHostedSurface(tokenId)
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> super.call(method, arg, extras)
        }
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

    private lateinit var bgView: SharedDrawableBackgroundView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(SCVH_TAG, "[ScvhListActivity PID=${android.os.Process.myPid()}] onCreate")
        SplitInitializer.ensureInitialized(this, targetOverlayMode = false)

        val frame = FrameLayout(this)
        bgView = SharedDrawableBackgroundView(this)
        frame.addView(bgView, FrameLayout.LayoutParams(-1, -1))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ScvhListActivity).apply {
                text = "LEFT LIST (Host PID=${android.os.Process.myPid()}, Single Drawable SCVH)"
                textSize = 24f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                setPadding(24, 24, 24, 24)
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "Toggle Shared Drawable (from List)"
                setOnClickListener { HostScvhController.toggleEnabled() }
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
        frame.addView(content, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)

        if (savedInstanceState == null) {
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
 * Right 65% Internal Detail 1 Activity containing the Background Picker UI.
 * Pushed on top of External Detail 2 -> user toggles BG here -> presses Back -> External Detail 2 shows new BG!
 */
class ScvhBgPickerDetail1Activity : AppCompatActivity() {

    private lateinit var bgView: SharedDrawableBackgroundView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(SCVH_TAG, "[ScvhBgPickerDetail1Activity PID=${android.os.Process.myPid()}] onCreate")

        val frame = FrameLayout(this)
        bgView = SharedDrawableBackgroundView(this)
        frame.addView(bgView, FrameLayout.LayoutParams(-1, -1))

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
                text = "BG PICKER: Toggle Shared Drawable ON / OFF"
                textSize = 20f
                setOnClickListener { HostScvhController.toggleEnabled() }
            })

            addView(Button(this@ScvhBgPickerDetail1Activity).apply {
                text = "Back to External Detail 2"
                textSize = 20f
                setOnClickListener { finish() }
            })
        }
        frame.addView(content, FrameLayout.LayoutParams(-1, -1))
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
