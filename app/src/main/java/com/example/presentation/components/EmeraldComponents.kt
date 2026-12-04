package com.example.presentation.components

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.widget.ImageView
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.domain.models.TextureScaleMode
import com.example.ui.theme.EmeraldBorder
import com.example.ui.theme.EmeraldBorderBright
import com.example.ui.theme.EmeraldBorderSubtle
import com.example.ui.theme.EmeraldGlassHighlight
import com.example.ui.theme.EmeraldGlassSurface
import com.example.ui.theme.EmeraldGlassSurfaceElevated
import com.example.ui.theme.EmeraldGlow
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.EmeraldSecondary
import com.example.ui.theme.EmeraldTextPrimary
import com.example.ui.theme.LocalAioUiStyle
import com.example.ui.theme.SpaceEmerald
import com.example.ui.theme.SpaceEmeraldDim
import com.example.ui.theme.SpaceGlassHighlight
import com.example.ui.theme.TextureOverlayLayer
import com.example.ui.theme.TextureSlot

/**
 * Premium Emerald Space Glass card container with cyber-glow borders and subtle glass highlight.
 * Adapts dynamically to global theme, custom wallpapers, dimmer, and component textures.
 */
@Composable
fun EmeraldGlassCard(
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    borderWidth: Dp = 1.dp,
    shape: Shape = RoundedCornerShape(20.dp),
    contentPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val uiStyle = LocalAioUiStyle.current
    val effectiveBorderColor = borderColor ?: uiStyle.cardBorderColor
    val borderBrush = remember(effectiveBorderColor, uiStyle.cardBorderSubtleColor) {
        if (borderColor != null) {
            Brush.verticalGradient(
                listOf(
                    borderColor.copy(alpha = (borderColor.alpha * 1.25f).coerceAtMost(1f)),
                    borderColor.copy(alpha = (borderColor.alpha * 0.35f).coerceAtLeast(0.08f))
                )
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    uiStyle.cardBorderColor,
                    uiStyle.cardBorderSubtleColor
                )
            )
        }
    }

    Surface(
        shape = shape,
        color = uiStyle.cardBackgroundColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(borderWidth, borderBrush),
        modifier = modifier
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Texture overlay for CARD slot (supports CROP, FILL, TILE and alpha)
            TextureOverlayLayer(
                texturePath = uiStyle.cardTexturePath,
                textureVersion = uiStyle.cardTextureVersion,
                textureAlpha = uiStyle.cardTextureAlpha,
                scaleMode = uiStyle.cardTextureMode,
                maxDimensionPx = TextureSlot.CARD.maxDimensionPx,
                isLightForeground = uiStyle.isLightForeground,
                modifier = Modifier.matchParentSize()
            )

            // Top edge glass specular highlight (adaptive)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                Color.Transparent,
                                if (uiStyle.isLightForeground) EmeraldGlassHighlight else Color.White.copy(alpha = 0.35f),
                                MaterialTheme.colorScheme.primary.copy(alpha = if (uiStyle.isLightForeground) 0.25f else 0.18f),
                                if (uiStyle.isLightForeground) EmeraldGlassHighlight else Color.White.copy(alpha = 0.35f),
                                Color.Transparent
                            )
                        )
                    )
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(contentPadding),
                content = content
            )
        }
    }
}

/**
 * Approximate country centroid coordinates (x: 0f..1f, y: 0f..1f) for the holographic map.
 * Used strictly for country-level approximate visual indication, never exact GPS or server locations.
 */
private val APPROXIMATE_COUNTRY_CENTROIDS = mapOf(
    "CO" to (0.285f to 0.525f), // Colombia
    "BR" to (0.355f to 0.630f), // Brazil
    "AR" to (0.315f to 0.770f), // Argentina
    "CL" to (0.288f to 0.745f), // Chile
    "PE" to (0.270f to 0.585f), // Peru
    "EC" to (0.262f to 0.530f), // Ecuador
    "MX" to (0.205f to 0.445f), // Mexico
    "US" to (0.225f to 0.370f), // United States
    "CA" to (0.235f to 0.275f), // Canada
    "ES" to (0.475f to 0.385f), // Spain
    "FR" to (0.495f to 0.345f), // France
    "DE" to (0.515f to 0.325f), // Germany
    "GB" to (0.485f to 0.310f), // United Kingdom
    "NL" to (0.505f to 0.320f), // Netherlands
    "IT" to (0.525f to 0.375f), // Italy
    "PT" to (0.465f to 0.390f), // Portugal
    "SG" to (0.785f to 0.535f), // Singapore
    "JP" to (0.865f to 0.375f), // Japan
    "AU" to (0.855f to 0.720f), // Australia
    "IN" to (0.710f to 0.465f), // India
    "KR" to (0.835f to 0.380f)  // South Korea
)

/**
 * Enhanced Holographic World Map Canvas:
 * - High-definition continental contours with coastal depth shelf
 * - Fine holographic coordinate grid with crosshair intersection marks
 * - Concentric radar rings with subtle angle rays
 * - Smooth multi-tier beacon pulse strictly when a reliable country code exists
 * - Lightweight and zero-allocation per frame
 */
@Composable
fun EmeraldHolographicWorldMap(
    countryCode: String?,
    modifier: Modifier = Modifier
) {
    val centroid = remember(countryCode) {
        countryCode?.uppercase()?.let { APPROXIMATE_COUNTRY_CENTROIDS[it] }
    }

    // Smooth continuous beacon and radar breathing animation
    val infiniteTransition = rememberInfiniteTransition(label = "mapRadarPulse")
    val pulseFactor by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.32f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "radarPulse"
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(215.dp)
    ) {
        val w = size.width
        val h = size.height

        // 1. Ambient depth halo (center soft glow)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(EmeraldGreen.copy(alpha = 0.07f), Color.Transparent),
                center = Offset(w * 0.5f, h * 0.48f),
                radius = w * 0.52f
            ),
            radius = w * 0.52f,
            center = Offset(w * 0.5f, h * 0.48f)
        )

        // 2. Subtle holographic coordinate grid
        val gridColor = EmeraldGreen.copy(alpha = 0.05f)
        val dashedGrid = PathEffect.dashPathEffect(floatArrayOf(4f, 8f), 0f)

        // Parallels (latitude)
        val latRatios = floatArrayOf(0.20f, 0.38f, 0.55f, 0.72f)
        for (lat in latRatios) {
            drawLine(
                color = gridColor,
                start = Offset(0f, h * lat),
                end = Offset(w, h * lat),
                strokeWidth = 1f,
                pathEffect = dashedGrid
            )
        }

        // Meridians (longitude)
        val lonRatios = floatArrayOf(0.12f, 0.25f, 0.38f, 0.50f, 0.62f, 0.75f, 0.88f)
        for (lon in lonRatios) {
            drawLine(
                color = gridColor,
                start = Offset(w * lon, 0f),
                end = Offset(w * lon, h),
                strokeWidth = 1f,
                pathEffect = dashedGrid
            )
        }

        // Ticks (+) at key intersections
        val tickColor = EmeraldGreen.copy(alpha = 0.14f)
        val tickSize = 3.5f
        for (lat in latRatios) {
            for (lon in lonRatios) {
                val cx = w * lon
                val cy = h * lat
                drawLine(tickColor, Offset(cx - tickSize, cy), Offset(cx + tickSize, cy), 1f)
                drawLine(tickColor, Offset(cx, cy - tickSize), Offset(cx, cy + tickSize), 1f)
            }
        }

        // 3. Concentric radar rings
        val radarCenterX = w * 0.5f
        val radarCenterY = h * 0.75f // Base focal point aligning with hero button
        val radarRingColor = EmeraldGreen.copy(alpha = 0.12f)
        val radarDashed = PathEffect.dashPathEffect(floatArrayOf(5f, 7f), 0f)

        drawCircle(
            color = radarRingColor,
            radius = h * 0.30f * pulseFactor,
            center = Offset(radarCenterX, radarCenterY),
            style = Stroke(width = 1f, pathEffect = radarDashed)
        )
        drawCircle(
            color = EmeraldGreen.copy(alpha = 0.07f),
            radius = h * 0.52f,
            center = Offset(radarCenterX, radarCenterY),
            style = Stroke(width = 1f)
        )
        drawCircle(
            color = radarRingColor,
            radius = h * 0.76f,
            center = Offset(radarCenterX, radarCenterY),
            style = Stroke(width = 1f, pathEffect = radarDashed)
        )

        // 4. Continental outlines with depth shelf
        drawDetailedContinents(w, h)

        // 5. Global cyber hub dots
        drawCyberHubs(w, h)

        // 6. Beacon indicator (STRICT: only if reliable country exists)
        if (centroid != null) {
            val pinX = w * centroid.first
            val pinY = h * centroid.second
            val pinCenter = Offset(pinX, pinY)

            // Outer soft expanding wave
            drawCircle(
                color = EmeraldGlow.copy(alpha = (0.24f * (1.35f - pulseFactor)).coerceIn(0f, 0.3f)),
                radius = 26.dp.toPx() * pulseFactor,
                center = pinCenter
            )

            // Mid glowing ring
            drawCircle(
                color = EmeraldGlow.copy(alpha = 0.55f),
                radius = 12.dp.toPx(),
                center = pinCenter,
                style = Stroke(width = 1.5.dp.toPx())
            )

            // Reticle precision crosshairs
            val crossLength = 4.dp.toPx()
            val ringRadius = 12.dp.toPx()
            val reticleColor = EmeraldGlow.copy(alpha = 0.75f)
            // Top tick
            drawLine(reticleColor, Offset(pinX, pinY - ringRadius - crossLength), Offset(pinX, pinY - ringRadius), 1.5.dp.toPx())
            // Bottom tick
            drawLine(reticleColor, Offset(pinX, pinY + ringRadius), Offset(pinX, pinY + ringRadius + crossLength), 1.5.dp.toPx())
            // Left tick
            drawLine(reticleColor, Offset(pinX - ringRadius - crossLength, pinY), Offset(pinX - ringRadius, pinY), 1.5.dp.toPx())
            // Right tick
            drawLine(reticleColor, Offset(pinX + ringRadius, pinY), Offset(pinX + ringRadius + crossLength, pinY), 1.5.dp.toPx())

            // Solid bright core dot
            drawCircle(
                color = EmeraldGlow,
                radius = 4.5.dp.toPx(),
                center = pinCenter
            )

            // Specular white center
            drawCircle(
                color = Color.White,
                radius = 1.8.dp.toPx(),
                center = pinCenter
            )
        }
    }
}

/**
 * Draws crisp, detailed continental outlines with subtle topographic shelf lines.
 */
private fun DrawScope.drawDetailedContinents(w: Float, h: Float) {
    val primaryColor = EmeraldGreen.copy(alpha = 0.44f)
    val shelfColor = EmeraldSecondary.copy(alpha = 0.12f)
    val stroke = Stroke(width = 1.35.dp.toPx())
    val shelfStroke = Stroke(width = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 5f), 0f))

    // 1. North America (Detailed coastlines + Gulf + Yucatan + Alaska)
    val northAmerica = Path().apply {
        moveTo(w * 0.07f, h * 0.16f) // Alaska North
        lineTo(w * 0.14f, h * 0.13f) // Beaufort Sea
        lineTo(w * 0.22f, h * 0.11f) // Canadian Archipelago
        lineTo(w * 0.32f, h * 0.16f) // Baffin / Hudson
        lineTo(w * 0.30f, h * 0.24f) // Labrador
        lineTo(w * 0.29f, h * 0.29f) // Nova Scotia
        lineTo(w * 0.27f, h * 0.35f) // East Coast US
        lineTo(w * 0.26f, h * 0.43f) // Florida
        lineTo(w * 0.23f, h * 0.43f) // Gulf Coast
        lineTo(w * 0.22f, h * 0.47f) // Yucatan
        lineTo(w * 0.19f, h * 0.50f) // Central America
        lineTo(w * 0.17f, h * 0.45f) // Mexico Pacific
        lineTo(w * 0.14f, h * 0.40f) // Baja Peninsula
        lineTo(w * 0.12f, h * 0.31f) // California
        lineTo(w * 0.11f, h * 0.24f) // Pacific NW / Vancouver
        lineTo(w * 0.07f, h * 0.22f) // Aleutian root
        close()
    }
    drawPath(northAmerica, color = shelfColor, style = shelfStroke)
    drawPath(northAmerica, color = primaryColor, style = stroke)

    // 2. South America (Colombia / Venezuela + Brazil Bulge + Patagonia)
    val southAmerica = Path().apply {
        moveTo(w * 0.26f, h * 0.49f) // Colombia North
        lineTo(w * 0.29f, h * 0.50f) // Venezuela
        lineTo(w * 0.34f, h * 0.53f) // Guyana
        lineTo(w * 0.39f, h * 0.59f) // Brazil Northeast
        lineTo(w * 0.37f, h * 0.68f) // Rio / Santos
        lineTo(w * 0.33f, h * 0.77f) // Rio de la Plata
        lineTo(w * 0.31f, h * 0.85f) // Patagonia
        lineTo(w * 0.29f, h * 0.88f) // Tierra del Fuego
        lineTo(w * 0.28f, h * 0.81f) // Chile South
        lineTo(w * 0.26f, h * 0.66f) // Peru Coast
        lineTo(w * 0.25f, h * 0.54f) // Ecuador
        close()
    }
    drawPath(southAmerica, color = shelfColor, style = shelfStroke)
    drawPath(southAmerica, color = primaryColor, style = stroke)

    // 3. Europe (British Isles + Scandinavia + Iberia + Italy)
    val europe = Path().apply {
        moveTo(w * 0.45f, h * 0.29f) // UK West
        lineTo(w * 0.48f, h * 0.26f) // North Sea
        lineTo(w * 0.52f, h * 0.17f) // Norway
        lineTo(w * 0.55f, h * 0.22f) // Baltic
        lineTo(w * 0.55f, h * 0.31f) // Central Europe
        lineTo(w * 0.53f, h * 0.38f) // Italy Boot
        lineTo(w * 0.49f, h * 0.39f) // Mediterranean
        lineTo(w * 0.46f, h * 0.40f) // Spain / Portugal
        lineTo(w * 0.45f, h * 0.33f) // France West
        close()
    }
    drawPath(europe, color = shelfColor, style = shelfStroke)
    drawPath(europe, color = primaryColor, style = stroke)

    // 4. Africa (Mediterranean + Horn + South Africa + Gulf of Guinea)
    val africa = Path().apply {
        moveTo(w * 0.46f, h * 0.42f) // Morocco
        lineTo(w * 0.56f, h * 0.42f) // Egypt
        lineTo(w * 0.62f, h * 0.51f) // Horn of Africa
        lineTo(w * 0.60f, h * 0.64f) // East Coast
        lineTo(w * 0.55f, h * 0.77f) // Cape of Good Hope
        lineTo(w * 0.49f, h * 0.66f) // Namibia
        lineTo(w * 0.48f, h * 0.54f) // Gulf of Guinea
        lineTo(w * 0.43f, h * 0.49f) // West Africa
        close()
    }
    drawPath(africa, color = shelfColor, style = shelfStroke)
    drawPath(africa, color = primaryColor, style = stroke)

    // 5. Asia & Middle East (Urals + Siberia + Japan + India + Arabia)
    val asia = Path().apply {
        moveTo(w * 0.58f, h * 0.26f) // Urals
        lineTo(w * 0.74f, h * 0.17f) // Siberia
        lineTo(w * 0.88f, h * 0.23f) // Kamchatka
        lineTo(w * 0.87f, h * 0.34f) // Sea of Okhotsk
        lineTo(w * 0.86f, h * 0.38f) // Japan
        lineTo(w * 0.82f, h * 0.38f) // Korea
        lineTo(w * 0.79f, h * 0.44f) // China Coast
        lineTo(w * 0.78f, h * 0.56f) // SE Asia
        lineTo(w * 0.70f, h * 0.52f) // India
        lineTo(w * 0.63f, h * 0.47f) // Arabia
        lineTo(w * 0.61f, h * 0.36f) // Caspian
        close()
    }
    drawPath(asia, color = shelfColor, style = shelfStroke)
    drawPath(asia, color = primaryColor, style = stroke)

    // 6. Australia & Oceania
    val oceania = Path().apply {
        moveTo(w * 0.82f, h * 0.65f) // Darwin / North
        lineTo(w * 0.89f, h * 0.70f) // Queensland / Sydney
        lineTo(w * 0.87f, h * 0.79f) // Melbourne
        lineTo(w * 0.81f, h * 0.77f) // Perth / South
        lineTo(w * 0.80f, h * 0.70f) // West Coast
        close()
    }
    drawPath(oceania, color = shelfColor, style = shelfStroke)
    drawPath(oceania, color = primaryColor, style = stroke)
}

/**
 * Subtle cyber dots indicating primary international interconnection hubs.
 */
private fun DrawScope.drawCyberHubs(w: Float, h: Float) {
    val hubColor = EmeraldGreen.copy(alpha = 0.45f)
    val hubDotRadius = 1.6.dp.toPx()

    val hubs = listOf(
        Offset(w * 0.26f, h * 0.35f), // New York
        Offset(w * 0.47f, h * 0.29f), // London
        Offset(w * 0.51f, h * 0.31f), // Frankfurt
        Offset(w * 0.86f, h * 0.37f), // Tokyo
        Offset(w * 0.78f, h * 0.54f), // Singapore
        Offset(w * 0.36f, h * 0.68f), // Sao Paulo
        Offset(w * 0.87f, h * 0.74f)  // Sydney
    )

    for (hub in hubs) {
        drawCircle(color = hubColor, radius = hubDotRadius, center = hub)
    }
}

/**
 * Animated Running Rabbit component:
 * - Plays a validated custom user GIF if configured, or falls back to `aio_rabbit_running.gif`
 * - Preserves authentic transparent alpha, glowing green eyes, and neon emerald speed trails
 * - No color filter/tint applied to preserve original illumination and detail
 * - Stops and releases previous drawables cleanly on update and view release
 */
@Composable
fun AnimatedRabbit(
    modifier: Modifier = Modifier,
    customGifPath: String? = LocalAioUiStyle.current.customRabbitGifPath,
    customGifVersion: Long = LocalAioUiStyle.current.customRabbitGifVersion
) {
    AndroidView(
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                bindRabbitDrawable(this, customGifPath, customGifVersion)
            }
        },
        update = { imageView ->
            bindRabbitDrawable(imageView, customGifPath, customGifVersion)
        },
        onRelease = { imageView ->
            stopAndClearRabbitDrawable(imageView)
            imageView.tag = null
        },
        modifier = modifier
    )
}

private fun stopAndClearRabbitDrawable(imageView: ImageView) {
    val d = imageView.drawable
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && d is AnimatedImageDrawable) {
        runCatching { d.stop() }
    } else if (d is AnimationDrawable) {
        runCatching { d.stop() }
    } else if (d is Animatable) {
        runCatching { d.stop() }
    }
    imageView.setImageDrawable(null)
    imageView.setLayerType(ImageView.LAYER_TYPE_NONE, null)
}

private fun startRabbitDrawableIfNeeded(drawable: Drawable?) {
    if (drawable == null) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && drawable is AnimatedImageDrawable) {
        if (!drawable.isRunning) drawable.start()
    } else if (drawable is AnimationDrawable) {
        if (!drawable.isRunning) drawable.start()
    } else if (drawable is Animatable) {
        if (!drawable.isRunning) drawable.start()
    }
}

private fun hasValidGifHeaderQuick(file: File): Boolean {
    if (!file.exists() || !file.isFile || file.length() < 14L || file.length() > 5L * 1024L * 1024L) {
        return false
    }
    return runCatching {
        val header = ByteArray(6)
        FileInputStream(file).use { fis ->
            val read = fis.read(header)
            if (read < 6) return@runCatching false
            val sig = String(header, Charsets.US_ASCII)
            sig == "GIF87a" || sig == "GIF89a"
        }
    }.getOrDefault(false)
}

@Suppress("DEPRECATION")
private fun bindRabbitDrawable(
    imageView: ImageView,
    customGifPath: String?,
    customGifVersion: Long
) {
    val token = "${customGifPath.orEmpty()}|$customGifVersion"
    if (imageView.tag == token && imageView.drawable != null) {
        startRabbitDrawableIfNeeded(imageView.drawable)
        return
    }

    stopAndClearRabbitDrawable(imageView)
    imageView.tag = token

    val ctx = imageView.context
    var loadedCustom = false

    val customFile = customGifPath?.takeIf { it.isNotBlank() }?.let(::File)
    if (customFile != null && hasValidGifHeaderQuick(customFile)) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            loadedCustom = runCatching {
                val source = ImageDecoder.createSource(customFile)
                val decoded = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val maxSide = max(info.size.width, info.size.height)
                    if (maxSide > 256) {
                        val scale = 256f / maxSide.toFloat()
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
                imageView.setImageDrawable(decoded)
                if (decoded is AnimatedImageDrawable) {
                    decoded.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    decoded.start()
                }
                true
            }.getOrDefault(false)
        } else {
            loadedCustom = runCatching {
                val movie = BufferedInputStream(FileInputStream(customFile)).use { Movie.decodeStream(it) }
                if (movie != null && movie.width() > 0 && movie.height() > 0) {
                    val movieDrawable = MovieGifDrawable(movie)
                    imageView.setLayerType(ImageView.LAYER_TYPE_SOFTWARE, null)
                    imageView.setImageDrawable(movieDrawable)
                    movieDrawable.start()
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
        }
    }

    if (loadedCustom) return

    imageView.setLayerType(ImageView.LAYER_TYPE_NONE, null)
    var startedDefault = false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        try {
            val source = ImageDecoder.createSource(ctx.resources, R.drawable.aio_rabbit_running)
            val drawable = ImageDecoder.decodeDrawable(source)
            imageView.setImageDrawable(drawable)
            if (drawable is AnimatedImageDrawable) {
                drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                drawable.start()
                startedDefault = true
            }
        } catch (_: Throwable) {
            startedDefault = false
        }
    }

    if (!startedDefault) {
        try {
            imageView.setImageResource(R.drawable.anim_rabbit_running)
            val animDrawable = imageView.drawable as? AnimationDrawable
            animDrawable?.start()
        } catch (_: Throwable) {
            imageView.setImageResource(R.drawable.ic_speed_rabbit)
        }
    }
}

@Suppress("DEPRECATION")
private class MovieGifDrawable(
    private val movie: Movie
) : Drawable(), Animatable {
    private var running = false
    private var startTimeMs = 0L
    private val ticker = Runnable {
        if (running) {
            invalidateSelf()
            scheduleNextFrame()
        }
    }

    override fun start() {
        if (running) return
        running = true
        startTimeMs = SystemClock.uptimeMillis()
        invalidateSelf()
        scheduleNextFrame()
    }

    override fun stop() {
        running = false
        unscheduleSelf(ticker)
    }

    override fun isRunning(): Boolean = running

    private fun scheduleNextFrame() {
        unscheduleSelf(ticker)
        scheduleSelf(ticker, SystemClock.uptimeMillis() + 33L)
    }

    override fun draw(canvas: Canvas) {
        val mw = movie.width().coerceAtLeast(1)
        val mh = movie.height().coerceAtLeast(1)
        val b = bounds
        val bw = b.width().coerceAtLeast(1)
        val bh = b.height().coerceAtLeast(1)

        val duration = movie.duration().let { if (it <= 0) 1000 else it }
        val relTime = if (running) {
            ((SystemClock.uptimeMillis() - startTimeMs) % duration).toInt()
        } else {
            0
        }
        movie.setTime(relTime)

        val scale = minOf(bw.toFloat() / mw.toFloat(), bh.toFloat() / mh.toFloat())
        val dx = b.left + (bw - mw * scale) / 2f
        val dy = b.top + (bh - mh * scale) / 2f

        val save = canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        movie.draw(canvas, 0f, 0f)
        canvas.restoreToCount(save)
    }

    override fun getIntrinsicWidth(): Int = movie.width().coerceAtLeast(1)
    override fun getIntrinsicHeight(): Int = movie.height().coerceAtLeast(1)
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit // Never apply ColorFilter to AnimatedRabbit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Speed rabbit hero button:
 * - Seamless animated neon running rabbit from `aio_rabbit_running.gif`
 * - Preserved transparent background, proportions, and lighting without ColorFilter
 * - TextureOverlayLayer support for HERO_BUTTON texture slot
 * - Governed dynamically by primaryAccent when disconnected and semantic green when connected
 * - Forward chevron and breathing pulse bloom
 */
@Composable
fun EmeraldPillHeroButton(
    label: String,
    isConnected: Boolean,
    isTransitioning: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiStyle = LocalAioUiStyle.current
    val primaryAccent = MaterialTheme.colorScheme.primary
    val semanticGreen = if (uiStyle.isLightForeground) SpaceEmerald else SpaceEmeraldDim
    val heroColor = if (isConnected) semanticGreen else primaryAccent

    val haloPulse = if (isConnected || isTransitioning) {
        val transition = rememberInfiniteTransition(label = "heroPillPulse")
        transition.animateFloat(
            initialValue = 0.98f,
            targetValue = 1.05f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pillScale"
        )
    } else {
        null
    }

    val pillBorderBrush = remember(isConnected, primaryAccent, semanticGreen, uiStyle.cardBorderColor) {
        Brush.horizontalGradient(
            colors = if (isConnected) {
                listOf(
                    semanticGreen,
                    semanticGreen.copy(alpha = 0.70f),
                    semanticGreen.copy(alpha = 0.40f)
                )
            } else {
                listOf(
                    primaryAccent,
                    primaryAccent.copy(alpha = 0.65f),
                    uiStyle.cardBorderColor
                )
            }
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        // Outer halo bloom (graphicsLayer to avoid recomposition)
        Box(
            modifier = Modifier
                .width(310.dp)
                .height(68.dp)
                .graphicsLayer {
                    val s = haloPulse?.value ?: 1f
                    scaleX = s
                    scaleY = s
                }
                .clip(RoundedCornerShape(50))
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            heroColor.copy(alpha = if (isConnected) (if (uiStyle.isLightForeground) 0.22f else 0.16f) else 0.14f),
                            Color.Transparent
                        )
                    )
                )
        )

        // Pill button surface
        Surface(
            shape = RoundedCornerShape(50),
            color = uiStyle.cardElevatedColor,
            border = BorderStroke(1.5.dp, pillBorderBrush),
            modifier = Modifier
                .width(290.dp)
                .height(58.dp)
                .clip(RoundedCornerShape(50))
                .clickable(onClick = onClick)
                .testTag("dashboard_connect_button")
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Texture overlay for HERO_BUTTON slot
                TextureOverlayLayer(
                    texturePath = uiStyle.heroButtonTexturePath,
                    textureVersion = uiStyle.heroButtonTextureVersion,
                    textureAlpha = uiStyle.heroButtonTextureAlpha,
                    scaleMode = TextureScaleMode.CROP,
                    maxDimensionPx = TextureSlot.HERO_BUTTON.maxDimensionPx,
                    isLightForeground = uiStyle.isLightForeground,
                    modifier = Modifier
                        .matchParentSize()
                        .clip(RoundedCornerShape(50))
                )

                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Left: Running Rabbit Animated GIF
                    // Preserved 100% untouched without ColorFilter or tint.
                    // When in light foreground (!isLightForeground), an unobtrusive dark translucent micro-capsule
                    // provides high contrast background so the neon emerald rabbit stays luminous and crisp.
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .then(
                                if (!uiStyle.isLightForeground) {
                                    Modifier
                                        .background(Color(0xCC08121A))
                                        .padding(horizontal = 3.dp, vertical = 2.dp)
                                } else {
                                    Modifier
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedRabbit(
                            modifier = Modifier
                                .size(width = 46.dp, height = 36.dp)
                                .testTag("dashboard_rabbit_anim")
                        )
                    }

                    // Vertical glass divider
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(26.dp)
                            .background(
                                if (isConnected) semanticGreen.copy(alpha = 0.40f) else uiStyle.cardBorderColor
                            )
                    )

                    // Center/Right: Action text + Chevron governed by primary / semanticGreen
                    val actionColor = if (isConnected) semanticGreen else primaryAccent
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp
                            ),
                            color = actionColor
                        )

                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = actionColor,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Square glass action button for console, menu or utility actions.
 * Consumes cardElevatedColor, cardBorderColor and TextureOverlayLayer(ACTION_BUTTON).
 */
@Composable
fun EmeraldSquareIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    testTag: String? = null,
    content: @Composable () -> Unit
) {
    val uiStyle = LocalAioUiStyle.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = uiStyle.cardElevatedColor,
        border = BorderStroke(1.dp, uiStyle.cardBorderColor),
        modifier = modifier
            .sizeIn(minWidth = 46.dp, minHeight = 46.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
    ) {
        Box(
            modifier = Modifier.size(46.dp),
            contentAlignment = Alignment.Center
        ) {
            TextureOverlayLayer(
                texturePath = uiStyle.actionButtonTexturePath,
                textureVersion = uiStyle.actionButtonTextureVersion,
                textureAlpha = uiStyle.actionButtonTextureAlpha,
                scaleMode = TextureScaleMode.CROP,
                maxDimensionPx = TextureSlot.ACTION_BUTTON.maxDimensionPx,
                isLightForeground = uiStyle.isLightForeground,
                modifier = Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(14.dp))
            )
            content()
        }
    }
}
