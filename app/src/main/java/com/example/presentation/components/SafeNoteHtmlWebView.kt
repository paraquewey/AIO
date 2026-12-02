package com.example.presentation.components

import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.theme.EmeraldTextPrimary
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private const val SAFE_NOTE_CSP =
    "default-src 'none'; script-src 'none'; connect-src 'none'; object-src 'none'; " +
        "frame-src 'none'; base-uri 'none'; form-action 'none'; " +
        "style-src 'unsafe-inline'; img-src data:; font-src data:;"

private const val BASELINE_NOTE_HEIGHT_DP = 24f
private const val IMAGE_SETTLE_DELAY_MS = 160L

private val STYLE_BLOCK_REGEX = Regex("(?is)(<style\\b[^>]*>)(.*?)(</style>)")
private val INLINE_STYLE_ATTR_REGEX = Regex("(?is)(\\bstyle\\s*=\\s*)([\"'])(.*?)(\\2)")
private val CSS_MIN_HEIGHT_VH_REGEX =
    Regex("(?i)min-height\\s*:\\s*\\d+(?:\\.\\d+)?\\s*(?:d|s|l)?vh\\b(?:\\s*!important)?")
private val CSS_HEIGHT_VH_REGEX =
    Regex("(?i)(?<![a-z-])height\\s*:\\s*\\d+(?:\\.\\d+)?\\s*(?:d|s|l)?vh\\b(?:\\s*!important)?")

internal open class SafeNoteInternalWebView(context: Context) : WebView(context) {
    internal var onAvailableWidthChanged: ((Int) -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != oldw && oldw > 0) {
            onAvailableWidthChanged?.invoke(w)
        }
    }
}

private class SafeNoteLoadTracker {
    val generation = AtomicLong(0L)

    @Volatile
    var activeLoadGen: Long = 0L

    @Volatile
    var hasCommittedCurrentLoad: Boolean = false

    @Volatile
    var isClearingToBlank: Boolean = false

    @Volatile
    var isEmptyContent: Boolean = false

    var lastHandledWidthPx: Int = 0
    var lastLoadedPair: Pair<String, String>? = null
    var webViewRef: SafeNoteInternalWebView? = null
    var density: Density = Density(1f)
    var onMeasuredHeight: (Dp) -> Unit = {}
    var onResetToBaseline: () -> Unit = {}
    private val pendingTasks = mutableListOf<Runnable>()

    fun syncHeightIfValid(webView: WebView, expectedGen: Long = activeLoadGen) {
        if (isClearingToBlank || isEmptyContent || !hasCommittedCurrentLoad) return
        if (generation.get() != expectedGen) return
        val measured = measureSafeNoteHeightDp(webView, density) ?: return
        onMeasuredHeight(measured)
    }

    fun scheduleDeterministicMeasure(
        webView: WebView,
        expectedGen: Long,
        includeImageSettle: Boolean
    ) {
        if (isClearingToBlank || isEmptyContent || !hasCommittedCurrentLoad) return
        if (generation.get() != expectedGen) return
        cancelPendingTasks(webView)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                webView.postVisualStateCallback(
                    expectedGen,
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            syncHeightIfValid(webView, requestId)
                        }
                    }
                )
            }
        }

        val immediateTask = Runnable { syncHeightIfValid(webView, expectedGen) }
        pendingTasks.add(immediateTask)
        webView.post(immediateTask)

        if (includeImageSettle) {
            val settleTask = Runnable { syncHeightIfValid(webView, expectedGen) }
            pendingTasks.add(settleTask)
            webView.postDelayed(settleTask, IMAGE_SETTLE_DELAY_MS)
        }
    }

    fun handleWidthChanged(webView: WebView, newWidthPx: Int) {
        if (newWidthPx <= 0) return
        if (lastHandledWidthPx == 0) {
            lastHandledWidthPx = newWidthPx
            return
        }
        if (newWidthPx == lastHandledWidthPx) return
        lastHandledWidthPx = newWidthPx

        if (isEmptyContent || !hasCommittedCurrentLoad) return

        val nextGen = generation.incrementAndGet()
        activeLoadGen = nextGen
        cancelPendingTasks(webView)
        onResetToBaseline()

        // Allow Compose one frame to commit the baseline height and new width before measuring.
        val firstMeasure = Runnable { syncHeightIfValid(webView, nextGen) }
        val settleMeasure = Runnable { syncHeightIfValid(webView, nextGen) }
        pendingTasks.add(firstMeasure)
        pendingTasks.add(settleMeasure)
        webView.postDelayed(firstMeasure, 40L)
        webView.postDelayed(settleMeasure, IMAGE_SETTLE_DELAY_MS)
    }

    fun cancelPendingTasks(webView: WebView) {
        for (task in pendingTasks) {
            webView.removeCallbacks(task)
        }
        pendingTasks.clear()
    }
}

/**
 * Hardened offline HTML viewer for Admin-only profile `NOTE` cards.
 *
 * Security & lifecycle invariants:
 * - JavaScript completely disabled (`javaScriptEnabled = false`), no JS bridge.
 * - Network loads, file/content URIs, DOM storage, and DB storage disabled.
 * - Strict CSP blocks scripts, network connections, frames, objects, and external links.
 * - `shouldOverrideUrlLoading` blocks all link navigation.
 * - `shouldInterceptRequest` blocks every non-`about:` / non-`data:` request.
 * - Deterministic, non-circular JS-free height sizing:
 *   - No `OnPreDrawListener`, no `OnGlobalLayoutListener`, and no artificial `+2dp` inflation.
 *   - Measures strictly on document commit (`onPageCommitVisible` / `onPageFinished` +
 *     `postVisualStateCallback` + one bounded `160ms` settle check for inline `data:` images)
 *     and re-measures from baseline when available width changes.
 *   - Neutralizes viewport-coupled CSS (`100%` / `100vh`) so `WebView.contentHeight` reflects
 *     intrinsic document height rather than Compose's assigned viewport height.
 */
@Composable
fun SafeNoteHtmlWebView(
    profileKey: String,
    htmlContent: String,
    modifier: Modifier = Modifier
) {
    SafeNoteHtmlWebViewImpl(
        profileKey = profileKey,
        htmlContent = htmlContent,
        modifier = modifier,
        webViewFactory = ::SafeNoteInternalWebView
    )
}

@Composable
internal fun SafeNoteHtmlWebViewImpl(
    profileKey: String,
    htmlContent: String,
    modifier: Modifier = Modifier,
    webViewFactory: (Context) -> SafeNoteInternalWebView = ::SafeNoteInternalWebView
) {
    val density = LocalDensity.current
    val isBlankHtml = remember(htmlContent) { htmlContent.isBlank() }
    val defaultTextHex = remember {
        String.format("#%06X", 0xFFFFFF and EmeraldTextPrimary.toArgb())
    }
    val wrappedHtml = remember(htmlContent, defaultTextHex, isBlankHtml) {
        if (isBlankHtml) "" else wrapSafeNoteHtml(htmlContent, defaultTextHex)
    }

    val generationKey = remember(profileKey, wrappedHtml) { profileKey to wrappedHtml }
    var contentHeightDp by remember(generationKey) {
        mutableStateOf(if (isBlankHtml) 0.dp else BASELINE_NOTE_HEIGHT_DP.dp)
    }
    val tracker = remember { SafeNoteLoadTracker() }
    tracker.density = density
    tracker.isEmptyContent = isBlankHtml
    tracker.onMeasuredHeight = { measuredDp ->
        if (abs(contentHeightDp.value - measuredDp.value) >= 1f) {
            contentHeightDp = measuredDp
        }
    }
    tracker.onResetToBaseline = {
        val baseline = if (isBlankHtml) 0.dp else BASELINE_NOTE_HEIGHT_DP.dp
        if (abs(contentHeightDp.value - baseline.value) >= 1f) {
            contentHeightDp = baseline
        }
    }

    DisposableEffect(tracker) {
        onDispose {
            tracker.generation.incrementAndGet()
            tracker.webViewRef?.let { tracker.cancelPendingTasks(it) }
        }
    }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { intSize ->
                tracker.webViewRef?.let { wv ->
                    tracker.handleWidthChanged(wv, intSize.width)
                } ?: run {
                    if (intSize.width > 0 && tracker.lastHandledWidthPx == 0) {
                        tracker.lastHandledWidthPx = intSize.width
                    }
                }
            }
            .height(contentHeightDp),
        factory = { ctx ->
            webViewFactory(ctx).apply {
                tracker.webViewRef = this
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(AndroidColor.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER

                settings.apply {
                    javaScriptEnabled = false
                    javaScriptCanOpenWindowsAutomatically = false
                    blockNetworkLoads = true
                    blockNetworkImage = true
                    allowFileAccess = false
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                    domStorageEnabled = false
                    @Suppress("DEPRECATION")
                    databaseEnabled = false
                    loadsImagesAutomatically = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportZoom(false)
                    builtInZoomControls = false
                    displayZoomControls = false
                    useWideViewPort = true
                    loadWithOverviewMode = false
                    layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                    defaultTextEncodingName = "UTF-8"
                }

                onAvailableWidthChanged = { newWidthPx ->
                    tracker.handleWidthChanged(this, newWidthPx)
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true

                    @Deprecated("Deprecated in Java")
                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val scheme = request?.url?.scheme?.lowercase()
                        return if (isSafeNoteSchemeAllowed(scheme)) {
                            null
                        } else {
                            emptyBlockedWebResourceResponse()
                        }
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        super.onPageCommitVisible(view, url)
                        if (tracker.isClearingToBlank || tracker.isEmptyContent) return
                        tracker.hasCommittedCurrentLoad = true
                        val wv = view ?: return
                        tracker.scheduleDeterministicMeasure(
                            webView = wv,
                            expectedGen = tracker.activeLoadGen,
                            includeImageSettle = false
                        )
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (tracker.isClearingToBlank) {
                            tracker.isClearingToBlank = false
                            return
                        }
                        if (tracker.isEmptyContent) return
                        tracker.hasCommittedCurrentLoad = true
                        val wv = view ?: return
                        tracker.scheduleDeterministicMeasure(
                            webView = wv,
                            expectedGen = tracker.activeLoadGen,
                            includeImageSettle = true
                        )
                    }
                }
            }
        },
        update = { webView ->
            webView.setBackgroundColor(AndroidColor.TRANSPARENT)
            if (tracker.lastLoadedPair != generationKey) {
                val nextGen = tracker.generation.incrementAndGet()
                tracker.activeLoadGen = nextGen
                tracker.hasCommittedCurrentLoad = false
                tracker.cancelPendingTasks(webView)
                webView.stopLoading()
                webView.scrollTo(0, 0)
                tracker.lastLoadedPair = generationKey
                if (isBlankHtml) {
                    tracker.isClearingToBlank = true
                    webView.loadUrl("about:blank")
                } else {
                    tracker.isClearingToBlank = false
                    webView.loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
                }
            }
        },
        onRelease = { webView ->
            tracker.generation.incrementAndGet()
            tracker.hasCommittedCurrentLoad = false
            tracker.cancelPendingTasks(webView)
            webView.onAvailableWidthChanged = null
            tracker.lastLoadedPair = null
            tracker.lastHandledWidthPx = 0
            tracker.webViewRef = null
            runCatching {
                webView.stopLoading()
                tracker.isClearingToBlank = true
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
    )
}

@Suppress("DEPRECATION")
internal fun measureSafeNoteHeightDp(
    webView: WebView,
    density: Density
): Dp? {
    val contentCssHeight = webView.contentHeight
    if (contentCssHeight <= 0) return null
    val scale = webView.scale
    return computeSafeNoteHeightDp(
        contentHeightCssPx = contentCssHeight,
        webViewScale = scale,
        density = density
    )
}

internal fun computeSafeNoteHeightDp(
    contentHeightCssPx: Int,
    webViewScale: Float,
    density: Density
): Dp? {
    if (contentHeightCssPx <= 0) return null
    val densityFactor = density.density.takeIf { it > 0f } ?: 1f
    val effectivePageScale = if (webViewScale > 0f) {
        val rawRatio = webViewScale / densityFactor
        if (abs(rawRatio - 1f) < 0.02f) 1f else rawRatio.coerceIn(0.25f, 1.0f)
    } else {
        1f
    }
    val rawDp = contentHeightCssPx.toFloat() * effectivePageScale
    return rawDp.coerceAtLeast(BASELINE_NOTE_HEIGHT_DP).dp
}

internal fun isSafeNoteSchemeAllowed(scheme: String?): Boolean {
    return scheme == "about" || scheme == "data"
}

private fun emptyBlockedWebResourceResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    ByteArrayInputStream(ByteArray(0))
)

private fun neutralizeViewportHeightCss(cssFragment: String): String =
    cssFragment
        .replace(CSS_MIN_HEIGHT_VH_REGEX, "min-height: 0")
        .replace(CSS_HEIGHT_VH_REGEX, "height: auto")

internal fun wrapSafeNoteHtml(rawHtml: String, defaultTextHex: String = "#F3F7F5"): String {
    val strippedInput = rawHtml.trim()
        .replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), "")
        .replace(Regex("(?is)<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>"), "")

    val sanitizedInput = strippedInput
        .replace(STYLE_BLOCK_REGEX) { match ->
            "${match.groupValues[1]}${neutralizeViewportHeightCss(match.groupValues[2])}${match.groupValues[3]}"
        }
        .replace(INLINE_STYLE_ATTR_REGEX) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}${neutralizeViewportHeightCss(match.groupValues[3])}${match.groupValues[4]}"
        }

    val headSecurityAndBaseCss = """
        <meta charset="utf-8" />
        <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
        <meta http-equiv="Content-Security-Policy" content="$SAFE_NOTE_CSP" />
        <style>
          * { box-sizing: border-box; }
          html, body {
            width: 100% !important;
            max-width: 100% !important;
            margin: 0 !important;
            padding: 0;
            height: auto !important;
            min-height: 0 !important;
            max-height: none !important;
            background: transparent;
            color: $defaultTextHex;
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
            font-size: 13px;
            line-height: 1.48;
            overflow-x: hidden !important;
            overflow-wrap: break-word;
            word-wrap: break-word;
          }
          a { color: #00FF87; text-decoration: none; pointer-events: none; }
          img, video, canvas { max-width: 100% !important; height: auto; }
          svg, table, pre { max-width: 100% !important; }
          pre, code { white-space: pre-wrap; word-break: break-word; }
        </style>
    """.trimIndent()

    if (sanitizedInput.contains("<html", ignoreCase = true)) {
        val headTagRegex = Regex("(?is)<head\\b[^>]*>")
        val closeHeadRegex = Regex("(?is)</head>")
        val htmlTagRegex = Regex("(?is)<html\\b[^>]*>")
        val headMatch = headTagRegex.find(sanitizedInput)
        val htmlMatch = htmlTagRegex.find(sanitizedInput)
        return when {
            headMatch != null ->
                sanitizedInput.replaceRange(headMatch.range, "${headMatch.value}$headSecurityAndBaseCss")
            closeHeadRegex.containsMatchIn(sanitizedInput) ->
                sanitizedInput.replaceFirst(closeHeadRegex, "$headSecurityAndBaseCss</head>")
            htmlMatch != null ->
                sanitizedInput.replaceRange(htmlMatch.range, "${htmlMatch.value}<head>$headSecurityAndBaseCss</head>")
            else ->
                "<head>$headSecurityAndBaseCss</head>$sanitizedInput"
        }
    }

    return """
        <!DOCTYPE html>
        <html>
        <head>
        $headSecurityAndBaseCss
        </head>
        <body>$sanitizedInput</body>
        </html>
    """.trimIndent()
}
