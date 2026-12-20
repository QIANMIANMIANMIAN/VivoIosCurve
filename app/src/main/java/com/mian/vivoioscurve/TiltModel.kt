// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Tilt math. vivo's libgui has no MIUI/ColorOS 4x4 channel (startSFAnimation /
 * setTransformationMatrix4x4), so the 3D look is built on vivo's own 3x3 surface transform:
 *
 *   x' = (f0*x + f1*y + f2) / (f6*x + f7*y + 1)
 *   y' = (f3*x + f4*y + f5) / (f6*x + f7*y + 1)
 *
 * A rotation of angle θ about the horizontal axis through the window centre (cy) with
 * camera distance d is (see FlexMotion pose / iOS genie):
 *   x' = x / (1 + py*(y-cy))
 *   y' = (cy + (y-cy)*cosθ) / (1 + py*(y-cy)),   py = sinθ / d
 * which is exactly a 3x3 homography, so we fold it into the launcher's affine matrix
 * instead of the old raw setPerspective(sc, 0, sinθ / 900px) — that one used the top edge
 * as pivot and an un-normalised depth, which is why the window looked flattened and weird.
 */
data class TiltConfig(
    val enabled: Boolean = true,
    val angleDeg: Float = 8f,        // 0..20 degrees
    val depthFactor: Float = 0.9f,   // camera distance in window heights (bigger = subtler)
    val forceJavaPath: Boolean = true,
)

object TiltMath {
    /** FlexMotion envelope(): 0 at both ends, peaks at 1 around progress 0.45. */
    fun envelope(progress: Float): Float {
        val v = (progress / 0.90f).coerceIn(0f, 1f)
        val u = 4f * v * (1f - v)
        return u * u * (2f - u * u)
    }

    /**
     * Combine the launcher's affine matrix [values] (Android 9-float order) with a 3D
     * rotation about the horizontal centre axis of the mapped crop rect.
     *
     * @param values launcher Matrix values (f6/f7 expected 0)
     * @param crop   window crop rect in layer coordinates
     * @param theta  signed rotation in radians
     * @param depthFactor camera distance in crop heights
     * @return new 9-float matrix, or null if nothing to apply
     */
    fun tilt(values: FloatArray, cropRect: FloatArray, theta: Float, depthFactor: Float): FloatArray? {
        if (theta == 0f) return null
        val v0 = values[0]; val v1 = values[1]; val v2 = values[2]
        val v3 = values[3]; val v4 = values[4]; val v5 = values[5]
        if (abs(values[6]) > 1e-6f || abs(values[7]) > 1e-6f) return null

        // Map the crop rect through the affine matrix to find where the window sits on screen.
        val m = Matrix()
        m.setValues(values)
        val pts = floatArrayOf(
            cropRect[0], cropRect[1], cropRect[2], cropRect[1],
            cropRect[2], cropRect[3], cropRect[0], cropRect[3],
        )
        m.mapPoints(pts)
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 1 until pts.size step 2) {
            if (pts[i] < minY) minY = pts[i]
            if (pts[i] > maxY) maxY = pts[i]
        }
        val h = maxY - minY
        if (h < 1f) return null
        val cy = (minY + maxY) * 0.5f
        val depth = h * depthFactor.coerceAtLeast(0.5f)
        val py = sin(theta) / depth
        val c = cos(theta)
        val k = 1f - py * cy
        if (abs(k) < 1e-4f) return null

        // H = perspective-rotation 3x3 (normalised so H[2][2] = 1)
        //   x' = x / (k + py*y)
        //   y' = ((c + py*cy)*y + cy*(1-c) - py*cy*cy) / (k + py*y)
        val h00 = 1f / k
        val h10 = 0f
        val h11 = (c + py * cy) / k
        val h12 = (cy * (1f - c) - py * cy * cy) / k
        val h21 = py / k

        // T = H * A,  A third row = (0, 0, 1)
        var t00 = h00 * v0
        var t01 = h00 * v1
        var t02 = h00 * v2
        var t10 = h10 * v0 + h11 * v3
        var t11 = h10 * v1 + h11 * v4
        var t12 = h10 * v2 + h11 * v5 + h12
        var t20 = h21 * v3
        var t21 = h21 * v4
        val t22 = h21 * v5 + 1f
        if (abs(t22) < 1e-4f) return null
        t00 /= t22; t01 /= t22; t02 /= t22
        t10 /= t22; t11 /= t22; t12 /= t22
        t20 /= t22; t21 /= t22

        return floatArrayOf(t00, t01, t02, t10, t11, t12, t20, t21, 1f)
    }
}

/**
 * Shared animation progress written from the spring hook in the launcher process,
 * read by the render hook. Stale values (after the spring ends) fall back to 0 so
 * the window never stays tilted.
 */
object TiltState {
    @Volatile var progress: Float = 0f
        private set
    @Volatile private var stamp: Long = 0L

    fun set(p: Float) {
        progress = p
        stamp = System.nanoTime()
    }

    fun fresh(): Float {
        if (System.nanoTime() - stamp > 700_000_000L) return 0f
        return progress
    }

    fun isFresh(): Boolean = System.nanoTime() - stamp <= 700_000_000L
}
