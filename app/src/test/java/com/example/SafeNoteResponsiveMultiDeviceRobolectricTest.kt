package com.example

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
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
import androidx.compose.ui.test.assertIsDisplayed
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

    private class FakeMeasuredWebView(
        context: Context,
        private val scaleProvider: () -> Float,
        private val contentHeightProvider: (widthPx: Int) -> Int
    ) : SafeNoteInternalWebView(context) {
        var lastWidthPx: Int = 0

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getScale(): Float = scaleProvider()

        override fun getContentHeight(): Int = contentHeightProvider(lastWidthPx)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val w = MeasureSpec.getSize(widthMeasureSpec)
            if (w > 0) {
                lastWidthPx = w
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (w > 0) lastWidthPx = w
            super.onSizeChanged(w, h, oldw, oldh)
        }
    }

    private fun flushUiAndWait() {
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        }
        composeRule.waitForIdle()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp-port-mdpi")
    fun `compact phone portrait propagates 1600px height on about_blank callback`() {
        var mountedView: FakeMeasuredWebView? = null
        var simulatedHeightCss = 1600

        composeRule.setContent {
            AioTunnelTheme {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    SafeNoteHtmlWebViewImpl(
                        profileKey = "p-compact",
                        htmlContent = "<div style='height:1600px'>Ilustración</div>",
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("safe_note_test"),
                        webViewFactory = { ctx ->
                            FakeMeasuredWebView(
                                context = ctx,
                                scaleProvider = { 1.0f },
                                contentHeightProvider = { simulatedHeightCss }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        // Android WebView loadDataWithBaseURL(null, ...) always invokes onPageFinished with "about:blank".
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()

        val bounds = composeRule.onNodeWithTag("safe_note_test").getUnclippedBoundsInRoot()
        assertEquals(320.dp.value, bounds.width.value, 2f)
        assertTrue(
            "Expected uncapped height >= 1600.dp on compact phone, got ${bounds.height}",
            bounds.height >= 1600.dp
        )
    }

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h915dp-port-420dpi")
    fun `samsung a54 class 412x915dp 420dpi scales 1600px 138px and 2500px without clipping`() {
        var mountedView: FakeMeasuredWebView? = null
        var simulatedHeightCss = 1600
        var profileKey by mutableStateOf("p-1600")
        var html by mutableStateOf("<svg viewBox='0 0 360 1600' width='360' height='1600'></svg>")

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
                                contentHeightProvider = { simulatedHeightCss }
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

        val bounds1600 = composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot()
        assertEquals(1602f, bounds1600.height.value, 2f)

        // Switch to short 138px note -> must shrink cleanly without retaining 1602dp
        composeRule.runOnUiThread {
            simulatedHeightCss = 138
            profileKey = "p-138"
            html = "<div>Nota breve</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()

        val bounds138 = composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot()
        assertEquals(140f, bounds138.height.value, 2f)

        // Switch to very tall 2500px note -> must expand cleanly beyond any old cap
        composeRule.runOnUiThread {
            simulatedHeightCss = 2500
            profileKey = "p-2500"
            html = "<div style='height:2500px'>Ultra tall</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()

        val bounds2500 = composeRule.onNodeWithTag("safe_note_a54").getUnclippedBoundsInRoot()
        assertEquals(2502f, bounds2500.height.value, 2f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w1024dp-h768dp-land-xhdpi")
    fun `tablet landscape and split screen width resize recalculates height dynamically`() {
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
                                    contentHeightProvider = { widthPx ->
                                        val widthDp = widthPx / ctx.resources.displayMetrics.density
                                        if (widthDp in 1f..420f) 1540 else 820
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
        assertEquals(822f, wideBounds.height.value, 2f)

        // Simulate split-screen / portrait fold resize to narrow 320dp width
        composeRule.runOnUiThread {
            containerWidthDp = 320.dp
        }
        flushUiAndWait()
        flushUiAndWait()

        val narrowBounds = composeRule.onNodeWithTag("safe_note_tablet").getUnclippedBoundsInRoot()
        assertEquals(320f, narrowBounds.width.value, 2f)
        assertEquals(1542f, narrowBounds.height.value, 2f)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w393dp-h851dp-port-xxhdpi")
    fun `pre_draw before new document commit never leaks previous profile stale tall height`() {
        var mountedView: FakeMeasuredWebView? = null
        var simulatedHeightCss = 2200
        var profileKey by mutableStateOf("p-first")
        var html by mutableStateOf("<div style='height:2200px'>First</div>")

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
                                contentHeightProvider = { simulatedHeightCss }
                            ).also { mountedView = it }
                        }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val webView = requireNotNull(mountedView)
        composeRule.runOnUiThread {
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        assertEquals(2202f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 2f)

        // Switch profile while Chromium temporarily still holds the old 2200 height before commit
        composeRule.runOnUiThread {
            profileKey = "p-second"
            html = "<div>Short second note</div>"
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            webView.viewTreeObserver.dispatchOnPreDraw()
        }
        composeRule.waitForIdle()

        // Must stay at initial 48.dp placeholder rather than leaking 2202.dp from p-first
        assertEquals(48f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 1f)

        // Once p-second commits its real 138px height, it expands cleanly to 140.dp
        composeRule.runOnUiThread {
            simulatedHeightCss = 138
            webView.webViewClient.onPageFinished(webView, "about:blank")
        }
        flushUiAndWait()
        assertEquals(140f, composeRule.onNodeWithTag("safe_note_switch").getUnclippedBoundsInRoot().height.value, 2f)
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
    fun `computeSafeNoteHeightDp and wrapSafeNoteHtml preserve svg height and scale across densities`() {
        val svgHtml = "<svg width='600' height='1600'><rect width='600' height='1600'/></svg>"
        val wrappedSvg = wrapSafeNoteHtml(svgHtml)
        assertTrue(wrappedSvg.contains("width=device-width"))
        assertTrue(wrappedSvg.contains("svg, table, pre { max-width: 100% !important; }"))
        // Must not force height:auto !important onto <svg> without viewBox (which collapses height to 150px)
        assertFalse(wrappedSvg.contains("img, svg { height: auto !important; }"))

        val densities = listOf(1.0f, 1.5f, 2.0f, 2.625f, 3.0f, 4.0f)
        val cssHeights = listOf(138, 480, 1600, 2400, 3200)
        for (d in densities) {
            val densityObj = Density(d)
            for (h in cssHeights) {
                val measured = computeSafeNoteHeightDp(
                    contentHeightCssPx = h,
                    webViewScale = d,
                    density = densityObj
                )
                assertEquals((h + 2).toFloat(), measured!!.value, 0.01f)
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
        assertTrue("Expected positive NOTE webview height, got ${noteBounds.height}", noteBounds.height >= 48.dp)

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
