// SPDX-License-Identifier: AGPL-3.0-only
package news.openwire.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** The side rail's glyphs: each has a motion of its own, played when it's chosen or toggled. */
enum class RailGlyph(val millis: Int) {
    /** A page turning over. */
    TODAY(520),

    /** The magnifier sweeps, looking around. */
    DISCOVER(620),

    /** The speaker beats, three times, fading. */
    AUDIO(700),

    /** An old TV switching on: a bright line opening into the picture. */
    LIVE(460),

    /** The quote mark drops in and bounces. */
    FINANCE(620),

    /** The bookmark ribbon drops into place and settles. */
    SAVED(560),

    /** The layout glyph turns into place as the screen changes. */
    LAYOUT(560),

    /** The gear turns a notch. */
    SETTINGS(520),

    /** The sun or moon spins in with a pop. */
    THEME(600),
}

private fun easeOut(p: Float) = 1f - (1f - p).pow(3)

private fun easeOutBack(p: Float): Float {
    val c1 = 1.70158f
    val c3 = c1 + 1f
    val x = p - 1f
    return 1f + c3 * x * x * x + c1 * x * x
}

private fun easeOutBounce(p: Float): Float {
    val n = 7.5625f
    val d = 2.75f
    return when {
        p < 1f / d -> n * p * p
        p < 2f / d -> { val x = p - 1.5f / d; n * x * x + 0.75f }
        p < 2.5f / d -> { val x = p - 2.25f / d; n * x * x + 0.9375f }
        else -> { val x = p - 2.625f / d; n * x * x + 0.984375f }
    }
}

/**
 * Plays [glyph]'s motion each time [key] changes (not when the rail first appears, unless
 * [playOnStart]: the layout glyph's rail is a new one after the screen switches layout), and
 * only while [enabled] (a tab plays as it is chosen, not as it is left).
 * Everything is drawn in the layer, so the motion never recomposes the rail.
 */
@Composable
fun Modifier.railMotion(glyph: RailGlyph, key: Any?, playOnStart: Boolean = false, enabled: Boolean = true): Modifier {
    val t = remember { Animatable(if (playOnStart) 0f else 1f) }
    val first = remember { booleanArrayOf(true) }
    LaunchedEffect(key) {
        if (first[0]) {
            first[0] = false
            if (!playOnStart) return@LaunchedEffect
        } else if (!enabled) return@LaunchedEffect
        else t.snapTo(0f)
        t.animateTo(1f, tween(glyph.millis, easing = LinearEasing))
    }
    return graphicsLayer {
        val p = t.value
        if (p >= 1f) return@graphicsLayer
        val fade = 1f - p
        when (glyph) {
            RailGlyph.TODAY -> {
                cameraDistance = 10f * density
                rotationY = 360f * easeOut(p)
            }
            RailGlyph.DISCOVER -> {
                rotationZ = sin(p * 2f * PI.toFloat() * 2f) * 22f * fade
                translationX = sin(p * 2f * PI.toFloat()) * 3.dp.toPx() * fade
                translationY = -abs(sin(p * 2f * PI.toFloat())) * 2.dp.toPx() * fade
            }
            RailGlyph.AUDIO -> {
                val s = 1f + 0.26f * abs(sin(p * PI.toFloat() * 3f)) * fade
                scaleX = s; scaleY = s
            }
            RailGlyph.LIVE -> {
                val e = easeOutBack(p).coerceAtLeast(0f)
                scaleY = 0.06f + 0.94f * e
                scaleX = 1.3f - 0.3f * easeOut(p)
                alpha = (p * 4f).coerceAtMost(1f)
            }
            RailGlyph.FINANCE -> {
                val s = 1f + 0.18f * sin(p * PI.toFloat())
                scaleX = s; scaleY = s
            }
            RailGlyph.SAVED -> {
                transformOrigin = TransformOrigin(0.5f, 0f)
                translationY = -9.dp.toPx() * (1f - easeOutBounce(p))
                scaleY = 1f + 0.28f * sin(p * PI.toFloat()) * fade
            }
            RailGlyph.LAYOUT -> {
                rotationZ = -180f * (1f - easeOutBack(p))
                val s = 0.7f + 0.3f * easeOutBack(p)
                scaleX = s; scaleY = s
            }
            RailGlyph.SETTINGS -> {
                // A quarter turn: the gear's teeth land where they started.
                rotationZ = 90f * easeOutBack(p)
            }
            RailGlyph.THEME -> {
                rotationZ = -360f * (1f - easeOut(p))
                val s = 1f + 0.3f * sin(p * PI.toFloat()) * fade
                scaleX = s; scaleY = s
            }
        }
    }
}
