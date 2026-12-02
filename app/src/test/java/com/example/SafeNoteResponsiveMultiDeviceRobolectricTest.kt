package com.example

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.example.domain.models.ConnectionState
import com.example.domain.models.ProfileSecrets
import com.example.domain.models.TunnelProfile
import com.example.domain.models.TunnelProtocol
import com.example.presentation.components.SafeNoteHtmlWebViewImpl
import com.example.presentation.components.SafeNoteInternalWebView
import com.example.presentation.components.computeSafeNoteHeightDp
import com.example.presentation.components.wrapSafeNoteHtml
import com.example.presentation.configs.ProfileEditorScreen
import com.example.presentation.dashboard.DashboardScreen
import com.example.ui.theme.AioTunnelTheme
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafeNoteResponsiveMultiDeviceRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Simulates real Android Chromium WebView behavior where `contentHeight` can be at least
     * the WebView's own assigned viewport height (`max(intrinsicCssPx, viewportHeightCssPx)`),
     * exposing any circular feedback loop immediately.
     */
    private class FakeMeasuredWebView(
        context: Context,
        private val scaleProvider: () -> Float,
        private val contentHeightProvider: (widthPx: Int, viewportCssHeight: Int) -> Int
    ) : SafeNoteInternalWebView(context) {
        var lastWidthPx: Int = 0
        var lastMeasuredHeightPx: Int = 0

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getScale(): Float = scaleProvider()

        override fun getContentHeight(): Int {
            val density = context.resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
            val viewportCss = (lastMeasuredHeightPx / density).roundToInt()
            return contentHeightProvider(lastWidthPx, viewportCss)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            if (w > 0) lastWidthPx = w
            if (h > 0) lastMeasuredHeightPx = h
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (w > 0) lastWidthPx = w
            if (h > 0) lastMeasuredHeightPx = h
            super.onSizeChanged(w, h, oldw, oldh)
        }
    }

    private fun flushUiAndWait() {
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        }
        composeRule.waitForIdle()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp-port-mdpi")
    fun `compact phone portrait converges at 1600px on about_blank callback without growing`() {
        var mountedView: FakeMeasuredWebView? = null
        val simulatedHeightCss = 1600

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    SafeNoteHtmlWebViewImpl(
                        profileKey = "p-compact",
                        htmlContent = "<svg width='360' height='1600'><rect width='360' height='1600'/></svg>",
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("safe_note_test"),
                        webViewFactory = { ctx ->
                            FakeMeasuredWebView(
                                context = ctx,
                                scaleProvider = { 1.0f },
                                contentHeightProvider = { _, viewportCss ->
                                    maxOf(simulatedHeightCss, viewportCss)
                                }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        composeRule.runOnUiThread {
            webView.webViewClient.onPageCommitVisible(webView, "about:blank")
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        val firstSettled = composeRule.onNodeWithTag("safe_note_test").getUnclippedBoundsInRoot()

        // Extra frames and looper cycles must NOT inflate height beyond 1600.dp
        repeat(4) { flushUiAndWait() }
        val afterExtraCycles = composeRule.onNodeWithTag("safe_note_test").getUnclippedBoundsInRoot()

        assertEquals(320.dp.value, firstSettled.width.value, 2f)
        assertEquals(1600f, firstSettled.height.value, 1f)
        assertEquals(firstSettled.height.value, afterExtraCycles.height.value, 0.5f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h915dp-port-420dpi")
    fun `short 138px, svg 1600px, and 2800px notes converge and remain stable without infinite growth`() {
        var mountedView: FakeMeasuredWebView? = null
        var intrinsicHeightCss = 138
        var profileKey by mutableStateOf("p-138")
        var html by mutableStateOf("<div style='height:138px'>Nota corta</div>")

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    SafeNoteHtmlWebViewImpl(
                        profileKey = profileKey,
                        htmlContent = html,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("safe_note_a54"),
                        webViewFactory = { ctx ->
                            FakeMeasuredWebView(
                                context = ctx,
                                scaleProvider = { ctx.resources.displayMetrics.density },
                                // Real Chromium behavior: LayoutView is at least viewport height
                                contentHeightProvider = { _, viewportCss ->
                                    maxOf(intrinsicHeightCss, viewportCss)
                                }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        composeRule.runOnUiThread {
            webView.webViewClient.onPageCommitVisible(webView, "about:blank")
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        repeat(4) { flushUiAndWait() }
        assertEquals(138f, composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot().height.value, 1f)

        // 1600px SVG converges to 1600.dp and remains stable
        composeRule.runOnUiThread {
            intrinsicHeightCss = 1600
            profileKey = "p-1600"
            html = "<svg width='380' height='1600'></svg>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageCommitVisible(webView, "about:blank")
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        repeat(4) { flushUiAndWait() }
        assertEquals(1600f, composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot().height.value, 1f)

        // 2800px HTML converges to 2800.dp without cap or further growth
        composeRule.runOnUiThread {
            intrinsicHeightCss = 2800
            profileKey = "p-2800"
            html = "<div style='height:2800px'>Ultra tall</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        repeat(4) { flushUiAndWait() }
        assertEquals(2800f, composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot().height.value, 1f)

        // Switching back down to 138px shrinks cleanly and stays at 138.dp
        composeRule.runOnUiThread {
            intrinsicHeightCss = 138
            profileKey = "p-138-back"
            html = "<div style='height:138px'>De vuelta a corta</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        repeat(4) { flushUiAndWait() }
        assertEquals(138f, composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot().height.value, 1f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h915dp-port-420dpi")
    fun `viewport-relative css (min-height 100pct, height 100vh, no explicit height) never grows infinitely`() {
        val minHeight100Html = wrapSafeNoteHtml("<div style='min-height:100%'>Contenido corto</div>")
        assertTrue(minHeight100Html.contains("height: auto !important"))
        assertTrue(minHeight100Html.contains("min-height: 0 !important"))

        val vh100Html = wrapSafeNoteHtml(
            "<style>.hero{min-height:100vh;height:100dvh;}</style>" +
                "<div class='hero' style='height:100vh;min-height:50vh'>Texto 100vh en contenido</div>"
        )
        assertFalse(vh100Html.contains("min-height:100vh", ignoreCase = true))
        assertFalse(vh100Html.contains("height:100vh", ignoreCase = true))
        assertFalse(vh100Html.contains("height:100dvh", ignoreCase = true))
        // Visible body text mentioning 100vh stays intact
        assertTrue(vh100Html.contains("Texto 100vh en contenido"))

        var mountedView: FakeMeasuredWebView? = null
        var contentType by mutableStateOf("no-explicit-height")
        var html by mutableStateOf("<p>Texto breve sin altura CSS explícita</p>")

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    SafeNoteHtmlWebViewImpl(
                        profileKey = contentType,
                        htmlContent = html,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("safe_note_viewport"),
                        webViewFactory = { ctx ->
                            FakeMeasuredWebView(
                                context = ctx,
                                scaleProvider = { ctx.resources.displayMetrics.density },
                                contentHeightProvider = { _, viewportCss ->
                                    when (contentType) {
                                        // Even under adversarial viewport coupling, bounded measure converges
                                        "100vh" -> viewportCss + 12
                                        "min-100pct" -> maxOf(28, viewportCss)
                                        else -> maxOf(24, viewportCss)
                                    }
                                }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val webView = requireNotNull(mountedView)

        // Case 1: Document without explicit CSS height stays compact & constant
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        val compactH1 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        repeat(5) { flushUiAndWait() }
        val compactH2 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        assertEquals(24f, compactH1, 1f)
        assertEquals(compactH1, compactH2, 0.5f)

        // Case 2: min-height: 100% stays at intrinsic content (~28.dp) and never grows
        composeRule.runOnUiThread {
            contentType = "min-100pct"
            html = "<div style='min-height:100%'>Mínimo 100%</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        val pctH1 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        repeat(5) { flushUiAndWait() }
        val pctH2 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        assertEquals(28f, pctH1, 1f)
        assertEquals(pctH1, pctH2, 0.5f)

        // Case 3: height: 100vh stops cleanly after bounded commit passes instead of infinite expansion
        composeRule.runOnUiThread {
            contentType = "100vh"
            html = "<div style='height:100vh'>Bloque 100vh</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        val vhH1 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        repeat(6) { flushUiAndWait() }
        val vhH2 = composeRule.onNodeWithTag("safe_note_viewport").getUnclippedBoundsInRoot().height.value
        assertTrue("Expected bounded convergence, got $vhH1", vhH1 <= 64f)
        assertEquals("Height must remain frozen once settled", vhH1, vhH2, 0.5f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w1024dp-h768dp-land-xhdpi")
    fun `width resize 680dp to 320dp and back to 680dp expands and shrinks accurately`() {
        var mountedView: FakeMeasuredWebView? = null
        var containerWidthDp by mutableStateOf(680.dp)

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Box(modifier = Modifier.width(containerWidthDp)) {
                        SafeNoteHtmlWebViewImpl(
                            profileKey = "p-tablet",
                            htmlContent = "<p>Texto largo adaptable con tablas e ilustraciones</p>",
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("safe_note_tablet"),
                            webViewFactory = { ctx ->
                                FakeMeasuredWebView(
                                    context = ctx,
                                    scaleProvider = { ctx.resources.displayMetrics.density },
                                    contentHeightProvider = { widthPx, viewportCss ->
                                        val widthDp = widthPx / ctx.resources.displayMetrics.density
                                        val intrinsic = if (widthDp in 1f..420f) 1540 else 820
                                        maxOf(intrinsic, viewportCss)
                                    }
                                ).also { mountedView = it }
                            }
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()

        val wideBounds = composeRule.onNodeWithTag("safe_note_tablet").getUnclippedBoundsInRoot()
        assertEquals(680f, wideBounds.width.value, 2f)
        assertEquals(820f, wideBounds.height.value, 1f)

        // Narrow to 320dp -> text reflows taller (1540.dp) and converges
        composeRule.runOnUiThread { containerWidthDp = 320.dp }
        flushUiAndWait()
        repeat(3) { flushUiAndWait() }

        val narrowBounds = composeRule.onNodeWithTag("safe_note_tablet").getUnclippedBoundsInRoot()
        assertEquals(320f, narrowBounds.width.value, 2f)
        assertEquals(1540f, narrowBounds.height.value, 1f)

        // Expand back to 680dp -> must shrink back to 820.dp despite viewport-coupled maxOf()
        composeRule.runOnUiThread { containerWidthDp = 680.dp }
        flushUiAndWait()
        repeat(3) { flushUiAndWait() }

        val restoredBounds = composeRule.onNodeWithTag("safe_note_tablet").getUnclippedBoundsInRoot()
        assertEquals(680f, restoredBounds.width.value, 2f)
        assertEquals(820f, restoredBounds.height.value, 1f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w393dp-h851dp-port-xxhdpi")
    fun `rapid profile switching and empty-to-loaded transition converge cleanly`() {
        var mountedView: FakeMeasuredWebView? = null
        var intrinsicHeightCss = 0
        var profileKey by mutableStateOf("p-empty")
        var html by mutableStateOf("")

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    SafeNoteHtmlWebViewImpl(
                        profileKey = profileKey,
                        htmlContent = html,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("safe_note_switch"),
                        webViewFactory = { ctx ->
                            FakeMeasuredWebView(
                                context = ctx,
                                scaleProvider = { 3.0f },
                                contentHeightProvider = { _, viewportCss ->
                                    maxOf(intrinsicHeightCss, viewportCss)
                                }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val webView = requireNotNull(mountedView)

        // Empty HTML starts at 0.dp and does not expand even if blank page finishes
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        assertEquals(0f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 1f)

        // Load a 1600px document after empty state -> expands to 1600.dp and stops
        composeRule.runOnUiThread {
            intrinsicHeightCss = 1600
            profileKey = "p-loaded-1"
            html = "<div style='height:1600px'>Loaded</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        assertEquals(1600f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 1f)

        // Rapid profile switching: p1 -> p2 -> p3 before commits complete
        composeRule.runOnUiThread {
            intrinsicHeightCss = 2200
            profileKey = "p-rapid-1"
            html = "<div style='height:2200px'>R1</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            intrinsicHeightCss = 900
            profileKey = "p-rapid-2"
            html = "<div style='height:900px'>R2</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            intrinsicHeightCss = 138
            profileKey = "p-rapid-3"
            html = "<div style='height:138px'>R3</div>"
        }
        composeRule.waitForIdle()

        // Before commit, baseline stays at 24.dp (never leaks 1600 or 2200)
        assertEquals(24f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 1f)

        // Once R3 commits, converges to 138.dp and remains frozen
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        repeat(4) { flushUiAndWait() }
        assertEquals(138f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 1f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h915dp-port-420dpi")
    fun `safe note webview enforces hardened settings responsive viewport and blocks unsafe urls`() {
        var mountedView: SafeNoteInternalWebView? = null
        composeRule.setContent {
            AioTunnelTheme {
                SafeNoteHtmlWebViewImpl(
                    profileKey = "sec-1",
                    htmlContent = "<div>Seguridad</div>",
                    modifier = Modifier.fillMaxWidth(),
                    webViewFactory = { ctx ->
                        SafeNoteInternalWebView(ctx).also { mountedView = it }
                    }
                )
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        val settings = webView.settings
        assertFalse(settings.javaScriptEnabled)
        assertFalse(settings.javaScriptCanOpenWindowsAutomatically)
        assertTrue(settings.blockNetworkLoads)
        assertTrue(settings.blockNetworkImage)
        assertFalse(settings.allowFileAccess)
        assertFalse(settings.allowContentAccess)
        assertFalse(settings.domStorageEnabled)
        assertTrue(settings.useWideViewPort)
        assertFalse(settings.loadWithOverviewMode)
        assertEquals(WebSettings.LayoutAlgorithm.NORMAL, settings.layoutAlgorithm)

        val client = webView.webViewClient
        assertTrue(client.shouldOverrideUrlLoading(webView, mockWebRequest("https://evil.example/")))

        assertNotNull(client.shouldInterceptRequest(webView, mockWebRequest("https://evil.example/img.png")))
        assertNotNull(client.shouldInterceptRequest(webView, mockWebRequest("http://evil.example/a.css")))
        assertNotNull(client.shouldInterceptRequest(webView, mockWebRequest("file:///etc/passwd")))
        assertNotNull(client.shouldInterceptRequest(webView, mockWebRequest("content://media/1")))
        assertNotNull(client.shouldInterceptRequest(webView, mockWebRequest("javascript:alert(1)")))
        assertNull(client.shouldInterceptRequest(webView, mockWebRequest("data:image/png;base64,iVBORw0KGgo=")))
        assertNull(client.shouldInterceptRequest(webView, mockWebRequest("about:blank")))
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp-port-mdpi")
    fun `dashboard and editor render NOTE cleanly on compact phone portrait`() {
        assertDashboardAndEditorRenderNote()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w568dp-h320dp-land-hdpi")
    fun `dashboard and editor render NOTE cleanly on compact phone landscape`() {
        assertDashboardAndEditorRenderNote()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w800dp-h1280dp-port-xhdpi")
    fun `dashboard and editor render NOTE cleanly on tablet portrait`() {
        assertDashboardAndEditorRenderNote()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w1280dp-h800dp-land-xhdpi")
    fun `dashboard and editor render NOTE cleanly on tablet landscape`() {
        assertDashboardAndEditorRenderNote()
    }

    @Test
    fun `computeSafeNoteHeightDp converts css height across densities without +2dp drift or upward scale amplification`() {
        val densities = listOf(1.0f, 1.5f, 2.0f, 2.625f, 3.0f, 4.0f)
        val cssHeights = listOf(138, 480, 1600, 2500, 3000)
        for (d in densities) {
            val densityObj = Density(d)
            for (h in cssHeights) {
                val measured = computeSafeNoteHeightDp(
                    contentHeightCssPx = h,
                    webViewScale = d,
                    density = densityObj
                )
                assertEquals(h.toFloat(), measured!!.value, 0.01f)

                // Slight positive scale jitter (e.g. OEM rounding d * 1.015f) must NOT amplify height
                val jittered = computeSafeNoteHeightDp(
                    contentHeightCssPx = h,
                    webViewScale = d * 1.015f,
                    density = densityObj
                )
                assertEquals(h.toFloat(), jittered!!.value, 0.01f)
            }
        }
    }

    private fun assertDashboardAndEditorRenderNote() {
        val profile = TunnelProfile(
            id = "multi-cfg-1",
            name = "Multi Config Node",
            protocol = TunnelProtocol.SSH,
            host = "198.51.100.44",
            port = 443,
            noteHtmlEnabled = true,
            noteHtml = "<div style='height:1600px;color:#00FF87'>Ilustración 1600px</div>"
        )
        var showEditor by mutableStateOf(false)

        composeRule.setContent {
            AioTunnelTheme {
                if (!showEditor) {
                    DashboardScreen(
                        connectionState = ConnectionState.Disconnected,
                        profiles = listOf(profile),
                        selectedProfile = profile,
                        sessionDurationSeconds = 0L,
                        isRefreshingExitIp = false,
                        onToggleConnection = {},
                        onSelectProfile = {},
                        onRefreshExitIp = {},
                        onOpenServers = {},
                        onOpenCreateConfig = {},
                        onOpenConsole = {},
                        onDismissError = {},
                        isAdminMode = true
                    )
                } else {
                    ProfileEditorScreen(
                        existingProfile = profile,
                        existingSecrets = ProfileSecrets(),
                        installedApps = emptyList(),
                        onLoadInstalledApps = {},
                        onSave = { _, _ -> },
                        onBack = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("dashboard_note_card").performScrollTo().assertExists()
        composeRule.onNodeWithTag("dashboard_note_webview").assertExists()
        val noteBounds = composeRule.onNodeWithTag("dashboard_note_webview").getUnclippedBoundsInRoot()
        assertTrue("Expected positive NOTE webview width, got ${noteBounds.width}", noteBounds.width > 100.dp)
        assertTrue("Expected positive NOTE webview height, got ${noteBounds.height}", noteBounds.height >= 24.dp)

        composeRule.runOnUiThread { showEditor = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_note_html_preview").performScrollTo().assertExists()
        val previewBounds = composeRule.onNodeWithTag("editor_note_html_preview").getUnclippedBoundsInRoot()
        assertTrue("Expected positive Editor preview width, got ${previewBounds.width}", previewBounds.width > 100.dp)
    }

    private fun mockWebRequest(urlString: String): WebResourceRequest {
        val parsed = Uri.parse(urlString)
        return object : WebResourceRequest {
            override fun getUrl(): Uri = parsed
            override fun isForMainFrame(): Boolean = false
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
    }
}
