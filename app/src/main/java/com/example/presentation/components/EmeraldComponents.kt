package com.example.presentation.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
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
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.domain.models.TunnelProfile
import com.example.ui.theme.EmeraldBgDeep
import com.example.ui.theme.EmeraldBorder
import com.example.ui.theme.EmeraldBorderBright
import com.example.ui.theme.EmeraldBorderSubtle
import com.example.ui.theme.EmeraldGlassHighlight
import com.example.ui.theme.EmeraldGlassSurface
import com.example.ui.theme.EmeraldGlassSurfaceElevated
import com.example.ui.theme.EmeraldGlow
import com.example.ui.theme.EmeraldGreen
import com.example.ui.theme.EmeraldMutedText
import com.example.ui.theme.EmeraldSecondary
import com.example.ui.theme.EmeraldTextPrimary

/**
 * Premium Emerald Space Glass card container with cyber-glow borders and subtle glass highlight.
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
    val effectiveBorderColor = borderColor ?: EmeraldBorder
    val borderBrush = remember(effectiveBorderColor) {
        Brush.verticalGradient(
            listOf(
                effectiveBorderColor.copy(alpha = (effectiveBorderColor.alpha * 1.25f).coerceAtMost(1f)),
                effectiveBorderColor.copy(alpha = (effectiveBorderColor.alpha * 0.45f).coerceAtLeast(0.1f))
            )
        )
    }

    Surface(
        shape = shape,
        color = EmeraldGlassSurface,
        border = BorderStroke(borderWidth, borderBrush),
        modifier = modifier
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Subtle top edge glass specular highlight
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                Color.Transparent,
                                EmeraldGlassHighlight,
                                EmeraldGlow.copy(alpha = 0.25f),
                                EmeraldGlassHighlight,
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
 * Holographic world map Canvas with continental vectors, concentric radar rings,
 * and a country-level centroid pin when a reliable country code is available.
 */
@Composable
fun EmeraldHolographicWorldMap(
    countryCode: String?,
    modifier: Modifier = Modifier
) {
    val centroid = remember(countryCode) {
        countryCode?.uppercase()?.let { APPROXIMATE_COUNTRY_CENTROIDS[it] }
    }

    // Gentle radar pulse animation
    val infiniteTransition = rememberInfiniteTransition(label = "mapRadarPulse")
    val pulseRadiusFactor by infiniteTransition.animateFloat(
        initialValue = 0.8f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "radarPulse"
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(210.dp)
    ) {
        val w = size.width
        val h = size.height

        // 1. Cyber Radar & Grid system
        val centerX = w * 0.5f
        val centerY = h * 0.52f
        val radarColor = EmeraldGreen.copy(alpha = 0.08f)
        val radarRingColor = EmeraldGreen.copy(alpha = 0.14f)
        val dashedEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 8f), 0f)

        // Concentric radar circles
        drawCircle(
            color = radarRingColor,
            radius = h * 0.32f * pulseRadiusFactor,
            center = Offset(centerX, centerY),
            style = Stroke(width = 1f, pathEffect = dashedEffect)
        )
        drawCircle(
            color = radarColor,
            radius = h * 0.55f,
            center = Offset(centerX, centerY),
            style = Stroke(width = 1f)
        )
        drawCircle(
            color = radarRingColor,
            radius = h * 0.80f,
            center = Offset(centerX, centerY),
            style = Stroke(width = 1f, pathEffect = dashedEffect)
        )

        // Subtle latitude lines
        drawLine(
            color = radarColor,
            start = Offset(0f, h * 0.35f),
            end = Offset(w, h * 0.35f),
            strokeWidth = 1f
        )
        drawLine(
            color = radarColor,
            start = Offset(0f, h * 0.52f),
            end = Offset(w, h * 0.52f),
            strokeWidth = 1f
        )
        drawLine(
            color = radarColor,
            start = Offset(0f, h * 0.70f),
            end = Offset(w, h * 0.70f),
            strokeWidth = 1f
        )

        // 2. Continental outlines
        drawContinentPaths(w, h)

        // 3. Country-level approximate centroid indicator (STRICT: only if reliable country exists)
        if (centroid != null) {
            val pinX = w * centroid.first
            val pinY = h * centroid.second
            val pinCenter = Offset(pinX, pinY)

            // Outer expanding glow halo
            drawCircle(
                color = EmeraldGlow.copy(alpha = 0.16f * (2f - pulseRadiusFactor)),
                radius = 24.dp.toPx() * pulseRadiusFactor,
                center = pinCenter
            )
            // Mid glow ring
            drawCircle(
                color = EmeraldGlow.copy(alpha = 0.40f),
                radius = 12.dp.toPx(),
                center = pinCenter,
                style = Stroke(width = 1.5.dp.toPx())
            )
            // Solid bright core dot
            drawCircle(
                color = EmeraldGlow,
                radius = 4.5.dp.toPx(),
                center = pinCenter
            )
            // White highlight center
            drawCircle(
                color = Color.White,
                radius = 1.8.dp.toPx(),
                center = pinCenter
            )
        }
    }
}

/**
 * Draws lightweight vector paths representing the 6 world continents in cyber-emerald stroke.
 */
private fun DrawScope.drawContinentPaths(w: Float, h: Float) {
    val continentColor = EmeraldGreen.copy(alpha = 0.38f)
    val stroke = Stroke(width = 1.25.dp.toPx())

    // North America
    val northAmerica = Path().apply {
        moveTo(w * 0.08f, h * 0.18f)
        lineTo(w * 0.14f, h * 0.14f)
        lineTo(w * 0.22f, h * 0.12f)
        lineTo(w * 0.32f, h * 0.18f) // Hudson / Greenland
        lineTo(w * 0.29f, h * 0.27f) // Quebec
        lineTo(w * 0.27f, h * 0.34f) // East US
        lineTo(w * 0.26f, h * 0.43f) // Florida
        lineTo(w * 0.22f, h * 0.43f) // Gulf
        lineTo(w * 0.19f, h * 0.49f) // Mexico / Central America
        lineTo(w * 0.15f, h * 0.40f) // Baja
        lineTo(w * 0.13f, h * 0.30f) // West US
        lineTo(w * 0.08f, h * 0.24f) // Alaska
        close()
    }
    drawPath(northAmerica, color = continentColor, style = stroke)

    // South America
    val southAmerica = Path().apply {
        moveTo(w * 0.26f, h * 0.50f) // Colombia / Venezuela
        lineTo(w * 0.32f, h * 0.52f) // Guyana
        lineTo(w * 0.38f, h * 0.60f) // Brazil NE
        lineTo(w * 0.36f, h * 0.69f) // Rio / SP
        lineTo(w * 0.32f, h * 0.77f) // Argentina
        lineTo(w * 0.30f, h * 0.86f) // Tierra del Fuego
        lineTo(w * 0.28f, h * 0.81f) // Chile S
        lineTo(w * 0.26f, h * 0.65f) // Peru
        lineTo(w * 0.25f, h * 0.54f) // Ecuador
        close()
    }
    drawPath(southAmerica, color = continentColor, style = stroke)

    // Europe
    val europe = Path().apply {
        moveTo(w * 0.46f, h * 0.28f) // UK
        lineTo(w * 0.48f, h * 0.26f)
        lineTo(w * 0.53f, h * 0.18f) // Scandinavia
        lineTo(w * 0.56f, h * 0.24f)
        lineTo(w * 0.55f, h * 0.32f) // Central Europe
        lineTo(w * 0.52f, h * 0.38f) // Italy
        lineTo(w * 0.46f, h * 0.39f) // Spain
        lineTo(w * 0.45f, h * 0.33f) // France
        close()
    }
    drawPath(europe, color = continentColor, style = stroke)

    // Africa
    val africa = Path().apply {
        moveTo(w * 0.46f, h * 0.42f) // Morocco
        lineTo(w * 0.57f, h * 0.42f) // Egypt
        lineTo(w * 0.62f, h * 0.52f) // Horn of Africa
        lineTo(w * 0.59f, h * 0.66f) // East Coast
        lineTo(w * 0.54f, h * 0.78f) // South Africa
        lineTo(w * 0.48f, h * 0.64f) // West Coast
        lineTo(w * 0.48f, h * 0.54f) // Gulf of Guinea
        lineTo(w * 0.43f, h * 0.50f) // Senegal
        close()
    }
    drawPath(africa, color = continentColor, style = stroke)

    // Asia & Middle East
    val asia = Path().apply {
        moveTo(w * 0.58f, h * 0.26f) // Urals
        lineTo(w * 0.75f, h * 0.18f) // Siberia
        lineTo(w * 0.88f, h * 0.24f) // Kamchatka
        lineTo(w * 0.86f, h * 0.36f) // Japan
        lineTo(w * 0.82f, h * 0.37f) // Korea
        lineTo(w * 0.79f, h * 0.44f) // China Coast
        lineTo(w * 0.77f, h * 0.56f) // SE Asia
        lineTo(w * 0.70f, h * 0.51f) // India
        lineTo(w * 0.62f, h * 0.47f) // Arabia
        lineTo(w * 0.61f, h * 0.36f) // Central Asia
        close()
    }
    drawPath(asia, color = continentColor, style = stroke)

    // Australia & Oceania
    val oceania = Path().apply {
        moveTo(w * 0.82f, h * 0.66f)
        lineTo(w * 0.88f, h * 0.71f)
        lineTo(w * 0.87f, h * 0.79f)
        lineTo(w * 0.81f, h * 0.77f)
        lineTo(w * 0.80f, h * 0.71f)
        close()
    }
    drawPath(oceania, color = continentColor, style = stroke)
}

/**
 * Speed rabbit hero button matching the reference design:
 * Horizontal glowing glass pill with speed lines, tinted rabbit silhouette,
 * vertical divider, dynamic action label, and trailing forward chevron.
 */
@Composable
fun EmeraldPillHeroButton(
    label: String,
    isConnected: Boolean,
    isTransitioning: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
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

    val pillBorderBrush = remember(isConnected) {
        Brush.horizontalGradient(
            colors = if (isConnected) {
                listOf(EmeraldGlow, EmeraldGreen, EmeraldSecondary)
            } else {
                listOf(EmeraldBorderBright, EmeraldGreen, EmeraldBorder)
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
                            (if (isConnected) EmeraldGlow else EmeraldGreen).copy(alpha = 0.22f),
                            Color.Transparent
                        )
                    )
                )
        )

        // Pill button surface
        Surface(
            shape = RoundedCornerShape(50),
            color = EmeraldGlassSurfaceElevated,
            border = BorderStroke(1.5.dp, pillBorderBrush),
            modifier = Modifier
                .width(290.dp)
                .height(58.dp)
                .clip(RoundedCornerShape(50))
                .clickable(onClick = onClick)
                .testTag("dashboard_connect_button")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Left: Speed lines + Speed Rabbit
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // 3 horizontal speed lines streaming behind the rabbit
                    Column(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        horizontalAlignment = Alignment.End
                    ) {
                        Box(
                            modifier = Modifier
                                .width(18.dp)
                                .height(2.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color.Transparent, EmeraldGlow.copy(alpha = 0.75f))
                                    )
                                )
                        )
                        Box(
                            modifier = Modifier
                                .width(26.dp)
                                .height(2.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color.Transparent, EmeraldGlow)
                                    )
                                )
                        )
                        Box(
                            modifier = Modifier
                                .width(14.dp)
                                .height(2.dp)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color.Transparent, EmeraldGlow.copy(alpha = 0.6f))
                                    )
                                )
                        )
                    }

                    // Rabbit silhouette tinted in glowing emerald
                    Image(
                        painter = painterResource(id = R.drawable.ic_speed_rabbit),
                        contentDescription = "Speed Rabbit",
                        colorFilter = ColorFilter.tint(EmeraldGlow, BlendMode.SrcIn),
                        modifier = Modifier.size(width = 44.dp, height = 28.dp)
                    )
                }

                // Vertical glass divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(26.dp)
                        .background(EmeraldBorder)
                )

                // Center/Right: Action text + Chevron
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
                        color = if (isConnected) EmeraldGlow else EmeraldTextPrimary
                    )

                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = EmeraldGlow,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    }
}

/**
 * Square glass action button for console, menu or utility actions.
 */
@Composable
fun EmeraldSquareIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    testTag: String? = null,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = EmeraldGlassSurfaceElevated,
        border = BorderStroke(1.dp, EmeraldBorder),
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
            content()
        }
    }
}
