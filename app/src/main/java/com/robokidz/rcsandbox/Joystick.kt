package com.robokidz.rcsandbox

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.min

/**
 * A round joystick. Reports x (-1 left .. 1 right) and y (-1 down .. 1 up) while dragged,
 * and (0, 0) when released, so letting go always stops the car.
 */
@Composable
fun Joystick(onMove: (x: Float, y: Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val currentOnMove by rememberUpdatedState(onMove)
    var knob by remember { mutableStateOf(Offset.Zero) }
    val colors = MaterialTheme.colorScheme
    val baseColor = if (enabled) colors.primary else colors.outline
    val knobColor = if (enabled) colors.primary else colors.outlineVariant

    Canvas(
        modifier
            .aspectRatio(1f)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val centre = Offset(size.width / 2f, size.height / 2f)
                    val travel = min(size.width, size.height) / 2f * KNOB_TRAVEL
                    fun moveTo(position: Offset) {
                        knob = (position - centre).clampTo(travel)
                        currentOnMove(knob.x / travel, -knob.y / travel)
                    }

                    val down = awaitFirstDown()
                    down.consume()
                    moveTo(down.position)
                    drag(down.id) { change ->
                        change.consume()
                        moveTo(change.position)
                    }
                    knob = Offset.Zero
                    currentOnMove(0f, 0f)
                }
            },
    ) {
        val radius = size.minDimension / 2f
        drawCircle(baseColor.copy(alpha = 0.12f), radius)
        drawCircle(baseColor.copy(alpha = 0.6f), radius - 2f, style = Stroke(width = 4f))
        drawCircle(knobColor, radius * (1 - KNOB_TRAVEL), center + knob)
    }
}

/** Share of the radius the knob centre may travel; the rest is the knob itself. */
private const val KNOB_TRAVEL = 0.7f

private fun Offset.clampTo(maxDistance: Float): Offset {
    val d = getDistance()
    return if (d <= maxDistance || d == 0f) this else this * (maxDistance / d)
}
