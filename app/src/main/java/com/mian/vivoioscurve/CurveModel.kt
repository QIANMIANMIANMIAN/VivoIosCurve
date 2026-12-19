// SPDX-License-Identifier: GPL-3.0-or-later
// iOS-style spring curve presets + settings keys.
// Preset numbers derived from HyperChanger (AGPL-3.0) HomeLaunchCurvePresets.

package com.mian.vivoioscurve

import kotlin.math.PI
import kotlin.math.pow

/** A spring parameter set: damping ratio (dimensionless) + response time (seconds). */
data class SpringSpec(
    val dampingRatio: Float,
    val response: Float,
) {
    /** Natural angular frequency (rad/s) = 2π / response. */
    val frequency: Float get() = (2.0 * PI / response.coerceIn(0.05f, 1.0f)).toFloat()
    /** Stiffness = ω² (matches vivo's VivoSpringAnimation physics, where stiffness = sqrt(k)). */
    val stiffness: Float get() = frequency * frequency
    /** Damping coefficient c = 2 * ζ * ω (used by androidx-critical damped spring). */
    val dampingCoefficient: Float get() = 2f * dampingRatio * frequency
}

data class CurvePreset(
    val id: String,
    val title: String,
    val spec: SpringSpec,
    /** True for the factory presets in this file. */
    val builtIn: Boolean = true,
)

object CurvePresets {
    // HyperChanger built-ins: dampingPercent/100 -> ζ, responseMs/1000 -> response
    val IOS26 = CurvePreset(
        id = "ios26",
        title = "iOS 26 极速灵动",
        spec = SpringSpec(dampingRatio = 0.82f, response = 0.260f),
    )
    val IOS_SPRING = CurvePreset(
        id = "ios_spring",
        title = "iOS 灵动弹簧",
        spec = SpringSpec(dampingRatio = 0.86f, response = 0.340f),
    )
    val IOS_SOFT = CurvePreset(
        id = "ios_soft",
        title = "iOS 舒缓果冻",
        spec = SpringSpec(dampingRatio = 0.78f, response = 0.400f),
    )
    val IOS_SNAPPY = CurvePreset(
        id = "snappy",
        title = "疾速直达",
        spec = SpringSpec(dampingRatio = 0.95f, response = 0.240f),
    )
    val IOS_SILKY = CurvePreset(
        id = "silky",
        title = "丝滑阻尼",
        spec = SpringSpec(dampingRatio = 0.98f, response = 0.380f),
    )
    val IOS_BOUNCY = CurvePreset(
        id = "bouncy",
        title = "柔和回弹",
        spec = SpringSpec(dampingRatio = 0.72f, response = 0.420f),
    )
    val ZHOU = CurvePreset(
        id = "zhou",
        title = "周-zhou 的预设",
        spec = SpringSpec(dampingRatio = 1.00f, response = 0.408f),
    )

    val builtIns: List<CurvePreset> = listOf(
        IOS26, IOS_SPRING, IOS_SOFT, IOS_SNAPPY, IOS_SILKY, IOS_BOUNCY, ZHOU,
    )

    fun find(id: String?): CurvePreset? = builtIns.firstOrNull { it.id == id }

    /** Cross-fade: map an original vivo (ζ, stiffness) pair towards the target spec by strength. */
    fun blend(
        originalDamping: Float,
        originalStiffness: Float,
        target: SpringSpec,
        strength: Float,
        scaleResponse: Float = 1f,
    ): Pair<Float, Float> {
        val s = strength.coerceIn(0f, 1f)
        val originalFreq = kotlin.math.sqrt(originalStiffness.coerceAtLeast(1f))
        // scaleResponse > 1 = faster (multiply target frequency)
        val targetFreq = target.frequency * scaleResponse.coerceIn(0.25f, 4f)
        val z = lerp(originalDamping.coerceIn(0.01f, 10f), target.dampingRatio, s)
        val w = lerp(originalFreq, targetFreq, s)
        return z to (w * w)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
