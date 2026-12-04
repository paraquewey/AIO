package com.example

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.SettingsDataStore
import com.example.domain.models.AppSettings
import com.example.domain.models.DnsMode
import com.example.domain.models.DnsSlotSource
import com.example.presentation.settings.DnsProviderOption
import com.example.presentation.settings.NetworkResilienceSettingsScreen
import com.example.presentation.settings.launchBatteryOptimizationSettings
import com.example.ui.theme.AioTunnelTheme
import com.example.vpn.monitor.NetworkMonitor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Block1BRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `settings migration handles fresh install, saved dns mode, partial prefs, existing room profiles, idempotency, and unknown enums`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Case 1: Fresh install (empty DataStore + 0 Room profiles) -> SYSTEM_DEFAULT / SYSTEM
        val freshStore = SettingsDataStore(context, hasExistingProfiles = { false })
        freshStore.seedRawPreferencesForTesting(clearFirst = true)
        freshStore.ensureDnsDefaultsMigrated()
        val freshSettings = freshStore.settingsFlow.first()
        assertEquals(DnsMode.SYSTEM_DEFAULT, freshSettings.defaultDnsMode)
        assertEquals("", freshSettings.defaultDnsServer)
        assertEquals("", freshSettings.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.SYSTEM, freshSettings.dns1Source)
        assertEquals(DnsSlotSource.SYSTEM, freshSettings.dns2Source)

        // Idempotency: user switches to PLAIN_DNS + 8.8.8.8, running migration again preserves user edit
        freshStore.updateSettings {
            it.copy(
                defaultDnsMode = DnsMode.PLAIN_DNS,
                defaultDnsServer = "8.8.8.8",
                dns1Source = DnsSlotSource.PRESET
            )
        }
        val secondPassStore = SettingsDataStore(context, hasExistingProfiles = { false })
        secondPassStore.ensureDnsDefaultsMigrated()
        val afterIdempotentPass = secondPassStore.settingsFlow.first()
        assertEquals(DnsMode.PLAIN_DNS, afterIdempotentPass.defaultDnsMode)
        assertEquals("8.8.8.8", afterIdempotentPass.defaultDnsServer)
        assertEquals(DnsSlotSource.PRESET, afterIdempotentPass.dns1Source)

        // Case 2: Existing user with saved DNS_MODE -> preserved untouched
        val savedStore = SettingsDataStore(context, hasExistingProfiles = { false })
        savedStore.seedRawPreferencesForTesting(clearFirst = true) { prefs ->
            prefs[SettingsDataStore.Keys.DNS_MODE] = DnsMode.DNS_OVER_HTTPS.name
            prefs[SettingsDataStore.Keys.DNS_SERVER] = "9.9.9.9"
            prefs[SettingsDataStore.Keys.DNS_SERVER_SECONDARY] = "8.8.4.4"
        }
        savedStore.ensureDnsDefaultsMigrated()
        val savedSettings = savedStore.settingsFlow.first()
        assertEquals(DnsMode.DNS_OVER_HTTPS, savedSettings.defaultDnsMode)
        assertEquals("9.9.9.9", savedSettings.defaultDnsServer)
        assertEquals("8.8.4.4", savedSettings.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.CUSTOM, savedSettings.dns1Source)
        assertEquals(DnsSlotSource.PRESET, savedSettings.dns2Source)

        // Case 3: Partial DataStore (other keys present, DNS_MODE missing) -> preserves legacy DoH
        val partialStore = SettingsDataStore(context, hasExistingProfiles = { false })
        partialStore.seedRawPreferencesForTesting(clearFirst = true) { prefs ->
            prefs[SettingsDataStore.Keys.AUTO_RECONNECT] = false
        }
        partialStore.ensureDnsDefaultsMigrated()
        val partialSettings = partialStore.settingsFlow.first()
        assertEquals(DnsMode.DNS_OVER_HTTPS, partialSettings.defaultDnsMode)
        assertEquals("1.1.1.1", partialSettings.defaultDnsServer)
        assertEquals("1.0.0.1", partialSettings.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.LEGACY, partialSettings.dns1Source)
        assertEquals(DnsSlotSource.LEGACY, partialSettings.dns2Source)

        // Case 4: Empty DataStore + existing Room profile -> preserves legacy DoH
        val upgradeRoomStore = SettingsDataStore(context, hasExistingProfiles = { true })
        upgradeRoomStore.seedRawPreferencesForTesting(clearFirst = true)
        upgradeRoomStore.ensureDnsDefaultsMigrated()
        val roomUpgradeSettings = upgradeRoomStore.settingsFlow.first()
        assertEquals(DnsMode.DNS_OVER_HTTPS, roomUpgradeSettings.defaultDnsMode)
        assertEquals("1.1.1.1", roomUpgradeSettings.defaultDnsServer)
        assertEquals("1.0.0.1", roomUpgradeSettings.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.LEGACY, roomUpgradeSettings.dns1Source)
        assertEquals(DnsSlotSource.LEGACY, roomUpgradeSettings.dns2Source)

        // Case 5: Unknown/corrupted DnsSlotSource enum decodes safely as LEGACY
        val corruptEnumStore = SettingsDataStore(context, hasExistingProfiles = { false })
        corruptEnumStore.seedRawPreferencesForTesting(clearFirst = true) { prefs ->
            prefs[SettingsDataStore.Keys.DNS_DEFAULTS_MIGRATED_V1] = true
            prefs[SettingsDataStore.Keys.DNS_MODE] = DnsMode.PLAIN_DNS.name
            prefs[SettingsDataStore.Keys.DNS_SERVER] = "8.8.8.8"
            prefs[SettingsDataStore.Keys.DNS1_SOURCE] = "FUTURE_UNKNOWN_ENUM"
            prefs[SettingsDataStore.Keys.DNS2_SOURCE] = "ANOTHER_UNKNOWN"
        }
        val corruptSettings = corruptEnumStore.settingsFlow.first()
        assertEquals(DnsSlotSource.LEGACY, corruptSettings.dns1Source)
        assertEquals(DnsSlotSource.LEGACY, corruptSettings.dns2Source)
    }

    @Test
    fun `network monitor prefers validated network, breaks ties by transport, falls back to non-validated, and ignores late updates`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val monitor = NetworkMonitor(context) {}

        // Non-validated Wi-Fi vs Validated Cellular -> Validated Cellular wins
        monitor.evaluateNetworkAvailable(
            networkId = "wifi-1",
            hasInternet = true,
            isNotVpn = true,
            isVpnTransport = false,
            isValidated = false,
            transportPriority = NetworkMonitor.TRANSPORT_PRIORITY_WIFI,
            dnsServers = listOf("1.1.1.1", "192.168.1.1")
        )
        monitor.evaluateNetworkAvailable(
            networkId = "cell-1",
            hasInternet = true,
            isNotVpn = true,
            isVpnTransport = false,
            isValidated = true,
            transportPriority = NetworkMonitor.TRANSPORT_PRIORITY_CELLULAR,
            dnsServers = listOf("8.8.8.8", "10.0.0.1")
        )
        assertEquals(listOf("8.8.8.8"), monitor.currentPhysicalDns())

        // Validated Wi-Fi arrives -> beats Validated Cellular
        monitor.evaluateCapabilitiesChanged(
            networkId = "wifi-1",
            hasInternet = true,
            isNotVpn = true,
            isVpnTransport = false,
            isValidated = true,
            transportPriority = NetworkMonitor.TRANSPORT_PRIORITY_WIFI
        )
        assertEquals(listOf("1.1.1.1"), monitor.currentPhysicalDns())

        // Validated Ethernet arrives -> beats Validated Wi-Fi
        monitor.evaluateNetworkAvailable(
            networkId = "eth-1",
            hasInternet = true,
            isNotVpn = true,
            isVpnTransport = false,
            isValidated = true,
            transportPriority = NetworkMonitor.TRANSPORT_PRIORITY_ETHERNET,
            dnsServers = listOf("9.9.9.9")
        )
        assertEquals(listOf("9.9.9.9"), monitor.currentPhysicalDns())

        // Lose Ethernet & unvalidate Wi-Fi + lose Cellular -> non-validated Wi-Fi fallback still works
        monitor.evaluateNetworkLost("eth-1")
        monitor.evaluateNetworkLost("cell-1")
        monitor.evaluateCapabilitiesChanged(
            networkId = "wifi-1",
            hasInternet = true,
            isNotVpn = true,
            isVpnTransport = false,
            isValidated = false,
            transportPriority = NetworkMonitor.TRANSPORT_PRIORITY_WIFI
        )
        assertEquals(listOf("1.1.1.1"), monitor.currentPhysicalDns())

        // Late onLinkPropertiesChanged for lost network MUST be ignored
        monitor.evaluateLinkPropertiesChanged("eth-1", listOf("4.2.2.1"))
        assertEquals(listOf("1.1.1.1"), monitor.currentPhysicalDns())
    }

    @Test
    fun `dns1 and dns2 selectors update slots independently, omit adguard unfiltered, and never change dnsMode`() {
        var settingsState by mutableStateOf(
            AppSettings(
                defaultDnsMode = DnsMode.SYSTEM_DEFAULT,
                defaultDnsServer = "",
                defaultDnsServerSecondary = "",
                dns1Source = DnsSlotSource.SYSTEM,
                dns2Source = DnsSlotSource.SYSTEM
            )
        )

        // Verify no AdGuard Unfiltered (.140 / .141) option or IP exists
        assertFalse(DnsProviderOption.entries.any { it.primaryIp == "94.140.14.140" || it.secondaryIp == "94.140.14.141" })
        assertEquals("94.140.14.14", DnsProviderOption.ADGUARD_DEFAULT.primaryIp)
        assertEquals("94.140.15.15", DnsProviderOption.ADGUARD_DEFAULT.secondaryIp)
        assertEquals("94.140.14.15", DnsProviderOption.ADGUARD_FAMILY.primaryIp)
        assertEquals("94.140.15.16", DnsProviderOption.ADGUARD_FAMILY.secondaryIp)

        composeRule.setContent {
            AioTunnelTheme {
                NetworkResilienceSettingsScreen(
                    settings = settingsState,
                    onUpdateSettings = { transform -> settingsState = transform(settingsState) },
                    onBack = {}
                )
            }
        }

        // Select DNS1 = AdGuard (Default): must set 94.140.14.14 + PRESET, keep DNS2 SYSTEM, keep mode SYSTEM_DEFAULT
        composeRule.onNodeWithTag("settings_dns1_provider_adguard_default").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("94.140.14.14", settingsState.defaultDnsServer)
        assertEquals(DnsSlotSource.PRESET, settingsState.dns1Source)
        assertEquals("", settingsState.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.SYSTEM, settingsState.dns2Source)
        assertEquals(DnsMode.SYSTEM_DEFAULT, settingsState.defaultDnsMode)

        // Select DNS2 = AdGuard Family: must set 94.140.15.16 + PRESET, keep DNS1 untouched, keep mode SYSTEM_DEFAULT
        composeRule.onNodeWithTag("settings_dns2_provider_adguard_family").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("94.140.14.14", settingsState.defaultDnsServer)
        assertEquals("94.140.15.16", settingsState.defaultDnsServerSecondary)
        assertEquals(DnsSlotSource.PRESET, settingsState.dns2Source)
        assertEquals(DnsMode.SYSTEM_DEFAULT, settingsState.defaultDnsMode)

        // Explicitly switch mode to DoH then change DNS1 to Google -> mode stays DNS_OVER_HTTPS
        composeRule.onNodeWithTag("settings_dns_mode_dns_over_https").performScrollTo().performClick()
        composeRule.onNodeWithTag("settings_dns1_provider_google").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(DnsMode.DNS_OVER_HTTPS, settingsState.defaultDnsMode)
        assertEquals("8.8.8.8", settingsState.defaultDnsServer)
        assertEquals("94.140.15.16", settingsState.defaultDnsServerSecondary)
        assertTrue(composeRule.onAllNodesWithText("94.140.14.140", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `battery optimization intent launcher cascades cleanly across SecurityException and ActivityNotFoundException`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val attemptedActions = mutableListOf<String>()

        val cascadeContext = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                val action = intent.action.orEmpty()
                attemptedActions.add(action)
                when (action) {
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
                        throw SecurityException("Not permitted on this OEM")
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS ->
                        throw ActivityNotFoundException("No app details activity")
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS -> Unit
                }
            }
        }

        val launched = launchBatteryOptimizationSettings(cascadeContext)
        assertTrue(launched)
        assertEquals(
            listOf(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
            ),
            attemptedActions
        )
    }
}
