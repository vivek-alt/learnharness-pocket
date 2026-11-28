package ai.learnharness.ui.md

import ai.learnharness.ui.LhIcon
import ai.learnharness.ui.LhIconView
import ai.learnharness.ui.LocalHarnessAccents
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The transcript's markdown renderer.
 *
 * Deliberately closer to the reference's "melted" look than to a Markdown
 * viewer: no boxes around tables or quotes, one subtle tint for code, math
 * centred in serif italic, and a single copy affordance in the corner of
 * blocks whose source is worth keeping.
 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val blocks = remember(markdown) { parseMarkdown(markdown) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(9.dp)) {
        for (block in blocks) {
            MarkdownBlockView(block, style, color)
        }
    }
}

/** Inline-only variant (list items, table cells, one-line prose). */
@Composable
fun MarkdownInline(
    spans: List<MdSpan>,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    val annotated = annotatedInline(spans)
    Text(
        annotated,
        modifier = modifier,
        style = style.merge(TextStyle(color = color)),
        maxLines = maxLines,
    )
}

@Composable
private fun MarkdownBlockView(block: MdBlock, style: TextStyle, color: Color) {
    val accents = LocalHarnessAccents.current
    when (block) {
        is MdBlock.Paragraph -> MarkdownInline(block.inlines, style, color)

        is MdBlock.Heading -> {
            val headingStyle = when (block.level) {
                1 -> MaterialTheme.typography.headlineMedium
                2 -> MaterialTheme.typography.headlineSmall
                3 -> MaterialTheme.typography.titleLarge
                4 -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleSmall
            }
            Text(
                annotatedInline(block.inlines),
                style = headingStyle.merge(TextStyle(color = color)),
                modifier = Modifier.padding(top = if (block.level <= 2) 6.dp else 2.dp),
            )
        }

        is MdBlock.Code -> CodeFence(block.info, block.source)

        is MdBlock.Quote -> Row(
            Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min),
        ) {
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (inner in block.blocks) {
                    MarkdownBlockView(inner, style, color.copy(alpha = 0.86f))
                }
            }
        }

        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            block.items.forEachIndexed { index, item ->
                val number = item.number ?: (block.start + index)
                Row(Modifier.fillMaxWidth().padding(start = (item.level * 18).dp)) {
                    Text(
                        if (block.ordered) "$number." else bulletFor(item.level),
                        style = style.merge(TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)),
                        modifier = Modifier.width(if (block.ordered) 26.dp else 18.dp),
                    )
                    MarkdownInline(item.inlines, style, color, Modifier.weight(1f))
                }
            }
        }

        is MdBlock.Table -> MarkdownTable(block, style, color)

        MdBlock.Rule -> HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )

        is MdBlock.Math -> MathBlock(block.tex)

        is MdBlock.Image -> Box(
            Modifier
                .fillMaxWidth()
                .height(120.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                block.alt.ifBlank { "Image" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Quotes are a rule with text beside them; the bar takes the row's height. */

private fun bulletFor(level: Int): String = when (level % 3) {
    0 -> "•"
    1 -> "◦"
    else -> "▪"
}

@Composable
private fun MathBlock(tex: String) {
    val readable = remember(tex) { texToReadable(tex) }
    val clipboard = LocalClipboardManager.current
    var copied by remember(tex) { mutableStateOf(false) }
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.06f))
            .border(
                1.dp,
                MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            readable,
            modifier = Modifier.fillMaxWidth().padding(end = 30.dp),
            style = MaterialTheme.typography.bodyLarge.copy(
                fontFamily = FontFamily.Serif,
                fontStyle = FontStyle.Italic,
                fontSize = 18.sp,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        CopyButton(
            copied = copied,
            modifier = Modifier.align(Alignment.TopEnd),
            onCopy = {
                clipboard.setText(AnnotatedString(tex))
                copied = true
            },
        )
    }
}

@Composable
private fun CodeFence(info: String, source: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(source) { mutableStateOf(false) }
    val accents = LocalHarnessAccents.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                RoundedCornerShape(14.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                info.substringBefore(' ').ifBlank { "code" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            CopyButton(copied = copied, onCopy = {
                clipboard.setText(AnnotatedString(source))
                copied = true
            })
        }
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Text(
                source,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                ),
                color = accents.code,
            )
        }
    }
}

@Composable
private fun CopyButton(copied: Boolean, modifier: Modifier = Modifier, onCopy: () -> Unit) {
    Box(
        modifier
            .clip(CircleShape)
            .clickable(onClick = onCopy)
            .padding(6.dp),
    ) {
        if (copied) {
            LhIconView(LhIcon.Check, size = 14.dp, tint = MaterialTheme.colorScheme.primary)
        } else {
            LhIconView(LhIcon.Copy, size = 14.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MarkdownTable(block: MdBlock.Table, style: TextStyle, color: Color) {
    Column(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            block.header.forEachIndexed { index, cell ->
                TableCell(
                    cell,
                    block.align.getOrNull(index) ?: MdAlign.LEFT,
                    style.copy(fontWeight = FontWeight.SemiBold),
                    color,
                    Modifier.width(140.dp),
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
        block.rows.forEach { row ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                row.forEachIndexed { index, cell ->
                    TableCell(
                        cell,
                        block.align.getOrNull(index) ?: MdAlign.LEFT,
                        style,
                        color,
                        Modifier.width(140.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
        }
    }
}

@Composable
private fun RowScope.TableCell(
    spans: List<MdSpan>,
    align: MdAlign,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Text(
        annotatedInline(spans),
        modifier = modifier.padding(horizontal = 8.dp),
        style = style.merge(TextStyle(color = color)),
        textAlign = when (align) {
            MdAlign.LEFT -> TextAlign.Start
            MdAlign.CENTER -> TextAlign.Center
            MdAlign.RIGHT -> TextAlign.End
        },
    )
}

@Composable
private fun annotatedInline(spans: List<MdSpan>): AnnotatedString {
    val accents = LocalHarnessAccents.current
    val link = MaterialTheme.colorScheme.primary
    val codeColor = accents.code
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    val math = MaterialTheme.colorScheme.primary
    return remember(spans, link, codeColor, codeBackground, math) {
        buildAnnotatedString {
            appendSpans(spans, link, codeColor, codeBackground, math)
        }
    }
}

private fun AnnotatedString.Builder.appendSpans(
    spans: List<MdSpan>,
    link: Color,
    codeColor: Color,
    codeBackground: Color,
    math: Color,
) {
    for (span in spans) {
        when (span) {
            is MdSpan.Text -> append(span.text)
            is MdSpan.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendSpans(span.children, link, codeColor, codeBackground, math)
            }
            is MdSpan.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendSpans(span.children, link, codeColor, codeBackground, math)
            }
            is MdSpan.Strike -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendSpans(span.children, link, codeColor, codeBackground, math)
            }
            is MdSpan.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = codeBackground,
                    color = codeColor,
                ),
            ) { append(span.text) }
            is MdSpan.Link -> {
                withLink(LinkAnnotation.Url(span.url)) {
                    withStyle(SpanStyle(color = link, textDecoration = TextDecoration.Underline)) {
                        appendSpans(span.children, link, codeColor, codeBackground, math)
                    }
                }
            }
            is MdSpan.Math -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                    color = math,
                ),
            ) { append(texToReadable(span.tex)) }
        }
    }
}
