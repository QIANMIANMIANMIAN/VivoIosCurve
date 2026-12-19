// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.Collections

/**
 * Spring force interception for the vivo launcher (系统桌面 16.0.0.x, com.bbk.launcher2).
 *
 * Primary target: apptransition.utils.b — the launcher's own SpringForce used by every
 * VivoSpringAnimation (app open/close, gesture, wallpaper, blur, status bar ...).
 *   - f(float) sets the damping ratio ζ
 *   - h(float) sets stiffness k (internal natural frequency = sqrt(k))
 *   Callers use both orders (.f().h() and .h().f()), so we record the original values
 *   and blend once both are known.
 *
 * Secondary targets:
 *   - com.android.launcher3.anim.SpringAnimationBuilder#setDampingRatio(float)/setStiffness(float)
 *   - com.android.quickstep.utils.SpringAnimationHelper$SpringForce#setDampingRatio(double)/setStiffness(float)
 */
object CurveHooks {
    private const val T_B = "apptransition.utils.b"
    private const val T_BUILDER = "com.android.launcher3.anim.SpringAnimationBuilder"
    private const val T_HELPER = "com.android.quickstep.utils.SpringAnimationHelper\$SpringForce"

    private val directWrite = ThreadLocal<Boolean>()

    private class PairState {
        var damping: Float? = null
        var stiffness: Float? = null
    }

    fun install(entry: XposedEntry, cl: ClassLoader) {
        // ---- 1) apptransition.utils.b ----
        runCatching {
            val cls = cl.loadClass(T_B)
            val setDamping = method(cls, "f", java.lang.Float.TYPE)
            val setStiffness = method(cls, "h", java.lang.Float.TYPE)
            installPair(entry, setDamping, setStiffness, doubleDamping = false)
            entry.logInfo("hooked $T_B.f/h")
        }.onFailure { entry.logError("hook $T_B failed: $it") }

        // ---- 2) SpringAnimationBuilder ----
        runCatching {
            val cls = cl.loadClass(T_BUILDER)
            val setDamping = method(cls, "setDampingRatio", java.lang.Float.TYPE)
            val setStiffness = method(cls, "setStiffness", java.lang.Float.TYPE)
            installPair(entry, setDamping, setStiffness, doubleDamping = false)
            entry.logInfo("hooked $T_BUILDER")
        }.onFailure { entry.logInfo("builder hook skipped: $it") }

        // ---- 3) SpringAnimationHelper$SpringForce ----
        runCatching {
            val cls = cl.loadClass(T_HELPER)
            val setDamping = method(cls, "setDampingRatio", java.lang.Double.TYPE)
            val setStiffness = method(cls, "setStiffness", java.lang.Float.TYPE)
            installPair(entry, setDamping, setStiffness, doubleDamping = true)
            entry.logInfo("hooked $T_HELPER")
        }.onFailure { entry.logInfo("helper hook skipped: $it") }
    }

    private fun installPair(
        entry: XposedEntry,
        setDamping: Method,
        setStiffness: Method,
        doubleDamping: Boolean,
    ) {
        val states = Collections.synchronizedMap(WeakHashMap<Any, PairState>())

        hook(entry, setDamping) { chain ->
            if (bypass()) return@hook chain.proceed()
            val obj = chain.thisObject ?: return@hook chain.proceed()
            val raw = chain.args.getOrNull(0) ?: return@hook chain.proceed()
            val orig = when (raw) { is Double -> raw.toFloat(); is Float -> raw; else -> return@hook chain.proceed() }
            val cfg = entry.config
            val state = states.getOrPut(obj) { PairState() }
            state.damping = orig
            if (!cfg.enabled || cfg.strength <= 0f) return@hook chain.proceed()
            val stiffness = state.stiffness ?: return@hook chain.proceed()
            val (z, k) = CurvePresets.blend(orig, stiffness, cfg.spec, cfg.strength, cfg.scale)
            directWrite.set(true)
            try {
                val arg: Any = if (doubleDamping) z.toDouble() else z
                val result = chain.proceed(arrayOf<Any>(arg))
                runCatching { setStiffness.invoke(obj, k) }
                return@hook result
            } finally {
                directWrite.remove()
            }
        }

        hook(entry, setStiffness) { chain ->
            if (bypass()) return@hook chain.proceed()
            val obj = chain.thisObject ?: return@hook chain.proceed()
            val orig = chain.args.getOrNull(0) as? Float ?: return@hook chain.proceed()
            val cfg = entry.config
            val state = states.getOrPut(obj) { PairState() }
            state.stiffness = orig
            if (!cfg.enabled || cfg.strength <= 0f) return@hook chain.proceed()
            val damping = state.damping ?: return@hook chain.proceed()
            val (z, k) = CurvePresets.blend(damping, orig, cfg.spec, cfg.strength, cfg.scale)
            directWrite.set(true)
            try {
                val result = chain.proceed(arrayOf<Any>(k))
                val arg: Any = if (doubleDamping) z.toDouble() else z
                runCatching { setDamping.invoke(obj, arg) }
                return@hook result
            } finally {
                directWrite.remove()
            }
        }
    }

    private fun method(cls: Class<*>, name: String, vararg params: Class<*>): Method =
        cls.getDeclaredMethod(name, *params).also { it.isAccessible = true }

    private fun hook(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        runCatching { entry.deoptimize(m) }
        entry.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
    }

    private fun bypass(): Boolean = directWrite.get() == true
}
