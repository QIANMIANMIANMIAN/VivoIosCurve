// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * Tilt / perspective hooks for the vivo launcher (com.bbk.launcher2).
 *
 * 1. Progress source: apptransition.utils.RectFSpringAnim#o0(boolean) publishes the
 *    current spring progress (field `y`) into [TiltState].
 * 2. Render point: p.b0#l(TransactionCompat, p.b0$f) is where the launcher's Java
 *    animation path applies matrix/crop/alpha/corner to an app leash. After it runs we
 *    append SurfaceControl.Transaction#setPerspective(sc, 0, py) so the window becomes
 *    a trapezoid — a 3D tilt around the horizontal axis while it springs back.
 * 3. Route: VivoSfAnimaHelper#isCanStartSFAnima() is forced to false so the launcher
 *    uses its Java RectFSpringAnim path (sends per-frame transactions through p.b0.l)
 *    instead of the SF parcel channel, which Java cannot touch.
 */
object TiltHooks {
    private const val T_SPRING = "apptransition.utils.RectFSpringAnim"
    private const val T_B0 = "p.b0"
    private const val T_B0_F = "p.b0\$f"
    private const val T_TXCOMPAT = "com.android.systemui.shared.system.TransactionCompat"
    private const val T_SF_HELPER = "com.android.quickstep.VivoSfAnimaHelper"

    private val reentrant = ThreadLocal<Boolean>()

    private val ASKIP = arrayOf(
        "Wallpaper", "StatusBar", "NavigationBar", "InputConsumer",
        "ScreenDecor", "Dim Layer", "IconWindow", "FloatingIcon", "Splash",
    )

    fun install(entry: XposedEntry, cl: ClassLoader) {
        installProgress(entry, cl)
        installTilt(entry, cl)
        installRoute(entry, cl)
    }

    // ---- 1) progress source ----
    private fun installProgress(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val cls = cl.loadClass(T_SPRING)
            val o0 = cls.getDeclaredMethod("o0", java.lang.Boolean.TYPE)
            val yField = cls.getDeclaredField("y").apply { isAccessible = true }
            hook(entry, o0) { chain ->
                val result = chain.proceed()
                runCatching {
                    val t = entry.config.tilt
                    if (t.enabled && reentrant.get() != true) {
                        val obj = chain.thisObject
                        if (obj != null) {
                            val p = yField.getFloat(obj)
                            if (p.isFinite()) TiltState.set(p)
                        }
                    }
                }
                result
            }
            entry.logInfo("hooked $T_SPRING.o0")
        }.onFailure { entry.logInfo("progress hook skipped: $it") }
    }

    // ---- 2) render point ----
    private fun installTilt(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val b0 = cl.loadClass(T_B0)
            val fCls = cl.loadClass(T_B0_F)
            val txCls = cl.loadClass(T_TXCOMPAT)
            val scCompatCls = cl.loadClass("com.android.systemui.shared.system.SurfaceControlCompat")
            val scCls = Class.forName("android.view.SurfaceControl")
            val txImplCls = Class.forName("android.view.SurfaceControl\$Transaction")

            val l = b0.getDeclaredMethod("l", txCls, fCls)
            val fA = fCls.getDeclaredField("a").apply { isAccessible = true }
            val fK = fCls.getDeclaredField("k").apply { isAccessible = true }   // activityType
            val scField = scCompatCls.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
            val txField = txCls.getDeclaredField("mTransaction").apply { isAccessible = true }
            val nameField = runCatching {
                scCls.getDeclaredField("mName").apply { isAccessible = true }
            }.getOrNull()
            val setPersp = txImplCls.getDeclaredMethod(
                "setPerspective", scCls, java.lang.Float.TYPE, java.lang.Float.TYPE)

            val lastPy = FloatArray(1)

            hook(entry, l) { chain ->
                val result = chain.proceed()
                runCatching {
                    val t = entry.config.tilt
                    if (!t.enabled || reentrant.get() == true) return@runCatching
                    val tx = chain.args.getOrNull(0) ?: return@runCatching
                    val f = chain.args.getOrNull(1) ?: return@runCatching
                    val compat = fA.get(f) ?: return@runCatching
                    val sc = scField.get(compat) ?: return@runCatching
                    val name = nameField?.get(sc) as? String
                    // Skip launcher chrome and system bars; app leashes are named
                    // "Task=…", "AppWindow", "animation-leash of …" etc.
                    if (name != null && ASKIP.any { name.contains(it) }) return@runCatching
                    // Fallback when mName is unavailable (hidden API): activityType 2/3
                    // are wallpaper / system-bar targets.
                    val actType = runCatching { fK.getInt(f) }.getOrDefault(0)
                    if (actType == 2 || actType == 3) return@runCatching
                    val py = TiltMath.perspective(TiltState.fresh(), t.angleDeg, t.depth)
                    if (py == 0f && lastPy[0] == 0f) return@runCatching
                    val realTx = txField.get(tx) ?: return@runCatching
                    reentrant.set(true)
                    try {
                        setPersp.invoke(realTx, sc, 0f, py)
                        lastPy[0] = py
                    } finally {
                        reentrant.remove()
                    }
                }
                result
            }
            entry.logInfo("hooked $T_B0.l")
        }.onFailure { entry.logError("tilt hook failed: $it") }
    }

    // ---- 3) force Java animation route ----
    private fun installRoute(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val cls = cl.loadClass(T_SF_HELPER)
            val m = cls.getDeclaredMethod("isCanStartSFAnima")
            hook(entry, m) { chain ->
                val result = chain.proceed()
                val t = entry.config.tilt
                if (t.enabled && t.forceJavaPath && result == true) false else result
            }
            entry.logInfo("hooked $T_SF_HELPER.isCanStartSFAnima")
        }.onFailure { entry.logInfo("route hook skipped: $it") }
    }

    private fun hook(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        runCatching { entry.deoptimize(m) }
        entry.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
    }
}
