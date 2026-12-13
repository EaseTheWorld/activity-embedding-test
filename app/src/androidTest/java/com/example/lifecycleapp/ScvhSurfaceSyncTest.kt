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
import kotlin.math.abs

/**
 * Deterministic Instrumentation tests for Cross-Process SCVH Shared Background:
 * 1. Proves SurfaceSyncGroup holds the fast pane while the slow pane is still drawing
 *    (fails 100% deterministically if SurfaceSyncGroup is removed).
 * 2. Proves markSyncReady() commits both panes within 250ms once released
 *    (fails 100% deterministically if markSyncReady() is omitted, before the 1000ms sync timeout).
 * 3. Proves 0px seam continuity across Host Left (35%) and External APK Right (65%).
 * 4. Proves Detail2(External) -> Detail1(Internal BG change) -> Back -> Detail2 shows new BG.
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
        // Give SurfacePackage a moment to finish initial attach
        Thread.sleep(500)
    }

    private fun luminance(bitmap: Bitmap, x: Int, y: Int): Double {
        val px = bitmap.getPixel(x, y)
        return (Color.red(px) + Color.green(px) + Color.blue(px)) / 3.0
    }

    private fun isOffBackground(bitmap: Bitmap, x: Int, y: Int): Boolean =
        luminance(bitmap, x, y) > 210.0

    private fun isOnDrawableBackground(bitmap: Bitmap, x: Int, y: Int): Boolean =
        luminance(bitmap, x, y) < 170.0

    @Test
    fun testStaticBgAtomicSync_catchesMissingSyncGroup_andMissingMarkSyncReady() {
        launchScvhSplitAndWaitForExternalDetail2()

        // 1. Reset to OFF and verify both panes show solid light gray (#F5F5F5)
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
            "Precondition failed: Left should be OFF (lum=${luminance(offShot, leftX, sampleY)})",
            isOffBackground(offShot, leftX, sampleY)
        )
        assertTrue(
            "Precondition failed: Right(External SCVH) should be OFF (lum=${luminance(offShot, rightX, sampleY)})",
            isOffBackground(offShot, rightX, sampleY)
        )
        offShot.recycle()

        // 2. Block the 2nd view entering onDraw() so View #1 finishes and submits its ON buffer
        //    to RenderThread/SurfaceFlinger while View #2 is still held.
        val drawOrder = AtomicInteger(0)
        val secondViewBlocked = CountDownLatch(1)
        val releaseSecondView = CountDownLatch(1)

        HostScvhController.onBeforeDrawForTest = { _ ->
            if (HostScvhController.style == SharedBackgroundStyle.STATIC_DRAWABLE) {
                val order = drawOrder.incrementAndGet()
                if (order == 2) {
                    secondViewBlocked.countDown()
                    releaseSecondView.await(900, TimeUnit.MILLISECONDS)
                }
            }
        }

        // 3. Trigger OFF -> STATIC_DRAWABLE
        mainHandler.post {
            HostScvhController.setStyle(targetContext, SharedBackgroundStyle.STATIC_DRAWABLE)
        }

        assertTrue(
            "2nd view did not enter onDraw within 2s",
            secondViewBlocked.await(2, TimeUnit.SECONDS)
        )

        // Wait 150ms while View #2 is held so View #1 would ALREADY be visible if SurfaceSyncGroup were missing
        Thread.sleep(150)

        val midShot = uiAutomation.takeScreenshot()
        val midLeftLum = luminance(midShot, leftX, sampleY)
        val midRightLum = luminance(midShot, rightX, sampleY)
        midShot.recycle()

        try {
            assertTrue(
                "SurfaceSyncGroup NOT holding Left! Left switched early while Right was still drawing " +
                    "(leftLum=$midLeftLum, rightLum=$midRightLum)",
                midLeftLum > 210.0
            )
            assertTrue(
                "SurfaceSyncGroup NOT holding Right! Right switched early while Left was still drawing " +
                    "(leftLum=$midLeftLum, rightLum=$midRightLum)",
                midRightLum > 210.0
            )
        } finally {
            // Always release View #2 so main thread never stays blocked
            releaseSecondView.countDown()
            HostScvhController.onBeforeDrawForTest = null
        }

        // 4. Wait 250ms (well before SurfaceSyncGroup's 1000ms timeout!)
        //    If markSyncReady() was omitted, neither pane will have committed yet!
        Thread.sleep(250)

        val afterShot = uiAutomation.takeScreenshot()
        val afterLeftLum = luminance(afterShot, leftX, sampleY)
        val afterRightLum = luminance(afterShot, rightX, sampleY)

        // Also check 0px Split seam continuity (10px left vs 10px right of splitX)
        val seamLeftPx = afterShot.getPixel(splitX - 10, sampleY)
        val seamRightPx = afterShot.getPixel(splitX + 10, sampleY)
        afterShot.recycle()

        assertTrue(
            "markSyncReady() missing or delayed! Left did not commit ON within 250ms (leftLum=$afterLeftLum)",
            afterLeftLum < 170.0
        )
        assertTrue(
            "markSyncReady() missing or delayed! Right(External SCVH) did not commit ON within 250ms (rightLum=$afterRightLum)",
            afterRightLum < 170.0
        )

        val diffR = abs(Color.red(seamLeftPx) - Color.red(seamRightPx))
        val diffG = abs(Color.green(seamLeftPx) - Color.green(seamRightPx))
        val diffB = abs(Color.blue(seamLeftPx) - Color.blue(seamRightPx))
        assertTrue(
            "Split seam mismatch at x=$splitX! diffRGB=($diffR,$diffG,$diffB)",
            diffR <= 10 && diffG <= 10 && diffB <= 10
        )
    }

    @Test
    fun testDetail1ChangeAndBack_updatesExternalDetail2WithoutStaleBg() {
        launchScvhSplitAndWaitForExternalDetail2()

        // Start with OFF
        mainHandler.post { HostScvhController.setStyle(targetContext, SharedBackgroundStyle.OFF) }
        Thread.sleep(300)

        // Push Internal Detail 1 (Left List pane)
        val pushBtn = device.wait(
            Until.findObject(By.text(java.util.regex.Pattern.compile(".*push detail 1.*", java.util.regex.Pattern.CASE_INSENSITIVE))),
            2_000L
        )
        if (pushBtn != null) {
            pushBtn.click()
        } else {
            // Left Split pane may not be focused window in UiAutomator; tap button coordinates directly
            device.click((device.displayWidth * 0.175f).toInt(), (device.displayHeight * 0.278f).toInt())
        }

        val staticBtn = device.wait(Until.findObject(By.text("BG: Static Drawable")), 5_000L)
        assertTrue("Detail 1 Static Drawable button not found", staticBtn != null)
        staticBtn.click()
        Thread.sleep(300)

        // Back to External Detail 2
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
