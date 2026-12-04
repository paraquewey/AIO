package com.example.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Reusable accessible numeric stepper + editable number field replacing Slider controls.
 * Strictly separates:
 * - [value]: persisted valid integer in AppSettings
 * - temporary editable text in OutlinedTextField (allows empty / intermediate multi-digit input)
 * - commits via [onValueChange] only when parsed value is within [minValue]..[maxValue]
 */
@Composable
fun NumericStepperControl(
    title: String,
    value: Int,
    minValue: Int,
    maxValue: Int,
    defaultValue: Int,
    testTag: String,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    step: Int = 1,
    unitLabel: String = "",
    enabled: Boolean = true,
    accentColor: Color = MaterialTheme.colorScheme.primary
) {
    val safeStep = step.coerceAtLeast(1)
    val safeDefault = defaultValue.coerceIn(minValue, maxValue)
    val clampedPersisted = value.coerceIn(minValue, maxValue)

    var lastCommittedValue by remember { mutableIntStateOf(clampedPersisted) }
    var text by remember { mutableStateOf(clampedPersisted.toString()) }
    var errorText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(clampedPersisted) {
        if (clampedPersisted != lastCommittedValue) {
            lastCommittedValue = clampedPersisted
            text = clampedPersisted.toString()
            errorText = null
        }
    }

    LaunchedEffect(enabled) {
        if (!enabled) {
            lastCommittedValue = clampedPersisted
            text = clampedPersisted.toString()
            errorText = null
        }
    }

    val unitSuffix = if (unitLabel.isNotBlank()) " $unitLabel" else ""
    val baseForStep = text.toIntOrNull()?.takeIf { it in minValue..maxValue } ?: clampedPersisted

    val applyStep: (Int) -> Unit = { delta ->
        val next = (baseForStep + delta).coerceIn(minValue, maxValue)
        text = next.toString()
        errorText = null
        lastCommittedValue = next
        if (next != clampedPersisted) {
            onValueChange(next)
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.50f),
        border = BorderStroke(
            width = 1.dp,
            color = if (errorText != null) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.70f)
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
            }
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Mín. $minValue · Máx. $maxValue$unitSuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "$clampedPersisted$unitSuffix",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = accentColor
                    )
                    IconButton(
                        onClick = {
                            text = safeDefault.toString()
                            errorText = null
                            lastCommittedValue = safeDefault
                            if (clampedPersisted != safeDefault) {
                                onValueChange(safeDefault)
                            }
                        },
                        enabled = enabled && (clampedPersisted != safeDefault || errorText != null || text != safeDefault.toString()),
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("${testTag}_reset")
                    ) {
                        Icon(
                            imageVector = Icons.Default.RestartAlt,
                            contentDescription = "Restaurar $title a $safeDefault$unitSuffix",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalIconButton(
                    onClick = { applyStep(-safeStep) },
                    enabled = enabled && (errorText != null || baseForStep > minValue),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = accentColor.copy(alpha = 0.16f),
                        contentColor = accentColor
                    ),
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("${testTag}_decrement")
                ) {
                    Icon(
                        imageVector = Icons.Default.Remove,
                        contentDescription = "Disminuir $title"
                    )
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(9)
                        text = digits
                        if (digits.isEmpty()) {
                            errorText = "Ingresa un número entre $minValue y $maxValue$unitSuffix."
                        } else {
                            val parsed = digits.toIntOrNull()
                            if (parsed == null || parsed !in minValue..maxValue) {
                                errorText = "Rango permitido: $minValue a $maxValue$unitSuffix."
                            } else {
                                errorText = null
                                lastCommittedValue = parsed
                                if (parsed != clampedPersisted) {
                                    onValueChange(parsed)
                                }
                            }
                        }
                    },
                    enabled = enabled,
                    singleLine = true,
                    isError = errorText != null,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        textAlign = TextAlign.Center,
                        fontWeight = FontWeight.SemiBold
                    ),
                    suffix = if (unitLabel.isNotBlank()) {
                        {
                            Text(
                                text = unitLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = accentColor,
                        focusedLabelColor = accentColor
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag(testTag)
                )

                FilledTonalIconButton(
                    onClick = { applyStep(safeStep) },
                    enabled = enabled && (errorText != null || baseForStep < maxValue),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = accentColor.copy(alpha = 0.16f),
                        contentColor = accentColor
                    ),
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("${testTag}_increment")
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Aumentar $title"
                    )
                }
            }

            errorText?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("${testTag}_error")
                )
            }
        }
    }
}
