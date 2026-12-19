// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Spring force interception for the vivo launcher (系统桌面 16.0.0.x, com.bbk.launcher2).
 *
 * Primary target: apptransition.utils.b  — the launcher's own SpringForce used by every
 * VivoSpringAnimation (app open/close, gesture, wallpaper, blur, status bar ...).
 *   - f(F) sets damping ratio
 *   - h(F) sets stiffness (internal natural frequency = sqrt(stiffness))
 *
 * Secondary targets:
 *   - com.android.launcher3.anim.SpringAnimationBuilder#setDampingRatio(F)/setStiffness(F)
 *   - com.android.quickstep.utils.SpringAnimationHelper$SpringForce#setDampingRatio(D)/setStiffness(F)
 */
object CurveHooks {
    private const val T_B = "apptransition.utils.b"
    private const val T_BUILDER = "com.android.launcher3.anim.SpringAnimationBuilder"
    private const val T_HELPER = "com.android.quickstep.utils.SpringAnimationHelper\$SpringForce"

    private val directWrite = ThreadLocal<Boolean>()
    private val pendingDamping = WeakHashMap<Any, Float>()
    private val installed = ConcurrentHashMap.newKeySet<String>()

    fun install(entry: XposedEntry, cl: ClassLoader) {
        // ---- 1) apptransition.utils.b ----
        runCatching {
            val cls = cl.loadClass(T_B)
            val f = method(cls, "f", Float::class.javaPrimitiveType)
            val h = method(cls, "h", Float::class.javaPrimitiveType)

            hook(entry, f) { chain ->
                if (bypass()) return@hook chain.proceed()
                val obj = chain.thisObject ?: return@hook chain.proceed()
                val orig = chain.args.getOrNull(0) as? Float ?: return@hook chain.proceed()
                synchronized(pendingDamping) { pendingDamping[obj] = orig }
                chain.proceed()
            }

            hook(entry, h) { chain ->
                if (bypass()) return@hook chain.proceed()
                val obj = chain.thisObject ?: return@hook chain.proceed()
                val origStiffness = chain.args.getOrNull(0) as? Float ?: return@hook chain.proceed()
                val cfg = entry.config
                if (!cfg.enabled || cfg.strength <= 0f) return@hook chain.proceed()
                val origDamping = synchronized(pendingDamping) { pendingDamping[obj] } ?: 0.5f
                val (z, k) = CurvePresets.blend(origDamping, origStiffness, cfg.spec, cfg.strength, cfg.scale)
                directWrite.set(true)
                try {
                    val r = chain.proceed(arrayOf<Any>(k))
                    // Re-apply blended damping through the original setter, guarded for re-entry.
                    runCatching { f.invoke(obj, z) }
                    return@hook r
                } finally {
                    directWrite.remove()
                }
            }
            entry.logInfo("hooked $T_B.f/h")
        }.onFailure { entry.logError("hook $T_B failed: $it") }

        // ---- 2) SpringAnimationBuilder ----
        runCatching {
            val cls = cl.loadClass(T_BUILDER)
            val setD = method(cls, "setDampingRatio", Float::class.javaPrimitiveType)
            val setS = method(cls, "setStiffness", Float::class.javaPrimitiveType)
            hookBuilderPair(entry, setD, setS, dampingIsDouble = false)
        }.onFailure { entry.logInfo("builder hook skipped: $it") }

        // ---- 3) SpringAnimationHelper$SpringForce ----
        runCatching {
            val cls = cl.loadClass(T_HELPER)
            val setD = method(cls, "setDampingRatio", Double::class.javaPrimitiveType)
            val setS = method(cls, "setStiffness", Float::class.javaPrimitiveType)
            hookBuilderPair(entry, setD, setS, dampingIsDouble = true)
        }.onFailure { entry.logInfo("helper hook skipped: $it") }
    }

    private fun hookBuilderPair(entry: XposedEntry, setD: Method, setS: Method, dampingIsDouble: Boolean) {
        val pending = WeakHashMap<Any, Float>()
        hook(entry, setD) { chain ->
            if (bypass()) return@hook chain.proceed()
            val obj = chain.thisObject ?: return@hook chain.proceed()
            val raw = chain.args.getOrNull(0) ?: return@hook chain.proceed()
            val orig = when (raw) { is Double -> raw.toFloat(); is Float -> raw; else -> return@hook chain.proceed() }
            synchronized(pending) { pending[obj] = orig }
            chain.proceed()
        }
        hook(entry, setS) { chain ->
            if (bypass()) return@hook chain.proceed()
            val obj = chain.thisObject ?: return@hook chain.proceed()
            val origStiffness = chain.args.getOrNull(0) as? Float ?: return@hook chain.proceed()
            val cfg = entry.config
            if (!cfg.enabled || cfg.strength <= 0f) return@hook chain.proceed()
            val origDamping = synchronized(pending) { pending[obj] } ?: 0.5f
            val (z, k) = CurvePresets.blend(origDamping, origStiffness, cfg.spec, cfg.strength, cfg.scale)
            directWrite.set(true)
            try {
                val r = chain.proceed(arrayOf<Any>(k))
                val dz: Any = if (dampingIsDouble) z.toDouble() else z
                runCatching { setD.invoke(obj, dz) }
                return@hook r
            } finally {
                directWrite.remove()
            }
        }
        entry.logInfo("hooked ${setD.declaringClass.name}")
    }

    private fun method(cls: Class<*>, name: String, vararg params: Class<*>): Method =
        cls.getDeclaredMethod(name, *params).also { it.isAccessible = true }

    private fun hook(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        afterHookBuild(entry, m, hooker)
        runCatching { entry.deoptimize(m) }
    }

    private fun afterHookBuild(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        entry.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
        installed.add(m.declaringClass.name + "#" + m.name + m.parameterTypes.joinToString(",") { it.name })
    }

    private fun bypass(): Boolean = directWrite.get() == true
}
