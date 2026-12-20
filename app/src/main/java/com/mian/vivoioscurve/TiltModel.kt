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
)

/**
 * One spring-damper axis (second-order ODE), identical to ONextBox's `Axis`.
 */
class GenieAxis {
    var position = 0.0
        private set
    var velocity = 0.0
        private set
    private var nextVelocity = 0.0
    val evaluatedVelocity get() = nextVelocity

    fun evaluate(target: Double, frequency: Double, damping: Double, dt: Double): Double {
        val displacement = position - target
        if (damping == 1.0) {
            val slope = velocity + frequency * displacement
            val decay = exp(-frequency * dt)
            nextVelocity = (velocity - frequency * slope * dt) * decay
            return target + (displacement + slope * dt) * decay
        }
        val spread = sqrt(damping * damping - 1.0)
        val slow = frequency * (spread - damping)
        val fast = -frequency * (damping + spread)
        val coefficient = (velocity - fast * displacement) / (slow - fast)
        val slowTerm = coefficient * exp(slow * dt)
        val fastTerm = (displacement - coefficient) * exp(fast * dt)
        nextVelocity = slow * slowTerm + fast * fastTerm
        return target + slowTerm + fastTerm
    }

    fun advance(target: Double, frequency: Double, damping: Double, dt: Double) {
        position = evaluate(target, frequency, damping, dt)
        velocity = nextVelocity
    }

    fun reset(value: Double) {
        position = value
        velocity = 0.0
    }
}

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
 * Ported ONextBox `LauncherIosGenieMotion`: three spring rows follow the measured
 * minimisation with staggered response, producing the top/bottom offsets and widths.
 */
class GenieMotion {
    private val bounds = GenieAxis()
    private val rows = Array(3) { GenieAxis() }
    private var lastFrame = 0L
    private var lastTarget = Double.NaN
    private var lastMeasured = Double.NaN
    private var directionAnchor = Double.NaN
    private var nominalOpening = false
    private var lastShape: GenieShape? = null

    fun reset() {
        lastFrame = 0L
        lastTarget = Double.NaN
        lastMeasured = Double.NaN
        directionAnchor = Double.NaN
        nominalOpening = false
        lastShape = null
        bounds.reset(0.0)
        rows.forEach { it.reset(0.0) }
    }

    fun rebaseClock(frameTime: Long) {
        if (lastFrame != 0L && frameTime > lastFrame) lastFrame = frameTime
    }

    fun update(
        minimized: Double, iconLeft: Double, iconWidth: Double, screenY: Double,
        intensity: Double, opening: Boolean, openResponse: Double, closeResponse: Double,
        damping: Double, frameTime: Long, preserveState: Boolean = false,
    ): GenieShape? {
        if (lastFrame != 0L && frameTime <= lastFrame) return lastShape
        val fresh = lastFrame == 0L || (!preserveState && frameTime - lastFrame > 250_000_000L)
        val dt = if (fresh) 1.0 / 120 else ((frameTime - lastFrame) * 1e-9).coerceIn(0.0, .05)
        val target = targetForBounds(minimized, opening, fresh)
        val duplicate = !fresh && target == lastTarget && minimized == lastMeasured && dt < .003
        if (fresh) {
            val start = if (abs(minimized - target) < .001) target else 1.0 - target
            bounds.reset(start)
            rows.forEach { it.reset(start) }
        }
        if (!duplicate) {
            lastFrame = frameTime
            lastTarget = target
            lastMeasured = minimized
            val frequency = 2 * Math.PI / if (target == 0.0) openResponse else closeResponse
            val direction = if (target == 0.0) -1.0 else 1.0
            val time = followBounds(minimized, target, direction, frequency, damping, dt, fresh)
            bounds.advance(target, frequency, damping, time)
            val amount = screenY.coerceIn(-1.0, 1.0).let { if (it < 0) .75 * it else it }
            for (index in rows.indices) {
                val row = index * .5
                val weight = if (amount >= 0) sqrt(row) else 1.0 - sqrt(1.0 - row)
                val relativeResponse = 1.0 + .5 * amount * direction * (1.0 - 2.0 * weight)
                rows[index].advance(target, frequency / relativeResponse, damping, time)
            }
        }
        lastShape = if (intensity > 0.0) project(iconLeft, iconWidth, intensity) else null
        return lastShape
    }

    private fun targetForBounds(measured: Double, opening: Boolean, fresh: Boolean): Double {
        // Only re-target when the direction actually changes and the last motion has
        // settled. Re-targeting mid-flight throws away the accumulated spring state,
        // which is what made the deformation flicker between shapes.
        if (fresh) {
            nominalOpening = opening
            directionAnchor = measured
            return if (opening) 0.0 else 1.0
        }
        if (opening != nominalOpening && abs(bounds.position - lastTarget) > .02) {
            // Still busy with the previous direction; ignore the flip for now.
            return lastTarget
        }
        if (opening != nominalOpening) {
            nominalOpening = opening
            directionAnchor = measured
            return if (opening) 0.0 else 1.0
        }
        if (lastTarget == 0.0) {
            directionAnchor = minOf(directionAnchor, measured)
            if (measured - directionAnchor > .018 && measured > .025) {
                directionAnchor = measured
                return 1.0
            }
        } else {
            directionAnchor = maxOf(directionAnchor, measured)
            if (directionAnchor - measured > .018 && measured < .975) {
                directionAnchor = measured
                return 0.0
            }
        }
        return lastTarget
    }

    private fun followBounds(
        measured: Double, target: Double, direction: Double, frequency: Double,
        damping: Double, dt: Double, fresh: Boolean,
    ): Double {
        if (abs(measured - target) < .001 || bounds.velocity * direction < -.001) return dt
        val distance = (measured - bounds.position) * direction
        if (distance <= 0) return if (distance > -.02) 0.0 else dt
        var high = if (fresh) 24 / frequency else maxOf(.1, dt * 4)
        if ((bounds.evaluate(target, frequency, damping, high) - measured) * direction < 0) return dt
        var low = 0.0
        var time = dt.coerceIn(0.0, high)
        repeat(8) {
            val error = (bounds.evaluate(target, frequency, damping, time) - measured) * direction
            if (abs(error) < .00008) return time
            if (error < 0) low = time else high = time
            val slope = bounds.evaluatedVelocity * direction
            val candidate = if (slope > 0) time - error / slope else Double.NaN
            time = if (candidate > low && candidate < high) candidate else (low + high) * .5
        }
        return time
    }

    private fun project(iconLeft: Double, iconWidth: Double, intensity: Double): GenieShape? {
        val b = bounds.position.coerceIn(0.0, 1.0)
        val icon = (iconWidth / .4).coerceIn(.05, .95)
        val scale = (1.0 - b + b * icon) / (1.0 - b + b * icon * .4)
        val centerMinimized = rows[1].position
        val topMinimized = rows[0].position
        val bottomMinimized = rows[2].position
        val pivot = (iconLeft.coerceIn(0.0, 1.0) - .5) * .6
        val centerOffset = pivot * (centerMinimized - b)
        val top = intensity * .3 * scale * (topMinimized - b)
        val bottom = -intensity * .3 * scale * (bottomMinimized - b)
        val topX = intensity * (centerOffset + scale * pivot * (topMinimized - centerMinimized))
        val bottomX = intensity * (centerOffset + scale * pivot * (bottomMinimized - centerMinimized))
        if (maxOf(abs(top), abs(bottom), abs(topX), abs(bottomX)) < .00002) return null
        return GenieShape(top.toFloat(), bottom.toFloat(),
            (1.0 - 2.0 * top).coerceAtLeast(.2).toFloat(),
            (1.0 + 2.0 * bottom).coerceAtLeast(.2).toFloat(),
            (.5 + topX).toFloat(), (.5 + bottomX).toFloat())
    }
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
