package com.example.lifecycleapp

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.CopyOnWriteArrayList

private const val DYN_BG_TAG = "DynBgTest"

/**
 * Controller for Experiment B: BackgroundActivity + dynamic Activity.setTranslucent(boolean).
 */
object DynamicBgController {
    var isEnabled: Boolean = false
        private set

    var styleIndex: Int = 0
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun toggleEnabled() {
        isEnabled = !isEnabled
        Log.d(DYN_BG_TAG, "[DynController] toggleEnabled -> isEnabled=$isEnabled (listeners=${listeners.size})")
        listeners.forEach { it() }
    }

    fun cycleStyle() {
        styleIndex = (styleIndex + 1) % 2
        if (!isEnabled) isEnabled = true
        Log.d(DYN_BG_TAG, "[DynController] cycleStyle -> styleIndex=$styleIndex")
        listeners.forEach { it() }
    }
}

/**
 * Full-screen bottom Activity for Experiment B.
 * When Split Activities above are opaque (setTranslucent(false)), this Activity hits onStop().
 * When Split Activities switch to setTranslucent(true), this Activity wakes up (onStart()) and draws behind both panes!
 */
class DynBgRootActivity : AppCompatActivity() {

    private lateinit var bgView: View
    private val listener: () -> Unit = {
        if (::bgView.isInitialized) bgView.invalidate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(DYN_BG_TAG, "[DynBgRootActivity] onCreate")
        SplitInitializer.ensureInitialized(this, targetOverlayMode = false)

        bgView = object : View(this) {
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

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val colors = if (DynamicBgController.styleIndex == 0) {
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
                    0f, 0f, width.toFloat(), height.toFloat(),
                    colors, null, Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), gradPaint)

                var x = -height.toFloat()
                while (x < width.toFloat()) {
                    canvas.drawLine(x, 0f, x + height.toFloat(), height.toFloat(), linePaint)
                    x += 180f
                }

                canvas.drawText(
                    "DYNAMIC setTranslucent BG (${width}x${height})",
                    width / 2f,
                    height / 2f,
                    textPaint
                )
            }
        }
        setContentView(bgView)
        DynamicBgController.addListener(listener)

        if (savedInstanceState == null) {
            window.decorView.post {
                startActivity(Intent(this, DynBgListActivity::class.java))
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }

    override fun onStart() { super.onStart(); Log.d(DYN_BG_TAG, "[DynBgRootActivity] onStart"); if (::bgView.isInitialized) bgView.invalidate() }
    override fun onResume() { super.onResume(); Log.d(DYN_BG_TAG, "[DynBgRootActivity] onResume") }
    override fun onPause() { super.onPause(); Log.d(DYN_BG_TAG, "[DynBgRootActivity] onPause") }
    override fun onStop() { super.onStop(); Log.d(DYN_BG_TAG, "[DynBgRootActivity] onStop") }
    override fun onDestroy() {
        DynamicBgController.removeListener(listener)
        Log.d(DYN_BG_TAG, "[DynBgRootActivity] onDestroy")
        super.onDestroy()
    }
}

/**
 * Base class for Split Activities using dynamic Activity.setTranslucent(boolean).
 * For Secondary (Detail) activities, hides rootView in onPause() when translucent mode is active
 * so stacked Detail activities do not bleed through behind the top Detail!
 */
abstract class BaseDynBgSplitActivity(
    private val hideOnPauseWhenTranslucent: Boolean
) : AppCompatActivity() {

    protected lateinit var rootContainer: View
    private var isResumedNow: Boolean = false

    private val listener: () -> Unit = {
        applyTranslucentState()
    }

    protected fun attachDynamicTranslucent(rootView: View) {
        rootContainer = rootView
        DynamicBgController.addListener(listener)
        applyTranslucentState()
    }

    private fun applyTranslucentState() {
        val enabled = DynamicBgController.isEnabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val result = setTranslucent(enabled)
            Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] setTranslucent($enabled) -> $result")
        }
        if (enabled) {
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            rootContainer.setBackgroundColor(Color.TRANSPARENT)
        } else {
            val solid = Color.parseColor("#FFF5F5F5")
            window.setBackgroundDrawable(ColorDrawable(solid))
            rootContainer.setBackgroundColor(solid)
        }
        // Keep paused secondary hidden if translucent is ON; restore if translucent is OFF or resumed
        if (hideOnPauseWhenTranslucent) {
            rootContainer.visibility = if (enabled && !isResumedNow) View.INVISIBLE else View.VISIBLE
        }
        rootContainer.invalidate()
    }

    override fun onStart() { super.onStart(); Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] onStart") }

    override fun onResume() {
        super.onResume()
        isResumedNow = true
        Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] onResume")
        if (::rootContainer.isInitialized) {
            rootContainer.visibility = View.VISIBLE
            applyTranslucentState()
        }
    }

    override fun onPause() {
        isResumedNow = false
        Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] onPause (translucent=${DynamicBgController.isEnabled})")
        if (hideOnPauseWhenTranslucent && DynamicBgController.isEnabled && ::rootContainer.isInitialized) {
            rootContainer.visibility = View.INVISIBLE
        }
        super.onPause()
    }

    override fun onStop() { super.onStop(); Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] onStop") }

    override fun onDestroy() {
        DynamicBgController.removeListener(listener)
        Log.d(DYN_BG_TAG, "[${javaClass.simpleName}] onDestroy")
        super.onDestroy()
    }
}

class DynBgListActivity : BaseDynBgSplitActivity(hideOnPauseWhenTranslucent = false) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(DYN_BG_TAG, "[DynBgListActivity] onCreate")
        SplitInitializer.ensureInitialized(this, targetOverlayMode = false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@DynBgListActivity).apply {
                text = "LEFT LIST (Dynamic setTranslucent 35%)"
                textSize = 24f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                setPadding(24, 24, 24, 24)
            })

            addView(Button(this@DynBgListActivity).apply {
                text = "Toggle Dynamic Translucent"
                setOnClickListener { DynamicBgController.toggleEnabled() }
            })

            addView(Button(this@DynBgListActivity).apply {
                text = "Cycle Root BG Style"
                setOnClickListener { DynamicBgController.cycleStyle() }
            })

            addView(Button(this@DynBgListActivity).apply {
                text = "Push Detail 2"
                setOnClickListener {
                    startActivity(Intent(this@DynBgListActivity, DynBgDetail2Activity::class.java))
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                }
            })
        }
        setContentView(root)
        attachDynamicTranslucent(root)

        if (savedInstanceState == null) {
            startActivity(Intent(this, DynBgDetailActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

class DynBgDetailActivity : BaseDynBgSplitActivity(hideOnPauseWhenTranslucent = true) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(DYN_BG_TAG, "[DynBgDetailActivity] onCreate")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 80, 40, 40)

            addView(TextView(this@DynBgDetailActivity).apply {
                text = "RIGHT DETAIL 1 (Dynamic setTranslucent 65%)"
                textSize = 26f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(180, 0, 0, 128))
                setPadding(24, 24, 24, 24)
            })
        }
        setContentView(root)
        attachDynamicTranslucent(root)
    }
}

class DynBgDetail2Activity : BaseDynBgSplitActivity(hideOnPauseWhenTranslucent = true) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(DYN_BG_TAG, "[DynBgDetail2Activity] onCreate")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(40, 80, 40, 120)

            addView(TextView(this@DynBgDetail2Activity).apply {
                text = "RIGHT DETAIL 2 (Stacked — Detail 1 hidden onPause!)"
                textSize = 26f
                setTextColor(Color.YELLOW)
                setBackgroundColor(Color.argb(200, 128, 0, 0))
                setPadding(24, 24, 24, 24)
            })
        }
        setContentView(root)
        attachDynamicTranslucent(root)
    }
}
