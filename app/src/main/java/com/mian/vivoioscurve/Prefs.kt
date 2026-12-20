// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight configuration stored in the module app's own SharedPreferences and mirrored
 * to the framework's remote preferences (group = "vios_curve") so the launcher process
 * can read it via XposedModule.getRemotePreferences().
 */
object Prefs {
    const val REMOTE_GROUP = "vios_curve"

    const val KEY_ENABLED = "enabled"
    const val KEY_PRESET = "preset"
    const val KEY_STRENGTH = "strength"          // 0..100
    const val KEY_SCALE = "scale"                // 50..200 (%) response multiplier
    const val KEY_DAMPING = "damping"            // custom damping (percent, 40..140)
    const val KEY_RESPONSE = "response"          // custom response ms (140..800)
    const val KEY_TILT_ENABLED = "tilt_enabled"
    const val KEY_TILT_ANGLE = "tilt_angle"      // 0..15 degrees
    const val KEY_TILT_DEPTH = "tilt_depth"      // 100..600 = 1.00..6.00 window heights
    const val KEY_TILT_FORCE_JAVA = "tilt_force_java"
    const val KEY_DIAG_ENABLED = "diag_enabled"
    const val KEY_DIAG_CLEAR = "diag_clear"

    class Data(val context: Context) {
        val prefs: SharedPreferences = context.getSharedPreferences("vios_curve", Context.MODE_PRIVATE)

        fun getEnabled() = prefs.getBoolean(KEY_ENABLED, true)
        fun setEnabled(v: Boolean) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

        fun getPresetId() = prefs.getString(KEY_PRESET, "ios26") ?: "ios26"
        fun getStrength() = prefs.getInt(KEY_STRENGTH, 100).coerceIn(0, 100)
        fun getScale() = prefs.getInt(KEY_SCALE, 100).coerceIn(50, 200)
        fun getCustomDamping() = prefs.getInt(KEY_DAMPING, 82).coerceIn(40, 140)
        fun getCustomResponse() = prefs.getInt(KEY_RESPONSE, 260).coerceIn(140, 800)

        fun getTiltEnabled() = prefs.getBoolean(KEY_TILT_ENABLED, true)
        fun setTiltEnabled(v: Boolean) = prefs.edit().putBoolean(KEY_TILT_ENABLED, v).apply()
        fun getTiltAngle() = prefs.getInt(KEY_TILT_ANGLE, 5).coerceIn(0, 15)
        fun getTiltDepth() = prefs.getInt(KEY_TILT_DEPTH, 250).coerceIn(100, 600)
        fun getTiltForceJava() = prefs.getBoolean(KEY_TILT_FORCE_JAVA, true)

        fun spec(): SpringSpec {
            val custom = prefs.getBoolean("use_custom", false)
            if (custom) {
                return SpringSpec(getCustomDamping() / 100f, getCustomResponse() / 1000f)
            }
            val preset = CurvePresets.find(getPresetId()) ?: CurvePresets.IOS26
            return preset.spec
        }

        /** Immutable snapshot used by hooks (no Context needed). */
        fun snapshot(): Config = Config(
            enabled = getEnabled(),
            spec = spec(),
            strength = getStrength() / 100f,
            scale = getScale() / 100f,
            tilt = tiltConfig(),
        )

        fun tiltConfig(): TiltConfig = TiltConfig(
            enabled = getTiltEnabled(),
            angleDeg = getTiltAngle().toFloat(),
            depthFactor = getTiltDepth() / 100f,
            forceJavaPath = getTiltForceJava(),
        )
    }

    data class Config(
        val enabled: Boolean,
        val spec: SpringSpec,
        val strength: Float,
        val scale: Float,
        val tilt: TiltConfig = TiltConfig(),
    )

    /** Used inside the launcher process: reads the framework remote prefs snapshot. */
    fun fromRemote(prefs: SharedPreferences?): Config {
        if (prefs == null) return Config(false, CurvePresets.IOS26.spec, 1f, 1f, TiltConfig())
        val enabled = prefs.getBoolean(KEY_ENABLED, true)
        val custom = prefs.getBoolean("use_custom", false)
        val spec = if (custom) {
            SpringSpec(
                prefs.getInt(KEY_DAMPING, 82).coerceIn(40, 140) / 100f,
                prefs.getInt(KEY_RESPONSE, 260).coerceIn(140, 800) / 1000f,
            )
        } else {
            (CurvePresets.find(prefs.getString(KEY_PRESET, "ios26"))
                ?: CurvePresets.IOS26).spec
        }
        return Config(
            enabled = enabled,
            spec = spec,
            strength = prefs.getInt(KEY_STRENGTH, 100).coerceIn(0, 100) / 100f,
            scale = prefs.getInt(KEY_SCALE, 100).coerceIn(50, 200) / 100f,
            tilt = TiltConfig(
                enabled = prefs.getBoolean(KEY_TILT_ENABLED, true),
                angleDeg = prefs.getInt(KEY_TILT_ANGLE, 5).coerceIn(0, 15).toFloat(),
                depthFactor = prefs.getInt(KEY_TILT_DEPTH, 250).coerceIn(100, 600) / 100f,
                forceJavaPath = prefs.getBoolean(KEY_TILT_FORCE_JAVA, true),
            ),
        )
    }
}
