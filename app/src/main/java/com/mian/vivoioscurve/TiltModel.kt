// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import kotlin.math.sin

/**
 * Tilt / perspective math ported from FlexMotion (native/flex.cpp).
 *
 * vivo's libgui has no startSFAnimation / SfAnimationParams channel (MIUI only), so the
 * same visual idea is applied through vivo's own Java surface API:
 *   SurfaceControl.Transaction#setMatrix / setPosition / setPerspective.
 * A perspective term makes the window a trapezoid, which reads as a 3D tilt around the
 * horizontal axis (the app recedes as it springs back to the icon).
 */
data class TiltConfig(
    val enabled: Boolean = true,
    val angleDeg: Float = 9f,      // 0..20 degrees
    val depth: Float = 900f,       // px, smaller = stronger perspective
    val forceJavaPath: Boolean = true,
)

object TiltMath {
    /** FlexMotion envelope(): 0 at both ends, 1 around progress ~0.45. */
    fun envelope(p: Float): Float {
        val v = (p / 0.90f).coerceIn(0f, 1f)
        val u = 4f * v * (1f - v)
        return u * u * (2f - u * u)
    }

    /**
     * Perspective term (mpersp_1) equivalent to a rotation by [angleRad] about the
     * horizontal axis at distance [depth]. Returns 0 when it would be a no-op.
     */
    fun perspective(progress: Float, angleDeg: Float, depth: Float): Float {
        if (angleDeg == 0f || depth <= 1f) return 0f
        val env = envelope(progress)
        if (env <= 1e-4f) return 0f
        val rad = Math.toRadians(angleDeg.toDouble()).toFloat() * env
        val py = sin(rad) / depth
        return if (py.isFinite()) py else 0f
    }
}

/** Last spring progress seen in the launcher process (published by the hooks). */
object TiltState {
    @Volatile var progress: Float = 0f
    @Volatile private var stamp: Long = 0L

    fun set(p: Float) {
        progress = p
        stamp = System.nanoTime()
    }

    fun fresh(): Float {
        val now = System.nanoTime()
        return if (now - stamp < 700_000_000L) progress else 0f
    }
}
