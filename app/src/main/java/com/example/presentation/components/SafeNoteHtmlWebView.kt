package com.example.presentation.components

import android.graphics.Color as AndroidColor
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.ui.theme.EmeraldTextPrimary
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicLong

private const val SAFE_NOTE_CSP =
    "default-src 'none'; script-src 'none'; connect-src 'none'; object-src 'none'; " +
        "frame-src 'none'; base-uri 'none'; form-action 'none'; " +
        "style-src 'unsafe-inline'; img-src data:; font-src data:;"

private class SafeNoteLoadTracker {
    val generation = AtomicLong(0L)
    @Volatile
    var activeLoadGen: Long = 0L
    var lastLoadedPair: Pair<String, String>? = null
    var lastProfileKey: String? = null
    var webViewRef: WebView? = null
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
 * - Per-load generation counter cancels/ignores stale callbacks on rapid profile switches.
 */
@Composable
fun SafeNoteHtmlWebView(
    profileKey: String,
    htmlContent: String,
    modifier: Modifier = Modifier
) {
    val defaultTextHex = remember {
        String.format("#%06X", 0xFFFFFF and EmeraldTextPrimary.toArgb())
    }
    val wrappedHtml = remember(htmlContent, defaultTextHex) {
        wrapSafeNoteHtml(htmlContent, defaultTextHex)
    }

    var contentHeightDp by remember(profileKey, wrappedHtml) { mutableStateOf(64.dp) }
    val tracker = remember { SafeNoteLoadTracker() }
    val targetPair = remember(profileKey, wrappedHtml) { profileKey to wrappedHtml }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .height(contentHeightDp),
        factory = { ctx ->
            WebView(ctx).apply {
                tracker.webViewRef = this
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setBackgroundColor(AndroidColor.TRANSPARENT)
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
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
                    loadWithOverviewMode = true
                    useWideViewPort = false
                    defaultTextEncodingName = "UTF-8"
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

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url == "about:blank") return
                        val wv = view ?: return
                        val expectedGen = tracker.activeLoadGen
                        val measureHeight = Runnable {
                            if (tracker.generation.get() != expectedGen) return@Runnable
                            val rawHeight = wv.contentHeight
                            if (rawHeight > 0) {
                                contentHeightDp = (rawHeight.toFloat() + 12f).coerceIn(48f, 480f).dp
                            }
                        }
                        wv.post(measureHeight)
                        wv.postDelayed(measureHeight, 120L)
                    }
                }
            }
        },
        update = { webView ->
            webView.setBackgroundColor(AndroidColor.TRANSPARENT)
            if (tracker.lastLoadedPair != targetPair) {
                val nextGen = tracker.generation.incrementAndGet()
                tracker.activeLoadGen = nextGen
                webView.stopLoading()
                if (tracker.lastProfileKey != null && tracker.lastProfileKey != profileKey) {
                    webView.loadUrl("about:blank")
                }
                tracker.lastProfileKey = profileKey
                tracker.lastLoadedPair = targetPair
                webView.loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
            }
        },
        onRelease = { webView ->
            tracker.generation.incrementAndGet()
            tracker.lastLoadedPair = null
            tracker.lastProfileKey = null
            tracker.webViewRef = null
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
    )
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
        <meta name="viewport" content="width=device-width, initial-scale=1.0" />
        <meta http-equiv="Content-Security-Policy" content="$SAFE_NOTE_CSP" />
        <style>
          * { box-sizing: border-box; }
          html, body {
            margin: 0;
            padding: 4px 2px;
            background: transparent !important;
            color: $defaultTextHex;
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
            font-size: 13px;
            line-height: 1.48;
            overflow-x: hidden;
            word-wrap: break-word;
          }
          a { color: #00FF87; text-decoration: none; pointer-events: none; }
          img { max-width: 100%; height: auto; }
        </style>
    """.trimIndent()

    if (sanitizedInput.contains("<html", ignoreCase = true)) {
        return when {
            sanitizedInput.contains("<head>", ignoreCase = true) ->
                sanitizedInput.replaceFirst(Regex("(?is)<head>"), "<head>$headSecurityAndBaseCss")
            sanitizedInput.contains("</head>", ignoreCase = true) ->
                sanitizedInput.replaceFirst(Regex("(?is)</head>"), "$headSecurityAndBaseCss</head>")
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
