package com.example.lifecycleapp

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import kotlin.math.abs

/**
 * Deterministic Instrumentation tests for Split Shared Background:
 * 1. List + External Detail 2 (SCVH): proves SurfaceSyncGroup holds View #1 while View #2 is still
 *    in onDraw(), proves markSyncReady() commits within 250ms, and proves 0px Split seam.
 * 2. List + Internal Detail 1: proves the exact same SurfaceSyncGroup + markSyncReady() + 0px seam
 *    guarantee between two internal Host Activities.
 * 3. Detail 2 (External) -> Detail 1 (Internal BG change) -> Back -> Detail 2 (External):
 *    proves 0 stale background on Back navigation.
 */
@RunWith(AndroidJUnit4::class)
class ScvhSurfaceSyncTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val uiAutomation = instrumentation.uiAutomation
    private val device = UiDevice.getInstance(instrumentation)
    private val targetContext = instrumentation.targetContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Before
    fun setUp() {
        HostScvhController.onBeforeDrawForTest = null
        uiAutomation.executeShellCommand("cmd uimode night no").close()
    }

    @After
    fun tearDown() {
        HostScvhController.onBeforeDrawForTest = null
    }

    private fun launchScvhSplitAndWaitForExternalDetail2() {
        val intent = Intent(targetContext, ScvhListActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        targetContext.startActivity(intent)

        val extLoaded = device.wait(
            Until.hasObject(By.textContains("EXTERNAL APK DETAIL 2")),
            10_000L
        )
        assertTrue("External Detail 2 did not appear within 10s", extLoaded)
        Thread.sleep(500)
    }

    private fun pushInternalDetail1() {
        val pushBtn = device.wait(
            Until.findObject(By.text(Pattern.compile(".*push detail 1.*", Pattern.CASE_INSENSITIVE))),
            2_000L
        )
        if (pushBtn != null) {
            pushBtn.click()
        } else {
            device.click((device.displayWidth * 0.175f).toInt(), (device.displayHeight * 0.278f).toInt())
        }
        val detail1Loaded = device.wait(
            Until.hasObject(By.text("BG: Static Drawable")),
            5_000L
        )
        assertTrue("Internal Detail 1 did not appear within 5s", detail1Loaded)
        Thread.sleep(300)
    }

    private fun luminance(bitmap: Bitmap, x: Int, y: Int): Double {
        val px = bitmap.getPixel(x, y)
        return (Color.red(px) + Color.green(px) + Color.blue(px)) / 3.0
    }

    private fun isOffBackground(bitmap: Bitmap, x: Int, y: Int): Boolean =
        luminance(bitmap, x, y) > 210.0

    private fun isOnDrawableBackground(bitmap: Bitmap, x: Int, y: Int): Boolean =
        luminance(bitmap, x, y) < 170.0

    /**
     * Blocks the 2nd visible SharedDrawableBackgroundView entering onDraw() while letting View #1
     * finish onDraw() and hand off its DisplayList to RenderThread -> SurfaceFlinger.
     * - Missing SurfaceSyncGroup -> View #1 commits early during the 150ms hold -> FAIL.
     * - Missing markSyncReady()  -> Neither pane commits within 250ms after release -> FAIL.
     */
    private fun assertStaticBgAtomicSync(pairLabel: String) {
        mainHandler.post { HostScvhController.setStyle(targetContext, SharedBackgroundStyle.OFF) }
        Thread.sleep(400)

        val offShot = uiAutomation.takeScreenshot()
        val w = offShot.width
        val h = offShot.height
        val leftX = (w * 0.18f).toInt()
        val rightX = (w * 0.60f).toInt()
        val sampleY = (h * 0.75f).toInt()
        val splitX = (w * 0.35f).toInt()

        assertTrue(
            "[$pairLabel] Precondition failed: Left should be OFF (lum=${luminance(offShot, leftX, sampleY)})",
            isOffBackground(offShot, leftX, sampleY)
        )
        assertTrue(
            "[$pairLabel] Precondition failed: Right should be OFF (lum=${luminance(offShot, rightX, sampleY)})",
            isOffBackground(offShot, rightX, sampleY)
        )
        offShot.recycle()

        val drawOrder = AtomicInteger(0)
        val secondViewBlocked = CountDownLatch(1)
        val releaseSecondView = CountDownLatch(1)

        HostScvhController.onBeforeDrawForTest = { view ->
            // Ignore hidden/stopped views (e.g. pre-invalidated stopped Detail2 SCVH)
            if (HostScvhController.style == SharedBackgroundStyle.STATIC_DRAWABLE &&
                view.isAttachedToWindow &&
                view.windowVisibility == android.view.View.VISIBLE
            ) {
                val order = drawOrder.incrementAndGet()
                if (order == 2) {
                    secondViewBlocked.countDown()
                    releaseSecondView.await(900, TimeUnit.MILLISECONDS)
                }
            }
        }

        mainHandler.post {
            HostScvhController.setStyle(targetContext, SharedBackgroundStyle.STATIC_DRAWABLE)
        }

        assertTrue(
            "[$pairLabel] 2nd view did not enter onDraw within 2s",
            secondViewBlocked.await(2, TimeUnit.SECONDS)
        )

        // Wait 150ms while View #2 is held: View #1's RenderThread has already submitted its buffer
        Thread.sleep(150)

        val midShot = uiAutomation.takeScreenshot()
        val midLeftLum = luminance(midShot, leftX, sampleY)
        val midRightLum = luminance(midShot, rightX, sampleY)
        midShot.recycle()

        try {
            assertTrue(
                "[$pairLabel] SurfaceSyncGroup NOT holding Left! Left switched early " +
                    "(leftLum=$midLeftLum, rightLum=$midRightLum)",
                midLeftLum > 210.0
            )
            assertTrue(
                "[$pairLabel] SurfaceSyncGroup NOT holding Right! Right switched early " +
                    "(leftLum=$midLeftLum, rightLum=$midRightLum)",
                midRightLum > 210.0
            )
        } finally {
            releaseSecondView.countDown()
            HostScvhController.onBeforeDrawForTest = null
        }

        // Wait 250ms (well under SurfaceSyncGroup's 1000ms timeout)
        Thread.sleep(250)

        val afterShot = uiAutomation.takeScreenshot()
        val afterLeftLum = luminance(afterShot, leftX, sampleY)
        val afterRightLum = luminance(afterShot, rightX, sampleY)
        val seamLeftPx = afterShot.getPixel(splitX - 10, sampleY)
        val seamRightPx = afterShot.getPixel(splitX + 10, sampleY)
        afterShot.recycle()

        assertTrue(
            "[$pairLabel] markSyncReady() missing or delayed! Left did not commit ON within 250ms (leftLum=$afterLeftLum)",
            afterLeftLum < 170.0
        )
        assertTrue(
            "[$pairLabel] markSyncReady() missing or delayed! Right did not commit ON within 250ms (rightLum=$afterRightLum)",
            afterRightLum < 170.0
        )

        val diffR = abs(Color.red(seamLeftPx) - Color.red(seamRightPx))
        val diffG = abs(Color.green(seamLeftPx) - Color.green(seamRightPx))
        val diffB = abs(Color.blue(seamLeftPx) - Color.blue(seamRightPx))
        assertTrue(
            "[$pairLabel] Split seam mismatch at x=$splitX! diffRGB=($diffR,$diffG,$diffB)",
            diffR <= 10 && diffG <= 10 && diffB <= 10
        )
    }

    @Test
    fun testListAndExternalDetail2AtomicSync_catchesMissingSyncGroup_andMissingMarkSyncReady() {
        launchScvhSplitAndWaitForExternalDetail2()
        assertStaticBgAtomicSync("List + External Detail 2 (SCVH)")
    }

    @Test
    fun testListAndInternalDetail1AtomicSync_catchesMissingSyncGroup_andMissingMarkSyncReady() {
        launchScvhSplitAndWaitForExternalDetail2()
        pushInternalDetail1()
        assertStaticBgAtomicSync("List + Internal Detail 1")
    }

    @Test
    fun testDetail1ChangeAndBack_updatesExternalDetail2WithoutStaleBg() {
        launchScvhSplitAndWaitForExternalDetail2()

        mainHandler.post { HostScvhController.setStyle(targetContext, SharedBackgroundStyle.OFF) }
        Thread.sleep(300)

        pushInternalDetail1()

        val staticBtn = device.wait(Until.findObject(By.text("BG: Static Drawable")), 5_000L)
        assertTrue("Detail 1 Static Drawable button not found", staticBtn != null)
        staticBtn.click()
        Thread.sleep(300)

        device.pressBack()
        val backToExt = device.wait(Until.hasObject(By.textContains("EXTERNAL APK DETAIL 2")), 5_000L)
        assertTrue("Did not return to External Detail 2", backToExt)
        Thread.sleep(200)

        val shot = uiAutomation.takeScreenshot()
        val leftX = (shot.width * 0.18f).toInt()
        val rightX = (shot.width * 0.60f).toInt()
        val sampleY = (shot.height * 0.75f).toInt()
        val leftOn = isOnDrawableBackground(shot, leftX, sampleY)
        val rightOn = isOnDrawableBackground(shot, rightX, sampleY)
        shot.recycle()

        assertTrue("Left should be ON after Back", leftOn)
        assertTrue("Right(External Detail 2) should be ON immediately after Back", rightOn)
    }
}
