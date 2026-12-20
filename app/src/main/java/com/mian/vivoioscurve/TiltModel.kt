// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * iOS "genie" window deformation, ported from ONextBox (LauncherIosGenieMotion.kt +
 * LauncherIosDeformation.writeMatrix). The original drives a three-row spring model from
 * the live window scale and writes a 4x4 homography; Oplus applies it with a native
 * setTransformationMatrix4x4. vivo has no 4x4 API, so the same homography is folded into
 * the launcher's own 3x2 affine matrix and sent through
 * setMatrix(4f) + setPosition(2f) + setPerspective(2f).
 */
data class TiltConfig(
    val enabled: Boolean = true,
    val angleDeg: Float = 12f,       // 0..25 degrees, mapped to deformation intensity
    val depthFactor: Float = 0.9f,   // extra strength multiplier (0.9 = neutral)
    val forceJavaPath: Boolean = true,
    /** FlexMotion-style pace knob: 0.5 = faster, 1.0 = reference, 1.7 = slower. */
    val pace: Float = 1.0f,
)

/**
 * The deformation parameters written by ONextBox's `LauncherIosDeformation`.
 * All values are normalised to the window frame.
 */
data class GenieShape(
    val topOffset: Float,
    val bottomOffset: Float,
    val topWidth: Float,
    val bottomWidth: Float,
    val topCenter: Float,
    val bottomCenter: Float,
) {
    fun isVisible(width: Float, height: Float): Boolean =
        maxOf(abs(topOffset), abs(bottomOffset)) * height >= .35f ||
            maxOf(abs(topCenter - .5f), abs(bottomCenter - .5f),
                abs(topWidth - 1f) * .5f, abs(bottomWidth - 1f) * .5f) * width >= .35f

    fun settleAtFullscreen(minimized: Double): GenieShape? {
        val phase = (minimized / .08).coerceIn(0.0, 1.0).toFloat()
        if (phase >= 1f) return this
        if (phase <= 0f) return null
        val weight = phase * phase * (3f - 2f * phase)
        return GenieShape(topOffset * weight, bottomOffset * weight,
            1f + (topWidth - 1f) * weight, 1f + (bottomWidth - 1f) * weight,
            .5f + (topCenter - .5f) * weight, .5f + (bottomCenter - .5f) * weight)
    }

    /**
     * 3x3 homography for a crop rect at (left, top) with size (width, height).
     * Same maths as ONextBox writeMatrix: rows
     *   x' = x + xSlope*y + (topX - xSlope*top)
     *   y' = ySlope*y + (topY - ySlope*top)
     *   w' = weightSlope*y + (topWeight - weightSlope*top)
     */
    fun writeMatrix(left: Float, top: Float, width: Float, height: Float): FloatArray {
        val bottom = top + height
        val topWeight = 1f / topWidth
        val bottomWeight = 1f / bottomWidth
        val weightSlope = (bottomWeight - topWeight) / height
        val topY = (top + topOffset * height) * topWeight
        val bottomY = (bottom + bottomOffset * height) * bottomWeight
        val sourceCenter = left + width * .5f
        val topX = (left + topCenter * width) * topWeight - sourceCenter
        val bottomX = (left + bottomCenter * width) * bottomWeight - sourceCenter
        val xSlope = (bottomX - topX) / height
        val ySlope = (bottomY - topY) / height

        // Row-major 3x3: x'=x+xSlope*y+tx, y'=ySlope*y+ty, w'=weightSlope*y+tw
        return floatArrayOf(
            1f, xSlope, topX - xSlope * top,
            0f, ySlope, topY - ySlope * top,
            0f, weightSlope, topWeight - weightSlope * top,
        )
    }

    companion object {
        /** ONextBox droplet envelope: 0 at both ends, peaks in the middle. */
        fun droplet(progress: Float, opening: Boolean): Float {
            val elapsed = if (opening) progress else 1f - progress
            val release = if (opening) .46f else .65f
            return smoothstep(elapsed / .18f) *
                (1f - smoothstep((elapsed - release) / .19f))
        }

        private fun smoothstep(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
    }
}

/**
 * FlexMotion's analytical spring clock, ported 1:1 from native/flex.cpp.
 *
 *   progress(t, ζ, response)  - step response of a unit spring (frequency 2π/response)
 *   crossing(p, ζ, response)  - time at which progress() first reaches p
 *   envelope(p)               - legacy single-hump gain
 *   turn(t, p, motion)        - the tilt gain curve: rises to a peak and settles to 0
 *   gridClock(t, motion)      - per-icon-length retiming (outer icons settle later)
 *   innerWeight(g)            - centre vs outer weighting used by the clock
 */
object SpringClock {
    private const val TAU = 6.2831853f

    fun progress(time: Float, damping: Float, response: Float): Float {
        val u = time * TAU / response
        if (kotlin.math.abs(damping - 1f) < 0.001f) return 1f - (1f + u) * expNeg(u)
        val q = kotlin.math.sqrt(kotlin.math.abs(1f - damping * damping))
        if (damping < 1f) {
            if (q * u >= 3.14159265f) return 1f
            return 1f - expNeg(damping * u) * (kotlin.math.cos(q * u) + damping / q * kotlin.math.sin(q * u))
        }
        return 1f - ((damping + q) * expNeg((q - damping) * u) - (damping - q) * expNeg((-q - damping) * u)) / (2f * q)
    }

    private fun expNeg(x: Float): Float = kotlin.math.exp(-x)

    fun crossing(target: Float, damping: Float, response: Float): Float {
        var lo = 0f; var hi = 0.75f
        repeat(16) {
            val mid = (lo + hi) * 0.5f
            if (progress(mid, damping, response) < target) lo = mid else hi = mid
        }
        return hi
    }

    fun envelope(p: Float): Float {
        val v = (p / .90f).coerceIn(0f, 1f)
        val u = 4f * v * (1f - v)
        return u * u * (2f - u * u)
    }

    fun innerWeight(g: Float): Float {
        val u = ((g - .5f) / .35f).coerceIn(0f, 1f)
        return 1f - u * u * (3f - 2f * u)
    }
}

/**
 * FlexMotion's Motion/clock model in Kotlin. Time is measured from the animation start
 * (monotonic ns); everything else is the same maths as native/flex.cpp.
 */
class SpringMotion(
    val opening: Boolean,
    val damping: Float,
    val response: Float,
    grid: Float,
    pace: Float = 1f,
    val startNs: Long,
) {
    val grid: Float = grid.coerceIn(0f, 1f)
    val pace: Float = pace.coerceIn(.35f, 3f)
    val duration: Float = (1f / pace).coerceIn(.25f, 1f)
    val pivot: Float = 1f
    val rt: Float = 1.5f * pace
    val peak: Float = SpringClock.crossing(.45f, damping, response)
    val finish: Float = SpringClock.crossing(if (opening) .97f else .90f, damping, response)

    fun elapsed(nowNs: Long): Float = ((nowNs - startNs) * 1e-9f).coerceAtLeast(0f)

    /** FlexMotion's turn(t, p, m): tilt gain 0..1. */
    fun turn(t: Float, p: Float): Float {
        if (t <= 0f || t >= finish) return 0f
        val gain = (2f * duration).coerceAtMost(1f)
        if (!opening && t < peak) {
            val u = t / peak
            return gain * u * u * (3f - 2f * u)
        }
        if (opening && t >= peak) {
            val u = (t - peak) / (finish - peak).coerceAtLeast(.00001f)
            val ramp = .18f
            if (u < ramp) return gain * (1f - 1.30f * u * u / (ramp * (2f - .70f * ramp)))
            val x = (1f - u) / (1f - ramp)
            return gain * 2f * (1f - ramp) / (2f - .70f * ramp) * pow(x, 1.30f)
        }
        if (duration < .5f) return 2f * duration * turnBase(t, p)
        return turnBase(t, p)
    }

    private fun turnBase(t: Float, p: Float): Float {
        val x = (if (t < peak) t / peak.coerceAtLeast(.00001f)
                 else (finish - t) / (finish - peak).coerceAtLeast(.00001f)).coerceIn(0f, 1f)
        val ramp = .14f
        val soft = (if (x < ramp) x * x / (2f * ramp)
                    else if (x > 1f - ramp) 1f - ramp - (1f - x) * (1f - x) / (2f * ramp)
                    else x - ramp * .5f) / (1f - ramp)
        val blend = (2f * (1f - duration)).coerceIn(0f, 1f)
        if (opening && t < peak) {
            val slope = 1.75f - .65f * blend
            return x * (slope + x * ((3f - 2f * slope) + (slope - 2f) * x))
        }
        var gain = (1f - blend) * SpringClock.envelope(p) + blend * soft
        val edge = if (opening) p else .9f - p
        if (!opening && edge >= 0f && edge < .28f) {
            val r = 1f - edge / .28f
            gain += .55f * blend * r * r * gain * (1f - gain)
        }
        return gain
    }

    /** FlexMotion gridClock(t, m): stretches the return window for outer icons. */
    fun gridClock(t: Float): Float {
        if (!opening) {
            val rise = maxOf(peak * pivot, minOf(.125f, maxOf(.085f, .52f * finish)))
            return if (t < rise) peak * t / rise else peak + (t - rise) / rt.coerceAtLeast(.01f)
        }
        val start = minOf(peak * pivot, .60f * finish)
        val speed = minOf(1f, rt / 3.4f)
        var span = (finish - start) * (.04f + .96f * (1f - (1f - speed).let { it * it * it })) * (.92f + .08f * grid)
        val edge = ((grid - .5f) * 2f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
        val advance = start * .22f * edge
        var deadline = start + span
        deadline += .55f * edge * speed * (finish - deadline)
        val inner = SpringClock.innerWeight(grid)
        deadline += span * .021f * inner
        deadline = minOf(deadline, finish)
        deadline -= (deadline - start) * .012f * grid
        val s2 = start - advance - .06f * start * inner
        span = deadline - s2
        var tt = t
        val mid = s2 + .5f * span
        if (tt > mid) {
            val room = maxOf(0f, SpringClock.crossing(.984f, damping, response) - finish)
            val extra = span * minOf(.065f, room / maxOf(.00001f, finish))
            val h = deadline - mid + extra
            if (tt >= deadline + extra) return finish
            val x = (tt - mid) / maxOf(1e-7f, h)
            tt -= extra * x * x * (2f - x)
        }
        if (tt >= deadline) return finish
        if (tt < s2) return peak * tt / maxOf(.000001f, s2)
        val a = SpringClock.progress(s2, damping, response)
        val b = SpringClock.progress(deadline, damping, response)
        var u = if (b - a > 1e-5f) (SpringClock.progress(tt, damping, response) - a) / (b - a)
                else (tt - s2) / maxOf(.000001f, span)
        u = .8f * (tt - s2) / maxOf(.000001f, span) + .2f * u
        return peak + (finish - peak) * u.coerceIn(0f, 1f)
    }

    /** Progress value used for corner/droplet and scale compensation. */
    fun progressAt(nowNs: Long): Float {
        val t = elapsed(nowNs)
        return SpringClock.progress(t, damping, response)
    }

    fun isDone(nowNs: Long): Boolean {
        val t = elapsed(nowNs)
        val phase = SpringClock.progress(gridClock(t), damping, response)
        return opening ? progressAt(nowNs) >= .985f : phase >= .90f or t >= .75f
    }

    private fun pow(x: Float, y: Float): Float = kotlin.math.pow(x.toDouble(), y.toDouble()).toFloat()
}

object TiltMath {
    /**
     * Compose the launcher's affine matrix (A, 9 floats) with the genie homography (H)
     * computed for the on-screen rect A maps the crop to. Returns the combined matrix in
     * Android 9-float order, normalised so the perspective entry is 1, or null.
     */
    fun compose(a: FloatArray, left: Float, top: Float, width: Float, height: Float, shape: GenieShape): FloatArray? {
        if (width < 1f || height < 1f) return null
        val h = shape.writeMatrix(left, top, width, height)
        if (h.any { !it.isFinite() }) return null

        // T = H * A  (A is affine, so its third row is (0, 0, 1))
        val q0 = h[0] * a[0] + h[1] * a[3]
        val q1 = h[0] * a[1] + h[1] * a[4]
        val q2 = h[0] * a[2] + h[1] * a[5] + h[2]
        val q3 = h[3] * a[0] + h[4] * a[3]
        val q4 = h[3] * a[1] + h[4] * a[4]
        val q5 = h[3] * a[2] + h[4] * a[5] + h[5]
        val q6 = h[6] * a[0] + h[7] * a[3]
        val q7 = h[6] * a[1] + h[7] * a[4]
        val q8 = h[6] * a[2] + h[7] * a[5] + h[8]
        if (abs(q8) < 1e-6f) return null
        return floatArrayOf(q0 / q8, q1 / q8, q2 / q8, q3 / q8, q4 / q8, q5 / q8, q6 / q8, q7 / q8, 1f)
    }

    /** Map a crop rect through the affine matrix and return [left, top, width, height]. */
    fun mappedBounds(a: FloatArray, crop: FloatArray): FloatArray? {
        if (abs(a[6]) > 1e-6f || abs(a[7]) > 1e-6f) return null
        val m = Matrix()
        m.setValues(a)
        val pts = floatArrayOf(
            crop[0], crop[1], crop[2], crop[1],
            crop[2], crop[3], crop[0], crop[3],
        )
        m.mapPoints(pts)
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (i in pts.indices step 2) {
            if (pts[i] < minX) minX = pts[i]
            if (pts[i] > maxX) maxX = pts[i]
            if (pts[i + 1] < minY) minY = pts[i + 1]
            if (pts[i + 1] > maxY) maxY = pts[i + 1]
        }
        val w = maxX - minX; val h = maxY - minY
        if (w < 1f || h < 1f) return null
        return floatArrayOf(minX, minY, w, h)
    }
}
