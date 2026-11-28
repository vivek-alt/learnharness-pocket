package ai.learnharness.ui

import ai.learnharness.core.app.GraphController
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The knowledge-graph surface: pan, pinch-zoom, double-tap to fit.
 *
 * Layout is the ported incremental settle; this file only draws it. Node
 * radius scales sub-linearly so a zoomed-out graph stays legible, and labels
 * fade out below 0.6× rather than turning into ink soup.
 */
@Composable
fun GraphContent(controller: GraphController, modifier: Modifier = Modifier) {
    val data = remember { controller.load() }
    var scale by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val textMeasurer = rememberTextMeasurer()
    val accents = LocalHarnessAccents.current
    val nodeColor = MaterialTheme.colorScheme.primary
    val argColor = accents.italic
    val edgeColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
    val labelColor = MaterialTheme.colorScheme.onSurface
    val canvasBackground = MaterialTheme.colorScheme.surface

    if (data.nodes.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            EmptyState(
                icon = LhIcon.Graph,
                title = "No graph yet",
                body = "Finish a lesson or import notes and the ideas land here, connected.",
            )
        }
        return
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LhPill("${data.nodes.size} ideas")
            Spacer(Modifier.width(6.dp))
            LhPill("${data.edges.size} links")
            Spacer(Modifier.weight(1f))
            LhIconButton(
                LhIcon.Refresh,
                onClick = {
                    scale = 1f
                    pan = Offset.Zero
                },
                contentDescription = "Fit graph",
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(canvasBackground)
                .pointerInput(Unit) {
                    detectTransformGestures { _, panChange, zoom, _ ->
                        scale = (scale * zoom).coerceIn(0.35f, 6f)
                        pan += panChange
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            scale = 1f
                            pan = Offset.Zero
                        },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val xs = data.positions.values.map { it.x }
                val ys = data.positions.values.map { it.y }
                val minX = xs.minOrNull() ?: 0.0
                val maxX = xs.maxOrNull() ?: 0.0
                val minY = ys.minOrNull() ?: 0.0
                val maxY = ys.maxOrNull() ?: 0.0
                val spanX = maxOf(maxX - minX, 1.0)
                val spanY = maxOf(maxY - minY, 1.0)
                val centerX = (minX + maxX) / 2.0
                val centerY = (minY + maxY) / 2.0
                val base = (minOf(size.width / spanX, size.height / spanY) * 0.78).toFloat()

                fun point(x: Double, y: Double): Offset = Offset(
                    x = size.width / 2f + ((x - centerX).toFloat() * base * scale) + pan.x,
                    y = size.height / 2f + ((y - centerY).toFloat() * base * scale) + pan.y,
                )

                for (edge in data.edges) {
                    val from = data.positions[edge.from] ?: continue
                    val to = data.positions[edge.to] ?: continue
                    drawLine(
                        color = edgeColor,
                        start = point(from.x, from.y),
                        end = point(to.x, to.y),
                        strokeWidth = 1.4f,
                    )
                }
                val radius = 5.5f * scale.coerceIn(0.7f, 2.2f)
                for (node in data.nodes) {
                    val position = data.positions[node.id] ?: continue
                    val at = point(position.x, position.y)
                    val isArg = node.id.startsWith("arg_")
                    drawCircle(
                        color = if (isArg) argColor else nodeColor,
                        radius = radius,
                        center = at,
                    )
                    drawCircle(
                        color = canvasBackground,
                        radius = radius * 0.42f,
                        center = at,
                    )
                    if (scale >= 0.6f) {
                        val label = textMeasurer.measure(
                            node.name,
                            style = TextStyle(fontSize = (9.5f * scale.coerceIn(1f, 1.6f)).sp, color = labelColor),
                        )
                        drawText(label, topLeft = Offset(at.x + radius + 4f, at.y - label.size.height / 2f))
                    }
                }
            }
            Text(
                "Pinch to zoom · double-tap to fit",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .background(nodeColor, androidx.compose.foundation.shape.CircleShape),
            )
            Spacer(Modifier.width(6.dp))
            Text("Concept", style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.width(16.dp))
            Box(
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .background(argColor, androidx.compose.foundation.shape.CircleShape),
            )
            Spacer(Modifier.width(6.dp))
            Text("Argument", style = MaterialTheme.typography.labelSmall)
        }
    }
}
