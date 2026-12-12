package com.example.lifecycleapp

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.SurfaceControlViewHost
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import android.window.SurfaceSyncGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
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
import androidx.compose.material3.Button as ComposeButton
import androidx.compose.material3.Text as ComposeText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.window.layout.WindowMetricsCalculator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val SCVH_TAG = "ScvhBgTest"
private val DEFAULT_OFF_COLOR = Color.parseColor("#FFF5F5F5")

enum class SharedBackgroundStyle {
    OFF,
    STATIC_DRAWABLE,
    ANIMATED_FLOW
}

/**
 * Production-ready Host-side controller for shared background styles (OFF / Static / Animated)
 * spanning Left (List) and Right (Internal or External APK Detail) Split panes.
 *
 * - Unified sync path: always synchronizes visible surfaces via public [SurfaceSyncGroup].
 * - Zero idle overhead: [Choreographer] loop runs ONLY while [SharedBackgroundStyle.ANIMATED_FLOW] is active.
 * - Caches a single [Drawable] instance (zero per-frame allocations in `onDraw`).
 * - Attaches `IBinder.DeathRecipient` (`linkToDeath`) to external `hostToken` so
 *   crashed external APKs never leak a `SurfaceControlViewHost`.
 * - Pre-invalidates stopped external SCVHs so Back navigation shows the new background on frame 0.
 */
@SuppressLint("NewApi")
object HostScvhController {
    @Volatile
    var style: SharedBackgroundStyle = SharedBackgroundStyle.OFF
        private set

    @Volatile
    var animOffsetPx: Float = 0f
        private set

    @Volatile
    private var cachedDrawable: Drawable? = null

    private var animRunning: Boolean = false
    private var lastFrameNanos: Long = 0L
    private const val SCROLL_SPEED_PX_PER_SEC = 360f

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animRunning || style != SharedBackgroundStyle.ANIMATED_FLOW) return
            if (lastFrameNanos != 0L) {
                val dtSec = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                animOffsetPx += SCROLL_SPEED_PX_PER_SEC * dtSec
            }
            lastFrameNanos = frameTimeNanos
            invalidateAllSynchronized(logSync = false)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun startAnimationLoop() {
        if (animRunning) return
        animRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
        Log.d(SCVH_TAG, "[HostController] Started vertical flow animation loop")
    }

    private fun stopAnimationLoop() {
        if (!animRunning) return
        animRunning = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        Log.d(SCVH_TAG, "[HostController] Stopped vertical flow animation loop")
    }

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

    fun setStyle(newStyle: SharedBackgroundStyle) {
        if (style == newStyle) return
        style = newStyle
        Log.d(
            SCVH_TAG,
            "[HostController] setStyle($style) " +
                "(internal=${visibleInternalViews.size}, externalScvh=${hostedExternalBgs.size})"
        )
        if (style == SharedBackgroundStyle.ANIMATED_FLOW) {
            startAnimationLoop()
        } else {
            stopAnimationLoop()
        }
        invalidateAllSynchronized(logSync = true)
    }

    fun cycleStyle() {
        val values = SharedBackgroundStyle.values()
        setStyle(values[(style.ordinal + 1) % values.size])
    }

    private fun invalidateAllSynchronized(logSync: Boolean = true) {
        val activeViews = buildList {
            visibleInternalViews.filterTo(this) { it.isAttachedToWindow && it.visibility == View.VISIBLE }
            hostedExternalBgs.values.forEach { entry ->
                if (entry.isVisible) {
                    add(entry.view)
                } else if (logSync) {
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
            if (logSync) {
                Log.d(SCVH_TAG, "[HostController] Public SurfaceSyncGroup.markSyncReady() (added=$addedCount)")
            }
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
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
    }
    private val accentBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 235, 59)
    }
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
        val currentStyle = HostScvhController.style
        if (currentStyle == SharedBackgroundStyle.OFF) {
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

        if (currentStyle == SharedBackgroundStyle.STATIC_DRAWABLE) {
            // Static mode: single draw, zero animation loop overhead
            drawable.setBounds(0, 0, fw, fh)
            drawable.draw(canvas)
        } else {
            // Animated flow mode: seamless top -> bottom looping + horizontal flow bars
            val scrollY = if (fh > 0) (HostScvhController.animOffsetPx % fh) else 0f
            val yInt = scrollY.toInt()
            drawable.setBounds(0, yInt, fw, yInt + fh)
            drawable.draw(canvas)
            drawable.setBounds(0, yInt - fh, fw, yInt)
            drawable.draw(canvas)

            val spacing = 260f
            val barOffset = HostScvhController.animOffsetPx % spacing
            var y = barOffset - spacing
            var idx = 0
            while (y < fh) {
                val paint = if (idx % 3 == 0) accentBandPaint else bandPaint
                canvas.drawRect(0f, y, fw.toFloat(), y + 18f, paint)
                y += spacing
                idx++
            }
        }

        canvas.restore()
    }
}

/**
 * Host-owned controller for the leading RemoteViews slot in Detail1 & Detail2 Compose TitleBars.
 * Controls button text, visibility (VISIBLE/GONE), and click PendingIntent -> ListOverlayActivity.
 */
object HostRemoteTitleController {
    val URI_TITLE_LEADING: Uri = Uri.parse("content://${HostSharedBackgroundProvider.AUTHORITY}/title_leading")

    @Volatile
    var isLongText: Boolean = false
        private set

    @Volatile
    var isVisible: Boolean = true
        private set

    val currentText: String
        get() = if (isLongText) "Extended Vehicle Menu" else "Menu"

    fun toggleText(context: Context) {
        isLongText = !isLongText
        Log.d(SCVH_TAG, "[RemoteTitle] toggleText -> '$currentText'")
        context.contentResolver.notifyChange(URI_TITLE_LEADING, null)
    }

    fun toggleVisibility(context: Context) {
        isVisible = !isVisible
        Log.d(SCVH_TAG, "[RemoteTitle] toggleVisibility -> isVisible=$isVisible")
        context.contentResolver.notifyChange(URI_TITLE_LEADING, null)
    }

    fun buildRemoteViews(context: Context): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.remote_title_leading)
        rv.setTextViewText(R.id.tvRemoteMenuText, currentText)
        rv.setViewVisibility(R.id.remoteTitleLeadingRoot, if (isVisible) View.VISIBLE else View.GONE)

        val overlayIntent = Intent(context, ListOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            1001,
            overlayIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        rv.setOnClickPendingIntent(R.id.remoteTitleLeadingRoot, pi)
        return rv
    }
}

/**
 * Exported ContentProvider in Host app allowing external APKs to obtain, resize,
 * toggle visibility, and release a Host-rendered [SurfaceControlViewHost.SurfacePackage],
 * as well as fetch the Host-controlled TitleBar [RemoteViews].
 */
@SuppressLint("NewApi")
class HostSharedBackgroundProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.example.lifecycleapp.bg_provider"
        const val METHOD_CREATE_BG_SURFACE = "create_bg_surface"
        const val METHOD_RELAYOUT_BG_SURFACE = "relayout_bg_surface"
        const val METHOD_SET_SURFACE_VISIBLE = "set_surface_visible"
        const val METHOD_RELEASE_BG_SURFACE = "release_bg_surface"
        const val METHOD_GET_TITLE_REMOTE_VIEWS = "get_title_remote_views"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method == METHOD_GET_TITLE_REMOTE_VIEWS) {
            return Bundle().apply {
                putParcelable("remote_views", HostRemoteTitleController.buildRemoteViews(ctx))
            }
        }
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
                text = "Cycle BG: OFF / Static / Animated"
                setOnClickListener { HostScvhController.cycleStyle() }
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "RV Text: Short / Long"
                setOnClickListener { HostRemoteTitleController.toggleText(this@ScvhListActivity) }
            })

            addView(Button(this@ScvhListActivity).apply {
                text = "RV Visibility: VISIBLE / GONE"
                setOnClickListener { HostRemoteTitleController.toggleVisibility(this@ScvhListActivity) }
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
 * Right 65% Internal Detail 1 Activity (Compose UI) containing:
 * - Compose TitleBar with Host-controlled RemoteViews on the left + auto-reflowing title on the right
 * - Background Picker UI (OFF / Static / Animated)
 */
class ScvhBgPickerDetail1Activity : AppCompatActivity() {

    private lateinit var bgView: SharedDrawableBackgroundView
    private val titleRemoteViewsState = mutableStateOf<Pair<Int, RemoteViews?>>(0 to null)
    private var rvVersion = 0

    private val titleRvObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshTitleRemoteViews()
        }
    }

    private fun refreshTitleRemoteViews() {
        val rv = HostRemoteTitleController.buildRemoteViews(this)
        rvVersion++
        titleRemoteViewsState.value = rvVersion to rv
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(SCVH_TAG, "[ScvhBgPickerDetail1Activity PID=${android.os.Process.myPid()}] onCreate")

        val frame = FrameLayout(this)
        bgView = SharedDrawableBackgroundView(this)
        frame.addView(bgView, FrameLayout.LayoutParams(-1, -1))

        refreshTitleRemoteViews()
        contentResolver.registerContentObserver(
            HostRemoteTitleController.URI_TITLE_LEADING,
            false,
            titleRvObserver
        )

        val composeView = ComposeView(this).apply {
            setContent {
                val (version, remoteViews) = titleRemoteViewsState.value
                Detail1ComposeContent(
                    rvVersion = version,
                    remoteViews = remoteViews,
                    onSelectStyle = { HostScvhController.setStyle(it) },
                    onBack = { finish() }
                )
            }
        }
        frame.addView(composeView, FrameLayout.LayoutParams(-1, -1))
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

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(titleRvObserver)
        super.onDestroy()
    }
}

@Composable
private fun Detail1ComposeContent(
    rvVersion: Int,
    remoteViews: RemoteViews?,
    onSelectStyle: (SharedBackgroundStyle) -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ComposeColor.Transparent)
    ) {
        // Compose TitleBar: Left = Host RemoteViews (wrap_content), Right = Auto-reflowing Title Box
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ComposeColor(0xCC111827))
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
                        // Force re-apply & re-measure when rvVersion changes so Compose Row reflows!
                        val applied = remoteViews.apply(container.context, container)
                        container.removeAllViews()
                        container.addView(applied)
                        container.visibility = applied.visibility
                        container.requestLayout()
                        Log.d(SCVH_TAG, "[Detail1 TitleBar] Applied RemoteViews v$rvVersion (vis=${applied.visibility})")
                    }
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(ComposeColor(0x55FFFFFF), RoundedCornerShape(10.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                ComposeText(
                    text = "Detail 1 (Internal Compose TitleBar — Right Area Reflows)",
                    color = ComposeColor.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            ComposeText(
                text = "INTERNAL DETAIL 1 — BACKGROUND PICKER",
                color = ComposeColor.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(ComposeColor(0xBB1E1B4B), RoundedCornerShape(8.dp))
                    .padding(16.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            ComposeButton(onClick = { onSelectStyle(SharedBackgroundStyle.OFF) }) {
                ComposeText("BG: OFF (Default Solid)")
            }
            ComposeButton(onClick = { onSelectStyle(SharedBackgroundStyle.STATIC_DRAWABLE) }) {
                ComposeText("BG: Static Drawable")
            }
            ComposeButton(onClick = { onSelectStyle(SharedBackgroundStyle.ANIMATED_FLOW) }) {
                ComposeText("BG: Animated Flow")
            }
            ComposeButton(onClick = onBack) {
                ComposeText("Back to External Detail 2")
            }
        }
    }
}
