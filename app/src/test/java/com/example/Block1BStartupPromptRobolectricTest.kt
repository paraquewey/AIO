package com.example

import android.content.Context
import android.os.PowerManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.SettingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Block1BStartupPromptRobolectricTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun `first launch battery prompt displays once, persists dismissal, and stays hidden when suppressed or exempted`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SettingsDataStore(context)
        runBlocking {
            store.seedRawPreferencesForTesting(clearFirst = true)
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(context.packageName, false)

        // 1) Cold start fresh install -> dialog appears
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("dashboard_status_label").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("battery_opt_prompt_dismiss_button").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("battery_opt_prompt_confirm_button").assertIsDisplayed()
            composeRule.onNodeWithTag("battery_opt_prompt_dismiss_button").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("battery_opt_prompt_dismiss_button").fetchSemanticsNodes().isEmpty()
            }
            var dismissedFlag = false
            val job = CoroutineScope(Dispatchers.Default).launch {
                dismissedFlag = store.settingsFlow.first { it.hasSeenBatteryOptimizationPrompt }.hasSeenBatteryOptimizationPrompt
            }
            composeRule.waitUntil(timeoutMillis = 8_000L) { dismissedFlag }
            job.cancel()
            assertTrue(dismissedFlag)
        }

        // 2) Second cold start -> dialog does NOT re-appear
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("dashboard_status_label").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertTrue(composeRule.onAllNodesWithTag("battery_opt_prompt_dismiss_button").fetchSemanticsNodes().isEmpty())
        }

        // 3) Reset flag, but mark battery optimizations already ignored -> dialog does NOT appear
        runBlocking {
            store.seedRawPreferencesForTesting(clearFirst = true)
        }
        Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(context.packageName, true)
        ActivityScenario.launch(MainActivity::class.java).use {
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("dashboard_status_label").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertTrue(composeRule.onAllNodesWithTag("battery_opt_prompt_dismiss_button").fetchSemanticsNodes().isEmpty())
        }
        assertFalse(runBlocking { store.settingsFlow.first().hasSeenBatteryOptimizationPrompt })
    }

    @Test
    fun `confirming first launch battery prompt persists flag and launches settings intent`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SettingsDataStore(context)
        runBlocking {
            store.seedRawPreferencesForTesting(clearFirst = true)
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(pm).setIgnoringBatteryOptimizations(context.packageName, false)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("dashboard_status_label").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                composeRule.onAllNodesWithTag("battery_opt_prompt_confirm_button").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("battery_opt_prompt_confirm_button").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onAllNodesWithTag("battery_opt_prompt_confirm_button").fetchSemanticsNodes().isEmpty()
            }
            var sameApp = false
            scenario.onActivity { activity ->
                sameApp = activity.application === context.applicationContext
                val nextStarted = Shadows.shadowOf(activity).nextStartedActivity
                assertTrue(nextStarted != null && nextStarted.action != null)
            }
            val app = context.applicationContext as AioTunnelApplication
            var confirmedFlag = false
            val job = CoroutineScope(Dispatchers.Default).launch {
                store.settingsFlow.collect { s ->
                    if (s.hasSeenBatteryOptimizationPrompt) {
                        confirmedFlag = true
                    }
                }
            }
            composeRule.waitUntil(timeoutMillis = 8_000L) { confirmedFlag }
            job.cancel()
            assertTrue(confirmedFlag)
        }
    }
}
