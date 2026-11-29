package com.example.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.domain.models.ServerHealthStatus
import com.example.ui.theme.SpaceAmber
import com.example.ui.theme.SpaceCoral
import com.example.ui.theme.SpaceEmerald
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

object ServerAuditFormatters {
    private val dateTimeFormat = SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault())

    fun formatTimestamp(millis: Long): String = synchronized(dateTimeFormat) {
        dateTimeFormat.format(Date(millis))
    }

    fun formatModifiedOrUnchanged(
        createdAtMillis: Long,
        updatedAtMillis: Long,
        editCount: Int
    ): String {
        return if (editCount <= 0 && updatedAtMillis <= createdAtMillis) {
            "Sin cambios"
        } else {
            formatTimestamp(updatedAtMillis)
        }
    }

    fun formatEditCount(editCount: Int): String = when (editCount) {
        1 -> "1 vez"
        else -> "$editCount veces"
    }

    fun formatRelativeEditTime(
        updatedAtMillis: Long,
        editCount: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): String {
        val diffMs = (nowMillis - updatedAtMillis).coerceAtLeast(0L)
        val minutes = diffMs / 60_000L
        val hours = diffMs / 3_600_000L
        val days = diffMs / 86_400_000L
        val prefix = if (editCount > 0) "Editado" else "Creado"
        return when {
            minutes < 1L -> "$prefix ahora"
            minutes < 60L -> "$prefix hace ${minutes}m"
            hours < 24L -> "$prefix hace ${hours}h"
            else -> "$prefix hace ${days}d"
        }
    }

    data class ExpirationBadgeInfo(
        val label: String,
        val isExpired: Boolean,
        val isUrgent: Boolean
    )

    fun formatExpiration(
        expiresAtMillis: Long?,
        nowMillis: Long = System.currentTimeMillis()
    ): ExpirationBadgeInfo? {
        if (expiresAtMillis == null) return null
        val diffMs = expiresAtMillis - nowMillis
        if (diffMs <= 0L) {
            return ExpirationBadgeInfo("Vencido", isExpired = true, isUrgent = true)
        }
        val daysRemaining = ceil(diffMs.toDouble() / 86_400_000.0).toInt().coerceAtLeast(1)
        val label = when (daysRemaining) {
            1 -> "Vence en 1 día"
            else -> "Vence en $daysRemaining días"
        }
        return ExpirationBadgeInfo(
            label = label,
            isExpired = false,
            isUrgent = daysRemaining <= 3
        )
    }

    fun signalBarsCount(latencyMs: Long?, status: ServerHealthStatus): Int {
        if (status != ServerHealthStatus.WORKING || latencyMs == null) return 0
        return when {
            latencyMs < 110L -> 4
            latencyMs < 200L -> 3
            latencyMs < 350L -> 2
            else -> 1
        }
    }
}

@Composable
fun SignalQualityBars(
    latencyMs: Long?,
    status: ServerHealthStatus,
    modifier: Modifier = Modifier
) {
    val activeBars = ServerAuditFormatters.signalBarsCount(latencyMs, status)
    val activeColor: Color = when (activeBars) {
        4, 3 -> SpaceEmerald
        2 -> SpaceAmber
        1 -> SpaceCoral
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    }
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.20f)
    val heights = listOf(5.dp, 8.dp, 11.dp, 14.dp)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        heights.forEachIndexed { index, barHeight ->
            val filled = index < activeBars
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(barHeight)
                    .clip(RoundedCornerShape(1.5.dp))
                    .background(if (filled) activeColor else inactiveColor)
            )
        }
    }
}
