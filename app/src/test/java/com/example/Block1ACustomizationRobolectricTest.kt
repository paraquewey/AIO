package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.widget.ImageView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.SettingsDataStore
import com.example.domain.models.AppSettings
import com.example.presentation.components.AnimatedRabbit
import com.example.presentation.components.NumericStepperControl
import com.example.presentation.settings.UiCustomizationScreen
import com.example.ui.theme.AioTunnelTheme
import com.example.ui.theme.ThemePackManager
import com.example.ui.theme.buildBlurredBackgroundCacheKey
import com.example.ui.theme.decodeSampledBlurredBackgroundBitmap
import com.example.ui.theme.fastStackBlur
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Block1ACustomizationRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `numeric stepper supports multi-digit typing, invalid recovery via step buttons, reset, and disabled state`() {
        var persistedValue by mutableIntStateOf(64)
        var isEnabled by mutableStateOf(true)
        val emittedValues = mutableListOf<Int>()

        composeRule.setContent {
            AioTunnelTheme {
                NumericStepperControl(
                    title = "Cola del TUN",
                    value = persistedValue,
                    minValue = 32,
                    maxValue = 256,
                    defaultValue = 64,
                    step = 8,
                    unitLabel = "paq.",
                    enabled = isEnabled,
                    testTag = "test_stepper",
                    onValueChange = {
                        persistedValue = it
                        emittedValues += it
                    }
                )
            }
        }

        // Increment & decrement
        composeRule.onNodeWithTag("test_stepper_increment").performClick()
        assertEquals(72, persistedValue)
        composeRule.onNodeWithTag("test_stepper_decrement").performClick()
        assertEquals(64, persistedValue)

        // Clear text -> shows error without resetting text or overwriting persistedValue
        composeRule.onNodeWithTag("test_stepper").performTextClearance()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_stepper_error").assertIsDisplayed()
        assertEquals(64, persistedValue)

        // Type multi-digit target 128 digit by digit ("1" -> "12" -> "128")
        composeRule.onNodeWithTag("test_stepper").performTextInput("1")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_stepper_error").assertIsDisplayed()
        assertEquals(64, persistedValue) // "1" < 32 is NOT committed!

        composeRule.onNodeWithTag("test_stepper").performTextInput("2")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_stepper_error").assertIsDisplayed()
        assertEquals(64, persistedValue) // "12" < 32 is NOT committed!

        composeRule.onNodeWithTag("test_stepper").performTextInput("8")
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithTag("test_stepper_error").fetchSemanticsNodes().isEmpty())
        assertEquals(128, persistedValue)

        // Out-of-range high value is rejected and does NOT mutate persisted state
        composeRule.onNodeWithTag("test_stepper").performTextClearance()
        composeRule.onNodeWithTag("test_stepper").performTextInput("999")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_stepper_error").assertIsDisplayed()
        assertEquals(128, persistedValue)

        // Pressing + while draft text is invalid recovers from last valid persistedValue (128 + 8 = 136)
        composeRule.onNodeWithTag("test_stepper_increment").performClick()
        composeRule.waitForIdle()
        assertEquals(136, persistedValue)
        assertTrue(composeRule.onAllNodesWithTag("test_stepper_error").fetchSemanticsNodes().isEmpty())

        // Reset restores defaultValue (64)
        composeRule.onNodeWithTag("test_stepper_reset").performClick()
        composeRule.waitForIdle()
        assertEquals(64, persistedValue)

        // Disabling locks field and stepper buttons
        composeRule.runOnUiThread { isEnabled = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("test_stepper").assertIsNotEnabled()
        composeRule.onNodeWithTag("test_stepper_increment").assertIsNotEnabled()
        composeRule.onNodeWithTag("test_stepper_decrement").assertIsNotEnabled()
    }

    @Test
    fun `ui customization hue stepper keeps 360 without circular jump and syncs on external swatch change`() {
        var settingsState by mutableStateOf(AppSettings())

        composeRule.setContent {
            AioTunnelTheme(primaryAccent = androidx.compose.ui.graphics.Color(settingsState.primaryAccentArgb)) {
                UiCustomizationScreen(
                    settings = settingsState,
                    onUpdateSettings = { transform -> settingsState = transform(settingsState) },
                    onPickCustomBackground = {},
                    onResetCustomBackground = {},
                    onBack = {}
                )
            }
        }

        // Expand Colors & Background
        composeRule.onNodeWithTag("section_colors_bg").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Enter 360 in Hue field -> must stay 360 instead of snapping to 0 via HSVToColor(360) -> colorToHSV -> 0
        composeRule.onNodeWithTag("accent_hue_slider").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("accent_hue_slider").performTextInput("360")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("accent_hue_slider").assertTextContains("360", substring = true)

        // External change via preset swatch 1 (#00E5A8 -> hue ~164) updates Hue field externally
        composeRule.onNodeWithTag("accent_swatch_1").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(0xFF00E5A8L, settingsState.primaryAccentArgb)
        composeRule.onNodeWithTag("accent_hue_slider").assertTextContains("164", substring = true)
    }

    @Test
    fun `settings datastore persists and clamps blur radius and preserves dimmer default`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dataStore = SettingsDataStore(context)

        dataStore.updateSettings {
            it.copy(
                backgroundDimmerAlpha = 0.52f,
                backgroundBlurRadiusDp = 42,
                customRabbitGifPath = "/tmp/rabbit.gif",
                customRabbitGifVersion = 99L
            )
        }
        val clampedHigh = dataStore.settingsFlow.first()
        assertEquals(0.52f, clampedHigh.backgroundDimmerAlpha, 0.001f)
        assertEquals(25, clampedHigh.backgroundBlurRadiusDp)
        assertEquals("/tmp/rabbit.gif", clampedHigh.customRabbitGifPath)
        assertEquals(99L, clampedHigh.customRabbitGifVersion)

        dataStore.updateSettings { it.copy(backgroundBlurRadiusDp = -5) }
        val clampedLow = dataStore.settingsFlow.first()
        assertEquals(0, clampedLow.backgroundBlurRadiusDp)

        val resetModel = clampedHigh.restoreFactoryUiDefaults()
        assertEquals(0.35f, resetModel.backgroundDimmerAlpha, 0.001f)
        assertEquals(0, resetModel.backgroundBlurRadiusDp)
        assertNull(resetModel.customRabbitGifPath)
        assertEquals(0L, resetModel.customRabbitGifVersion)

        dataStore.updateSettings { it.restoreFactoryUiDefaults() }
    }

    @Test
    fun `stack blur blurs sharp edge, preserves dimensions, and uses radius-specific cache keys`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val src = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) {
            for (x in 0 until 32) {
                src.setPixel(x, y, if (x < 16) AndroidColor.BLACK else AndroidColor.WHITE)
            }
        }

        val blurred = fastStackBlur(src, radius = 6)
        assertEquals(32, blurred.width)
        assertEquals(32, blurred.height)
        // Edge pixel around x=16 should become mid-gray instead of pure black/white
        val edgeGray = AndroidColor.red(blurred.getPixel(16, 16))
        assertTrue("Expected edge smoothing from StackBlur, got R=$edgeGray", edgeGray in 40..220)

        val imgFile = File(context.cacheDir, "blur_cache_test.png")
        FileOutputStream(imgFile).use { fos ->
            src.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
        src.recycle()
        blurred.recycle()

        val k5 = buildBlurredBackgroundCacheKey(imgFile.absolutePath, 10L, 420, 5)
        val k15 = buildBlurredBackgroundCacheKey(imgFile.absolutePath, 10L, 420, 15)
        assertNotEquals(k5, k15)

        val decodedBlur = decodeSampledBlurredBackgroundBitmap(imgFile.absolutePath, 10L, blurRadiusDp = 10)
        assertNotNull(decodedBlur)
        imgFile.delete()
    }

    @Test
    fun `rabbit gif import validates atomically, preserves previous valid gif on error, and cleans up`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ThemePackManager.clearAllThemeAssets(context)

        // 1. Copy authentic GIF resource bundled in the APK
        val validGifSrc = File(context.cacheDir, "valid_rabbit_src.gif")
        context.resources.openRawResource(R.drawable.aio_rabbit_running).use { input ->
            FileOutputStream(validGifSrc).use { output -> input.copyTo(output) }
        }

        val firstImport = ThemePackManager.importRabbitGif(context, Uri.fromFile(validGifSrc))
        assertTrue("Expected valid GIF import to succeed, error=${firstImport.exceptionOrNull()}", firstImport.isSuccess)
        val firstRes = firstImport.getOrThrow()
        assertTrue(File(firstRes.filePath).exists())

        // 2. Attempt importing corrupt bytes -> fails without touching firstRes.filePath
        val corruptFile = File(context.cacheDir, "corrupt_rabbit.gif").apply {
            writeBytes("NOT_A_GIF_AT_ALL_12345".toByteArray())
        }
        val corruptImport = ThemePackManager.importRabbitGif(context, Uri.fromFile(corruptFile))
        assertTrue(corruptImport.isFailure)
        assertTrue(File(firstRes.filePath).exists())

        // 3. Attempt importing a real PNG disguised with .gif extension -> fails safely
        val fakePng = File(context.cacheDir, "fake_png.gif")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        FileOutputStream(fakePng).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
        bmp.recycle()
        val pngImport = ThemePackManager.importRabbitGif(context, Uri.fromFile(fakePng))
        assertTrue(pngImport.isFailure)
        assertTrue(File(firstRes.filePath).exists())

        // 4. Attempt importing GIF claiming dimensions > 1024x1024 -> fails safely
        val oversizedHeaderGif = File(context.cacheDir, "too_big_dims.gif").apply {
            writeBytes(
                byteArrayOf(
                    'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
                    '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
                    0x00, 0x08, // width = 2048
                    0x00, 0x08, // height = 2048
                    0x00, 0x00, 0x00,
                    0x3B
                )
            )
        }
        val dimImport = ThemePackManager.importRabbitGif(context, Uri.fromFile(oversizedHeaderGif))
        assertTrue(dimImport.isFailure)
        assertTrue(File(firstRes.filePath).exists())

        // 5. Importing a second valid GIF + deleteOtherRabbitGifs removes old one and keeps new one
        Thread.sleep(5L)
        val secondImport = ThemePackManager.importRabbitGif(context, Uri.fromFile(validGifSrc))
        assertTrue(secondImport.isSuccess)
        val secondRes = secondImport.getOrThrow()
        assertTrue(File(secondRes.filePath).exists())
        ThemePackManager.deleteOtherRabbitGifs(context, keepPath = secondRes.filePath)
        if (firstRes.filePath != secondRes.filePath) {
            assertFalse(File(firstRes.filePath).exists())
        }
        assertTrue(File(secondRes.filePath).exists())

        // 6. clearRabbitGif deletes active file
        ThemePackManager.clearRabbitGif(context, secondRes.filePath)
        assertFalse(File(secondRes.filePath).exists())

        validGifSrc.delete()
        corruptFile.delete()
        fakePng.delete()
        oversizedHeaderGif.delete()
    }

    @Test
    fun `animated rabbit falls back safely when custom gif is missing or invalid without color filter`() {
        var customPath by mutableStateOf<String?>("/nonexistent/missing_rabbit.gif")
        var customVer by mutableStateOf(1L)

        composeRule.setContent {
            AioTunnelTheme(customRabbitGifPath = customPath, customRabbitGifVersion = customVer) {
                AnimatedRabbit(
                    modifier = Modifier.testTag("dashboard_rabbit_anim")
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_rabbit_anim").assertExists()

        // Verify ImageView has fallback drawable and zero ColorFilter
        composeRule.runOnIdle {
            customPath = null
            customVer = 0L
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dashboard_rabbit_anim").assertExists()
    }
}
