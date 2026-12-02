package com.example.presentation.components

import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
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

internal open class SafeNoteInternalWebView(context: Context) : WebView(context) {
    internal var onAvailableWidthChanged: (() -> Unit)? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != oldw) {
            onAvailableWidthChanged?.invoke()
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
    var lastMeasuredWidthPx: Int = 0
    var lastLoadedPair: Pair<String, String>? = null
    var webViewRef: SafeNoteInternalWebView? = null
    var density: Density = Density(1f)
    var onMeasuredHeight: (Dp) -> Unit = {}
    var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private val pendingTasks = mutableListOf<Runnable>()

    fun syncHeightIfValid(webView: WebView, expectedGen: Long = activeLoadGen) {
        if (isClearingToBlank || !hasCommittedCurrentLoad || generation.get() != expectedGen) return
        val measured = measureSafeNoteHeightDp(webView, density) ?: return
        onMeasuredHeight(measured)
    }

    fun scheduleHeightSyncPasses(webView: WebView, expectedGen: Long) {
        if (isClearingToBlank || !hasCommittedCurrentLoad || generation.get() != expectedGen) return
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

        val delaysMs = longArrayOf(0L, 60L, 180L, 420L, 900L)
        for (delay in delaysMs) {
            val task = Runnable {
                syncHeightIfValid(webView, expectedGen)
            }
            pendingTasks.add(task)
            if (delay == 0L) {
                webView.post(task)
            } else {
                webView.postDelayed(task, delay)
            }
        }
    }

    fun cancelPendingTasks(webView: WebView) {
        for (task in pendingTasks) {
            webView.removeCallbacks(task)
        }
        pendingTasks.clear()
    }

    fun detachListeners(webView: WebView) {
        cancelPendingTasks(webView)
        val vto = webView.viewTreeObserver
        if (vto.isAlive) {
            preDrawListener?.let { vto.removeOnPreDrawListener(it) }
            globalLayoutListener?.let { vto.removeOnGlobalLayoutListener(it) }
        }
        preDrawListener = null
        globalLayoutListener = null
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
 * - Universal responsive width (`useWideViewPort = true`, `loadWithOverviewMode = false`,
 *   `width=device-width`) + uncapped dynamic JS-free height sizing via
 *   `WebView.contentHeight * WebView.scale / density`, `postVisualStateCallback`,
 *   `ViewTreeObserver`, and `onSizeChanged` width-change re-measurement.
 * - Per-load generation counter cancels/ignores stale callbacks on rapid profile switches.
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
    val defaultTextHex = remember {
        String.format("#%06X", 0xFFFFFF and EmeraldTextPrimary.toArgb())
    }
    val wrappedHtml = remember(htmlContent, defaultTextHex) {
        wrapSafeNoteHtml(htmlContent, defaultTextHex)
    }

    val generationKey = remember(profileKey, wrappedHtml) { profileKey to wrappedHtml }
    var contentHeightDp by remember(generationKey) { mutableStateOf(48.dp) }
    val tracker = remember { SafeNoteLoadTracker() }
    tracker.density = density
    tracker.onMeasuredHeight = { measuredDp ->
        if (abs(contentHeightDp.value - measuredDp.value) >= 1f) {
            contentHeightDp = measuredDp
        }
    }

    DisposableEffect(tracker) {
        onDispose {
            tracker.generation.incrementAndGet()
            tracker.webViewRef?.let { tracker.detachListeners(it) }
        }
    }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { intSize ->
                if (intSize.width > 0 && intSize.width != tracker.lastMeasuredWidthPx) {
                    val hadPreviousWidth = tracker.lastMeasuredWidthPx > 0
                    tracker.lastMeasuredWidthPx = intSize.width
                    if (hadPreviousWidth) {
                        tracker.webViewRef?.let { wv ->
                            tracker.scheduleHeightSyncPasses(wv, tracker.activeLoadGen)
                        }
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

                onAvailableWidthChanged = {
                    tracker.scheduleHeightSyncPasses(this, tracker.activeLoadGen)
                }

                val preDraw = ViewTreeObserver.OnPreDrawListener {
                    tracker.syncHeightIfValid(this)
                    true
                }
                val globalLayout = ViewTreeObserver.OnGlobalLayoutListener {
                    tracker.syncHeightIfValid(this)
                }
                tracker.preDrawListener = preDraw
                tracker.globalLayoutListener = globalLayout
                viewTreeObserver.addOnPreDrawListener(preDraw)
                viewTreeObserver.addOnGlobalLayoutListener(globalLayout)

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
                        if (tracker.isClearingToBlank) return
                        tracker.hasCommittedCurrentLoad = true
                        val wv = view ?: return
                        tracker.scheduleHeightSyncPasses(wv, tracker.activeLoadGen)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (tracker.isClearingToBlank) {
                            tracker.isClearingToBlank = false
                            return
                        }
                        tracker.hasCommittedCurrentLoad = true
                        val wv = view ?: return
                        tracker.scheduleHeightSyncPasses(wv, tracker.activeLoadGen)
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
                tracker.isClearingToBlank = false
                tracker.cancelPendingTasks(webView)
                webView.stopLoading()
                webView.scrollTo(0, 0)
                tracker.lastLoadedPair = generationKey
                webView.loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
            }
        },
        onRelease = { webView ->
            tracker.generation.incrementAndGet()
            tracker.hasCommittedCurrentLoad = false
            tracker.detachListeners(webView)
            webView.onAvailableWidthChanged = null
            tracker.lastLoadedPair = null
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
    val rawDp = if (webViewScale > 0f) {
        val physicalPx = contentHeightCssPx.toFloat() * webViewScale
        with(density) { physicalPx.toDp() }.value
    } else {
        contentHeightCssPx.toFloat()
    }
    return (rawDp + 2f).coerceAtLeast(24f).dp
}

internal fun isSafeNoteSchemeAllowed(scheme: String?): Boolean {
    return scheme == "about" || scheme == "data"
}

private fun emptyBlockedWebResourceResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    ByteArrayInputStream(ByteArray(0))
)

internal fun wrapSafeNoteHtml(rawHtml: String, defaultTextHex: String = "#F3F7F5"): String {
    val sanitizedInput = rawHtml.trim()
        .replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), "")
        .replace(Regex("(?is)<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>"), "")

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
