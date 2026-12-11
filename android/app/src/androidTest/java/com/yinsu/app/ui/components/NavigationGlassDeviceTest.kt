package com.yinsu.app.ui.components

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinsu.app.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import android.graphics.Color as PixelColor

@RunWith(AndroidJUnit4::class)
class NavigationGlassDeviceTest {
    @Test fun backdropIsBlurredButForegroundStaysSharpAndTheBlurTracksPageUpdates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(instrumentation.targetContext.packageName.endsWith(".audit"))
        assumeTrue(InstrumentationRegistry.getArguments().getString("yinsuNavGlass") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val keyguard = instrumentation.targetContext.getSystemService(KeyguardManager::class.java)
        assumeTrue("The display must be unlocked for the rendering test", keyguard?.isKeyguardLocked == false)
        val sample = AtomicReference<Samples>()
        val showBlue = mutableStateOf(false)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    val glass = checkNotNull(rememberNavigationGlass(enabled = true))
                    Box(Modifier.fillMaxSize()) {
                        Canvas(Modifier.fillMaxSize().then(glass.source)) {
                            drawRect(if (showBlue.value) Color.Blue else Color.White)
                            if (!showBlue.value) drawRect(Color.Black, size = Size(size.width / 2, size.height))
                        }
                        Box(
                            Modifier.align(Alignment.Center).size(180.dp, 100.dp).clip(RoundedCornerShape(24.dp))
                                .then(glass.effect)
                                .onGloballyPositioned {
                                    val origin = it.positionInWindow()
                                    val x = origin.x + it.size.width / 2f
                                    val y = origin.y + it.size.height / 2f
                                    val step = it.size.width / 90f
                                    val sampleY = y + it.size.height * 0.22f
                                    sample.set(Samples(Offset(x - step, sampleY), Offset(x + step, sampleY), Offset(x, y)))
                                },
                        ) {
                            Box(Modifier.align(Alignment.Center).size(8.dp).background(Color.Red))
                        }
                    }
                }
            }
            fun pixels(): IntArray {
                instrumentation.waitForIdleSync()
                val points = checkNotNull(sample.get())
                val screenshot: Bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                return try {
                    listOf(points.left, points.right, points.icon).map {
                        screenshot.getPixel(it.x.roundToInt(), it.y.roundToInt())
                    }.toIntArray()
                } finally {
                    screenshot.recycle()
                }
            }

            val first = awaitPixels(pixels = ::pixels) {
                val left = PixelColor.red(it[0])
                val right = PixelColor.red(it[1])
                left in 20..127 && right in 128..235
            }
            assertTrue("Foreground must be solid red", first[2] == PixelColor.RED)

            scenario.onActivity { showBlue.value = true }
            val updated = awaitPixels(pixels = ::pixels) { it[0] == PixelColor.BLUE && it[1] == PixelColor.BLUE }
            assertTrue("Foreground must stay sharp after backdrop changes", updated[2] == PixelColor.RED)
        }
    }

    private fun awaitPixels(pixels: () -> IntArray, ready: (IntArray) -> Boolean): IntArray {
        repeat(8) {
            Thread.sleep(120)
            val frame = pixels()
            if (ready(frame)) return frame
            if (it == 7) error("Unexpected backdrop pixels: ${frame.map { c -> Integer.toHexString(c) }}")
        }
        error("No frames sampled")
    }

    private data class Samples(val left: Offset, val right: Offset, val icon: Offset)
}
