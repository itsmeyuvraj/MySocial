package com.mysocial.mesh.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput

/**
 * Shared motion tokens so transitions and micro-interactions feel cohesive
 * and responsive across every screen.
 */
object MySocialMotion {
    const val TAB_TRANSITION_MS = 220
    const val SCREEN_TRANSITION_MS = 260
    const val FAST_MS = 160

    val BouncySpring = spring<Float>(
        dampingRatio = Spring.DampingRatioMediumBouncy,
        stiffness = Spring.StiffnessMedium
    )

    val SnappySpring = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    val StandardEasing = FastOutSlowInEasing
}

/**
 * Subtle spring press-scale feedback for buttons, cards, and chips without
 * consuming click events.
 */
fun Modifier.pressScale(
    pressedScale: Float = 0.95f
): Modifier = composed {
    var isPressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessHigh
        ),
        label = "press_scale"
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .pointerInput(Unit) {
            val touchSlop = viewConfiguration.touchSlop
            while (true) {
                awaitPointerEventScope {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startPos = down.position
                    isPressed = true
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || change.isConsumed || (change.position - startPos).getDistance() > touchSlop) {
                            break
                        }
                    }
                    isPressed = false
                }
            }
        }
}

/**
 * Gentle animated scale pulse when a toggle/selection flips true.
 */
@Composable
fun rememberSelectionScale(
    selected: Boolean,
    selectedScale: Float = 1.12f
): Float {
    val scale by animateFloatAsState(
        targetValue = if (selected) selectedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "selection_scale"
    )
    return scale
}

/**
 * Smooth standard tween helper for float animations.
 */
fun <T> motionTween(durationMillis: Int = MySocialMotion.SCREEN_TRANSITION_MS) =
    tween<T>(durationMillis = durationMillis, easing = MySocialMotion.StandardEasing)
