// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * Tilt / perspective hooks for the vivo launcher (com.bbk.launcher2).
 *
 * 1. Progress: apptransition.utils.RectFSpringAnim#o0(boolean) publishes the spring
 *    animation progress (field `y`) into [TiltState]. This is the same spring that drives
 *    the whole app<->home/recents window rect animation.
 * 2. Render: static p.b0#l(TransactionCompat, p.b0$f) is where the launcher writes my
 *    matrix/crop/alpha/corner for an app leash. Right after it, the crop+matrix are read
 *    back, a 3D rotation around the horizontal centre axis is folded into the homography
 *    and re-submitted as setMatrix(4f)+setPosition+setPerspective(2f) on the real
 *    SurfaceControl.Transaction (the 9-float Matrix path drops f6/f7, so we must call the
 *    primitive overloads).
 * 3. Route: VivoSfAnimaHelper#isCanStartSFAnima() is forced to false so the to-home
 *    animation uses the Java RectFSpringAnim path (which goes through p.b0.l every frame)
 *    rather than the pure SF channel the module cannot touch.
 */
object TiltHooks {
    private const val T_SPRING = "apptransition.utils.RectFSpringAnim"
    private const val T_B0 = "p.b0"
    private const val T_B0_F = "p.b0\$f"
    private const val T_TXCOMPAT = "com.android.systemui.shared.system.TransactionCompat"
    private const val T_SF_HELPER = "com.android.quickstep.VivoSfAnimaHelper"
    private const val T_CLIP_HELPER = "com.android.quickstep.gesture.otheractivity.VivoClipAnimationHelper"
    private const val T_TRANSFORM = "com.android.quickstep.gesture.otheractivity.VivoClipAnimationHelper\$TransformParams"

    private val reentrant = ThreadLocal<Boolean>()
    private val tilted = java.util.WeakHashMap<Any, Boolean>()

    private val ASKIP = arrayOf(
        "Wallpaper", "StatusBar", "NavigationBar", "InputConsumer",
        "ScreenDecor", "Dim Layer", "IconWindow", "FloatingIcon", "Splash",
    )

    fun install(entry: XposedEntry, cl: ClassLoader) {
        installProgress(entry, cl)
        installTilt(entry, cl)
        installRoute(entry, cl)
        installOpenProgress(entry, cl)
    }

    // ---- 1) progress source: spring update ----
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
                            if (p.isFinite()) {
                                TiltState.onSpring(System.nanoTime(), p)
                                if (Diag.allow("spring", 150)) {
                                    Diag.log(entry, "spring", "o0 p=%.3f phase=%.3f".format(p, TiltState.phase))
                                }
                            }
                        }
                    }
                }
                result
            }
            entry.logInfo("hooked $T_SPRING.o0")
            Diag.log(entry, "hook", "progress hook ok")
        }.onFailure {
            entry.logInfo("progress hook skipped: $it")
            Diag.error(entry, "hook", "progress hook failed: $it")
        }
    }

    // ---- 1b) open-from-recents progress: TransformParams.springAnimaProgress ----
    private fun installOpenProgress(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val cls = cl.loadClass(T_CLIP_HELPER)
            val params = cl.loadClass(T_TRANSFORM)
            val m = cls.getDeclaredMethod("applyTransform", cl.loadClass("apptransition.p3"), params, java.lang.Boolean.TYPE)
            val progField = params.getDeclaredField("springAnimaProgress").apply { isAccessible = true }
            val rectField = params.getDeclaredField("currentRect").apply { isAccessible = true }
            hook(entry, m) { chain ->
                runCatching {
                    val tp = chain.args.getOrNull(1)
                    if (tp != null && entry.config.tilt.enabled) {
                        val pr = progField.getFloat(tp)
                        if (Diag.allow("open", 200)) {
                            Diag.log(entry, "open", "applyTransform progress=%.3f rect=%s".format(pr, rectField.get(tp)))
                        }
                    }
                }
                chain.proceed()
            }
            entry.logInfo("hooked $T_CLIP_HELPER.applyTransform")
            Diag.log(entry, "hook", "open hook ok")
        }.onFailure {
            entry.logInfo("open hook skipped: $it")
            Diag.log(entry, "hook", "open hook skipped: $it")
        }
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
            val fD = fCls.getDeclaredField("d").apply { isAccessible = true }   // Matrix
            val fE = fCls.getDeclaredField("e").apply { isAccessible = true }   // crop Rect
            val fK = fCls.getDeclaredField("k").apply { isAccessible = true }   // activityType
            val scField = scCompatCls.getDeclaredField("mSurfaceControl").apply { isAccessible = true }
            val txField = txCls.getDeclaredField("mTransaction").apply { isAccessible = true }
            val nameField = runCatching {
                scCls.getDeclaredField("mName").apply { isAccessible = true }
            }.getOrNull()
            val setPersp = txImplCls.getDeclaredMethod(
                "setPerspective", scCls, java.lang.Float.TYPE, java.lang.Float.TYPE)
            val setMatrix4 = txImplCls.getDeclaredMethod(
                "setMatrix", scCls,
                java.lang.Float.TYPE, java.lang.Float.TYPE, java.lang.Float.TYPE, java.lang.Float.TYPE)
            val setPos = txImplCls.getDeclaredMethod(
                "setPosition", scCls, java.lang.Float.TYPE, java.lang.Float.TYPE)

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
                    if (name != null && ASKIP.any { name.contains(it) }) return@runCatching
                    val actType = runCatching { fK.getInt(f) }.getOrDefault(0)
                    if (actType == 2 || actType == 3) return@runCatching
                    val realTx = txField.get(tx) ?: return@runCatching

                    val p = TiltState.fresh()
                    val env = TiltMath.envelope(p)
                    val theta = -Math.toRadians(t.angleDeg.toDouble()).toFloat() * env
                    val values = FloatArray(9)
                    val mat = fD.get(f) as? android.graphics.Matrix ?: return@runCatching
                    mat.getValues(values)
                    val crop = fE.get(f) as? android.graphics.Rect
                    val cropArr = if (crop != null)
                        floatArrayOf(crop.left.toFloat(), crop.top.toFloat(), crop.right.toFloat(), crop.bottom.toFloat())
                    else floatArrayOf(0f, 0f, 2000f, 2000f)

                    if (Diag.allow("render", 150)) {
                        Diag.log(entry, "render",
                            "l p=%.3f env=%.3f th=%.2f crop=%s act=%d name=%s m=[%.3f,%.3f,%.3f,%.3f,%.3f,%.3f]".format(
                                p, env, theta, cropArr.joinToString(",") { "%.0f".format(it) }, actType, name,
                                values[0], values[1], values[2], values[3], values[4], values[5]))
                    }

                    val out = TiltMath.tilt(values, cropArr, theta, t.depthFactor)
                    reentrant.set(true)
                    try {
                        if (out != null) {
                            setMatrix4.invoke(realTx, sc, out[0], out[3], out[1], out[4])
                            setPos.invoke(realTx, sc, out[2], out[5])
                            setPersp.invoke(realTx, sc, out[6], out[7])
                            synchronized(tilted) { tilted[sc] = true }
                            if (Diag.allow("applied", 300)) {
                                Diag.log(entry, "render", "applied mat t=[%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.6f,%.6f]".format(
                                    out[0], out[3], out[1], out[4], out[2], out[5], out[6], out[7]))
                            }
                        } else {
                            // Clear a previously applied tilt so the window never stays warped.
                            val was = synchronized(tilted) { tilted.remove(sc) } != null
                            if (was) {
                                setPersp.invoke(realTx, sc, 0f, 0f)
                                if (Diag.allow("reset", 300)) Diag.log(entry, "render", "perspective reset")
                            }
                        }
                    } finally {
                        reentrant.remove()
                    }
                }
                result
            }
            entry.logInfo("hooked $T_B0.l")
            Diag.log(entry, "hook", "tilt hook ok")
        }.onFailure {
            entry.logError("tilt hook failed: $it")
            Diag.error(entry, "hook", "tilt hook failed: $it")
        }
    }

    // ---- 3) force Java animation route ----
    private fun installRoute(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val cls = cl.loadClass(T_SF_HELPER)
            val m = cls.getDeclaredMethod("isCanStartSFAnima")
            hook(entry, m) { chain ->
                val result = chain.proceed()
                val t = entry.config.tilt
                if (t.enabled && t.forceJavaPath && result == true) {
                    if (Diag.allow("route", 1000)) Diag.log(entry, "route", "isCanStartSFAnima forced false")
                    false
                } else result
            }
            entry.logInfo("hooked $T_SF_HELPER.isCanStartSFAnima")
            Diag.log(entry, "hook", "route hook ok")
        }.onFailure {
            entry.logInfo("route hook skipped: $it")
            Diag.log(entry, "hook", "route hook skipped: $it")
        }
    }

    private fun hook(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        runCatching { entry.deoptimize(m) }
        entry.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
    }
}
