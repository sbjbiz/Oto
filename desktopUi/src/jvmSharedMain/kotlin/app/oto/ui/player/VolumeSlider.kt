package app.oto.ui.player

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The volume bar: [ThinSlider], 0–100%, that the mouse wheel also moves, 5% a notch.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun VolumeSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    idleHeight: Dp = 7.dp,
    activeHeight: Dp = 12.dp,
    activeColor: Color = Color.White.copy(alpha = 0.92f),
    inactiveColor: Color = Color.White.copy(alpha = 0.26f),
) {
    val latestValue by rememberUpdatedState(value)
    val change by rememberUpdatedState(onValueChange)
    val finished by rememberUpdatedState(onValueChangeFinished)
    ThinSlider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        idleHeight = idleHeight,
        activeHeight = activeHeight,
        activeColor = activeColor,
        inactiveColor = inactiveColor,
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type != PointerEventType.Scroll) continue
                        val wheel = event.changes.firstOrNull() ?: continue
                        val dy = wheel.scrollDelta.y
                        if (dy == 0f) continue
                        // Wheel up is louder. A notch is one step; a touchpad's fractions still move.
                        val steps = if (abs(dy) >= 1f) -dy.roundToInt() else -sign(dy).toInt()
                        change(scrolledVolume(latestValue, steps))
                        finished?.invoke()
                        wheel.consume()
                    }
                }
            },
    )
}

/** [volume] moved [steps] wheel notches, landing on whole 5% steps, within 0–100%. */
internal fun scrolledVolume(volume: Float, steps: Int): Float {
    if (steps == 0) return volume
    val percent = volume * 100f
    val grid = if (steps > 0) floor(percent / STEP_PERCENT + 0.001f) else ceil(percent / STEP_PERCENT - 0.001f)
    return ((grid + steps) * STEP_PERCENT / 100f).coerceIn(0f, 1f)
}

private const val STEP_PERCENT = 5f
