package com.offkyo.remote.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SectionCard(title: String?, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            content()
        }
    }
}

/** Returns a click wrapper that adds a light key-tap haptic. */
@Composable
fun rememberTap(): (() -> Unit) -> Unit {
    val view = LocalView.current
    return remember(view) { { action -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); action() } }
}

/** Icon button that repeats [onClick] while held (volume, D-pad). */
@Composable
fun RepeatIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    enabled: Boolean = true,
    filled: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val currentClick by rememberUpdatedState(onClick)
    val view = LocalView.current
    // True once auto-repeat has fired, so the click on release doesn't add one more step.
    var repeated by remember { mutableStateOf(false) }

    // A tap is handled by onClick (reliable even when a scroll container delays Press).
    // Holding past 450 ms starts auto-repeat; Release or Cancel stops it.
    LaunchedEffect(interaction) {
        var repeatJob: Job? = null
        interaction.interactions.collect {
            when (it) {
                is PressInteraction.Press -> {
                    repeated = false
                    repeatJob?.cancel()
                    repeatJob = launch {
                        delay(450)
                        repeated = true
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        while (true) {
                            currentClick()
                            delay(180)
                        }
                    }
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> repeatJob?.cancel()
            }
        }
    }

    val click = {
        if (!repeated) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            currentClick()
        }
        repeated = false
    }
    val btnModifier = modifier.size(size)
    val iconContent: @Composable () -> Unit = { Icon(icon, contentDescription, Modifier.size(size * 0.5f)) }
    if (filled) {
        FilledIconButton(onClick = click, modifier = btnModifier, enabled = enabled, interactionSource = interaction, content = iconContent)
    } else {
        FilledTonalIconButton(onClick = click, modifier = btnModifier, enabled = enabled, interactionSource = interaction, content = iconContent)
    }
}

/** Five-way navigation pad. [onKey] receives UP/DOWN/LEFT/RIGHT/ENTER. */
@Composable
fun DPad(onKey: (String) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tap = rememberTap()
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        RepeatIconButton(Icons.Filled.KeyboardArrowUp, "Up", { onKey("UP") }, enabled = enabled, size = 64.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            RepeatIconButton(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Left", { onKey("LEFT") }, enabled = enabled, size = 64.dp)
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                onClick = { tap { onKey("ENTER") } },
                enabled = enabled,
                modifier = Modifier.size(80.dp),
                shape = CircleShape,
                colors = IconButtonDefaults.filledIconButtonColors(),
            ) { Text("OK", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(8.dp))
            RepeatIconButton(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Right", { onKey("RIGHT") }, enabled = enabled, size = 64.dp)
        }
        RepeatIconButton(Icons.Filled.KeyboardArrowDown, "Down", { onKey("DOWN") }, enabled = enabled, size = 64.dp)
    }
}

/** A labelled key that sends one command. */
@Composable
fun KeyButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tap = rememberTap()
    // Tight side padding so four keys fit in a row on a narrow phone without clipping.
    FilledTonalButton(
        onClick = { tap(onClick) },
        modifier = modifier,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
    ) {
        Text(label, maxLines = 1, softWrap = false)
    }
}

/**
 * Stepped slider for a signed level (tone, center, subwoofer). Shows the local value while
 * dragging, then follows the receiver's echo.
 */
@Composable
fun LevelSlider(
    label: String,
    value: Int?,
    min: Int,
    max: Int,
    step: Int,
    onChange: (Int) -> Unit,
    enabled: Boolean = true,
    unit: String = "",
    /** Set when the receiver refused this control; disables it and explains why. */
    unavailableNote: String? = null,
    onRetry: () -> Unit = {},
) {
    val slider = rememberSliderHold(value)
    val unavailable = unavailableNote != null
    // A refused change won't be echoed; don't keep showing it.
    LaunchedEffect(unavailable) { if (unavailable) slider.held = null }
    val shown = slider.dragging?.let { snap(it, min, step) } ?: slider.held ?: value
    @Suppress("NAME_SHADOWING") val enabled = enabled && !unavailable
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                shown?.let { (if (it > 0) "+" else "") + it + unit } ?: "—",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = {
                    slider.held = null
                    onChange(0)
                },
                enabled = enabled && value != null && value != 0,
            ) { Text("0") }
        }
        ReceiverSlider(
            value = slider.dragging ?: (slider.held ?: value ?: 0).toFloat(),
            onValueChange = {
                val old = slider.dragging?.let { d -> snap(d, min, step) }
                slider.dragging = it
                val snapped = snap(it, min, step)
                if (snapped != old) onChange(snapped)
            },
            onValueChangeFinished = { slider.release { snap(it, min, step) } },
            valueRange = min.toFloat()..max.toFloat(),
            steps = ((max - min) / step - 1).coerceAtLeast(0),
            enabled = enabled && value != null,
        )
        if (unavailableNote != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    unavailableNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRetry) { Text("Try again") }
            }
        }
    }
}

/**
 * Material 3 slider on the [SliderState] API, driven by an outside value (the receiver's
 * state, or the finger while dragging). The state is recreated if the range or steps change,
 * e.g. when the receiver's profile replaces the fallback one.
 */
@Composable
fun ReceiverSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    enabled: Boolean = true,
) {
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    SideEffect { if (state.value != value) state.value = value }
    Slider(
        state = state,
        onValueChange = {
            state.value = it
            onValueChange(it)
        },
        modifier = modifier,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
    )
}

/**
 * Slider state that follows the finger while dragging and, after release, keeps showing the
 * value sent until the receiver echoes it (or [holdMs] passes), so the thumb doesn't snap back.
 */
@Stable
class SliderHold {
    var dragging by mutableStateOf<Float?>(null)
    var held by mutableStateOf<Int?>(null)

    fun release(toValue: (Float) -> Int) {
        held = dragging?.let(toValue)
        dragging = null
    }
}

@Composable
fun rememberSliderHold(reported: Int?, holdMs: Long = 1_500): SliderHold {
    val hold = remember { SliderHold() }
    LaunchedEffect(reported, hold.held) {
        if (hold.held != null && reported == hold.held) hold.held = null
    }
    LaunchedEffect(hold.held) {
        if (hold.held != null) {
            delay(holdMs)
            hold.held = null
        }
    }
    return hold
}

private fun snap(v: Float, min: Int, step: Int): Int = min + ((v - min) / step).roundToInt() * step

@Composable
fun CenteredMessage(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

