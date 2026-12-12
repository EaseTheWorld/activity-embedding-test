package com.example.feature.light

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.window.SurfaceSyncGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.window.layout.WindowMetricsCalculator
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val EXT_SYNC_TAG = "CrossProcBgTest"

object ExternalOpaqueBgCoordinator {
    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var styleIndex: Int = 0
        private set

    @Volatile
    private var activeRootViewRef: WeakReference<View>? = null

    private var bypassInitialized = false

    private fun ensureHiddenApiBypass() {
        if (!bypassInitialized && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/window/")
                bypassInitialized = true
            } catch (e: Throwable) {
                Log.w(EXT_SYNC_TAG, "[External] HiddenApiBypass init warning: $e")
            }
        }
    }

    fun registerActiveView(view: View) {
        activeRootViewRef = WeakReference(view)
    }

    fun unregisterActiveView(view: View) {
        if (activeRootViewRef?.get() === view) {
            activeRootViewRef = null
        }
    }

    /**
     * Called from LightSettingsProvider.call() on a Binder thread.
     * Synchronously joins the Host process's SurfaceSyncGroup via ISurfaceSyncGroup.addToSync()
     * so Host (Left 35%) and External APK (Right 65%) commit atomically on the exact same VSYNC.
     */
    fun applyFromHostIpc(enabled: Boolean, style: Int, hostSyncGroupBinder: IBinder?): Boolean {
        ensureHiddenApiBypass()
        isEnabled = enabled
        styleIndex = style

        val view = activeRootViewRef?.get()
        if (view == null || !view.isAttachedToWindow) {
            Log.d(EXT_SYNC_TAG, "[External] applyFromHostIpc: no active attached view (enabled=$enabled, style=$style)")
            return false
        }

        val latch = CountDownLatch(1)
        var syncedWithHost = false

        Handler(Looper.getMainLooper()).post {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && hostSyncGroupBinder != null) {
                    val asc = view.rootSurfaceControl
                    if (asc != null) {
                        val childGroup = SurfaceSyncGroup("ExtLightSync")
                        val addedAsc = childGroup.add(asc, Runnable {
                            view.invalidate()
                        })

                        // Extract childGroup.mISurfaceSyncGroup and attach it to Host's ISurfaceSyncGroup
                        val iSyncGroupClass = Class.forName("android.window.ISurfaceSyncGroup")
                        val stubClass = Class.forName("android.window.ISurfaceSyncGroup\$Stub")
                        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                        val hostISyncGroup = asInterface.invoke(null, hostSyncGroupBinder)

                        val field = SurfaceSyncGroup::class.java.getDeclaredField("mISurfaceSyncGroup")
                        field.isAccessible = true
                        val childISyncGroup = field.get(childGroup)

                        val addToSyncMethod = iSyncGroupClass.getMethod(
                            "addToSync",
                            iSyncGroupClass,
                            Boolean::class.javaPrimitiveType
                        )
                        val merged = addToSyncMethod.invoke(hostISyncGroup, childISyncGroup, false) as Boolean
                        childGroup.markSyncReady()
                        syncedWithHost = addedAsc && merged
                        Log.d(
                            EXT_SYNC_TAG,
                            "[External PID=${android.os.Process.myPid()}] Joined host SurfaceSyncGroup " +
                                "(addedAsc=$addedAsc, merged=$merged, enabled=$enabled, style=$style)"
                        )
                    } else {
                        view.invalidate()
                    }
                } else {
                    view.invalidate()
                }
            } catch (t: Throwable) {
                Log.e(EXT_SYNC_TAG, "[External] Failed to join host SurfaceSyncGroup: $t", t)
                view.invalidate()
            } finally {
                latch.countDown()
            }
        }

        latch.await(300, TimeUnit.MILLISECONDS)
        return syncedWithHost
    }
}

class ExternalWindowAlignedDrawable(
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
        if (!ExternalOpaqueBgCoordinator.isEnabled) {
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

        val colors = if (ExternalOpaqueBgCoordinator.styleIndex == 0) {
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

class ExternalOpaqueBgActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBgActivity PID=${android.os.Process.myPid()}] onCreate")

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ExternalOpaqueBgActivity).apply {
                text = "EXTERNAL APK DETAIL (PID=${android.os.Process.myPid()}, Opaque 65%)"
                textSize = 26f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(190, 0, 100, 0))
                setPadding(24, 24, 24, 24)
            })
        }
        root.background = ExternalWindowAlignedDrawable(root)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        ExternalOpaqueBgCoordinator.registerActiveView(root)
        root.invalidate()
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBgActivity PID=${android.os.Process.myPid()}] onStart")
    }

    override fun onStop() {
        ExternalOpaqueBgCoordinator.unregisterActiveView(root)
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBgActivity PID=${android.os.Process.myPid()}] onStop")
        super.onStop()
    }
}

class ExternalOpaqueBg2Activity : AppCompatActivity() {

    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBg2Activity PID=${android.os.Process.myPid()}] onCreate")

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@ExternalOpaqueBg2Activity).apply {
                text = "EXTERNAL APK DETAIL #2 (PID=${android.os.Process.myPid()}, Stacked on External #1)"
                textSize = 26f
                setTextColor(Color.YELLOW)
                setBackgroundColor(Color.argb(200, 0, 77, 64))
                setPadding(24, 24, 24, 24)
            })
        }
        root.background = ExternalWindowAlignedDrawable(root)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        ExternalOpaqueBgCoordinator.registerActiveView(root)
        root.invalidate()
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBg2Activity PID=${android.os.Process.myPid()}] onStart")
    }

    override fun onStop() {
        ExternalOpaqueBgCoordinator.unregisterActiveView(root)
        Log.d(EXT_SYNC_TAG, "[ExternalOpaqueBg2Activity PID=${android.os.Process.myPid()}] onStop")
        super.onStop()
    }
}
