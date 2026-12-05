package com.example.presentation.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle

object TerminalTextFormatter {

    val LightGreenHighlight = Color(0xFF22C55E)
    val DarkGreenHighlight = Color(0xFF4ADE80)
    val LightAmberHighlight = Color(0xFFF59E0B)
    val DarkAmberHighlight = Color(0xFFFBBF24)

    private val timestampPrefixRegex = Regex("""^\[(\d{2}:\d{2}:\d{2})]\s*(.*)$""")
    private val validIpv4PortRegex = Regex(
        """\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?\b"""
    )
    private val localIpPrefixRegex = Regex("""^Local IP\s+([^\s]+)""")
    private val positiveKeywordRegex = Regex("""\b(?:200 OK|CONECTADO)\b""")
    private val retryKeywordRegex = Regex(
        """\b(?:Intentando\.\.?\.|INTENTANDO)(?:\s*(?:\(intento\s+\d+(?:/6)?\)|\(Intento\s+\d+/6\)|por\s+\d+))?""",
        RegexOption.IGNORE_CASE
    )

    fun greenHighlight(isDarkTerminal: Boolean): Color =
        if (isDarkTerminal) DarkGreenHighlight else LightGreenHighlight

    fun amberHighlight(isDarkTerminal: Boolean): Color =
        if (isDarkTerminal) DarkAmberHighlight else LightAmberHighlight

    fun formatRawPrefixedLinesBlock(
        lines: List<String>,
        timestampColor: Color,
        baseColor: Color,
        greenColor: Color,
        amberColor: Color
    ): AnnotatedString = buildAnnotatedString {
        lines.forEachIndexed { index, fullLine ->
            if (index > 0) append('\n')
            val match = timestampPrefixRegex.matchEntire(fullLine)
            if (match != null) {
                withStyle(SpanStyle(color = timestampColor)) {
                    append("[${match.groupValues[1]}] ")
                }
                appendStyledBody(
                    body = match.groupValues[2],
                    baseColor = baseColor,
                    greenColor = greenColor,
                    amberColor = amberColor
                )
            } else {
                appendStyledBody(
                    body = fullLine,
                    baseColor = baseColor,
                    greenColor = greenColor,
                    amberColor = amberColor
                )
            }
        }
    }

    fun formatRawPrefixedLine(
        fullLine: String,
        timestampColor: Color,
        baseColor: Color,
        greenColor: Color,
        amberColor: Color
    ): AnnotatedString {
        val match = timestampPrefixRegex.matchEntire(fullLine)
        return if (match != null) {
            formatTerminalLine(
                timestamp = match.groupValues[1],
                body = match.groupValues[2],
                timestampColor = timestampColor,
                baseColor = baseColor,
                greenColor = greenColor,
                amberColor = amberColor
            )
        } else {
            buildAnnotatedString {
                appendStyledBody(
                    body = fullLine,
                    baseColor = baseColor,
                    greenColor = greenColor,
                    amberColor = amberColor
                )
            }
        }
    }

    fun formatTerminalLine(
        timestamp: String,
        body: String,
        timestampColor: Color,
        baseColor: Color,
        greenColor: Color,
        amberColor: Color
    ): AnnotatedString = buildAnnotatedString {
        withStyle(SpanStyle(color = timestampColor)) {
            append("[$timestamp] ")
        }
        appendStyledBody(
            body = body,
            baseColor = baseColor,
            greenColor = greenColor,
            amberColor = amberColor
        )
    }

    private data class StyledSpan(
        val range: IntRange,
        val style: SpanStyle
    )

    private fun AnnotatedString.Builder.appendStyledBody(
        body: String,
        baseColor: Color,
        greenColor: Color,
        amberColor: Color
    ) {
        if (body.isEmpty()) return

        val spans = ArrayList<StyledSpan>()

        validIpv4PortRegex.findAll(body).forEach { m ->
            spans.add(
                StyledSpan(
                    range = m.range,
                    style = SpanStyle(
                        color = greenColor,
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = TextDecoration.Underline
                    )
                )
            )
        }

        localIpPrefixRegex.find(body)?.let { m ->
            val group = m.groups[1]
            if (group != null && !group.value.equals("No disponible", ignoreCase = true)) {
                if (spans.none { it.range == group.range }) {
                    spans.add(
                        StyledSpan(
                            range = group.range,
                            style = SpanStyle(
                                color = greenColor,
                                fontWeight = FontWeight.SemiBold,
                                textDecoration = TextDecoration.Underline
                            )
                        )
                    )
                }
            }
        }

        positiveKeywordRegex.findAll(body).forEach { m ->
            spans.add(
                StyledSpan(
                    range = m.range,
                    style = SpanStyle(
                        color = greenColor,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            )
        }

        retryKeywordRegex.findAll(body).forEach { m ->
            spans.add(
                StyledSpan(
                    range = m.range,
                    style = SpanStyle(
                        color = amberColor,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            )
        }

        if (spans.isEmpty()) {
            withStyle(SpanStyle(color = baseColor)) {
                append(body)
            }
            return
        }

        spans.sortBy { it.range.first }
        var cursor = 0
        for (span in spans) {
            if (span.range.first < cursor) continue
            if (span.range.first > cursor) {
                withStyle(SpanStyle(color = baseColor)) {
                    append(body.substring(cursor, span.range.first))
                }
            }
            withStyle(span.style) {
                append(body.substring(span.range.first, span.range.last + 1))
            }
            cursor = span.range.last + 1
        }
        if (cursor < body.length) {
            withStyle(SpanStyle(color = baseColor)) {
                append(body.substring(cursor))
            }
        }
    }
}
