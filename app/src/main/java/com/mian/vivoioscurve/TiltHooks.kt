// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Tilt / genie hooks for the vivo launcher (com.bbk.launcher2).
 *
 * The deformation model is a direct port of ONextBox (LauncherIosGenieMotion +
 * LauncherIosDeformation): three spring rows track the window's live minimisation derived
 * from the scale of the launcher's own crop->screen matrix, and the resulting top/bottom
 * offsets and widths are written as a 4x4 homography.
 *
 * Oplus applies that homography with a native 4x4 call; vivo exposes only
 * setMatrix/scaling + setPosition + setPerspective, so [TiltMath.compose] folds the same
 * homography into the launcher's affine matrix and the hook submits the two halves on the
 * real SurfaceControl.Transaction after p.b0#l runs.
 *
 * Progress comes from the window scale itself (like ONextBox's Input.progress), so both
 * opening and closing animations drive the deformation — no separate spring callback.
 */
object TiltHooks {
    private const val T_B0 = "p.b0"
    private const val T_B0_F = "p.b0\$f"
    private const val T_TXCOMPAT = "com.android.systemui.shared.system.TransactionCompat"
    private const val T_SF_HELPER = "com.android.quickstep.VivoSfAnimaHelper"

    private val reentrant = ThreadLocal<Boolean>()
    private val tilted = java.util.Collections.synchronizedMap(HashMap<String, Boolean>())

    private val ASKIP = arrayOf(
        "Wallpaper", "StatusBar", "NavigationBar", "InputConsumer",
        "ScreenDecor", "Dim Layer", "IconWindow", "FloatingIcon", "Splash",
    )

    /** ONextBox's fixed response times (seconds) at speed = 100. */
    private const val OPEN_RESPONSE = 0.24
    private const val CLOSE_RESPONSE = 0.336
    /** Fallback anchor (icon height / window height) when unknown. */
    private const val ANCHOR = 0.065f

    private class SurfaceState {
        val motion = GenieMotion()
        var smooth = Float.NaN
        var dirAnchor = Float.NaN
        var opening = false
        var lastAt = 0L
    }

    /** Keyed by the surface's name (stable across compat wrappers), not the object identity. */
    private val states = java.util.Collections.synchronizedMap(HashMap<String, SurfaceState>())

    private fun keyOf(sc: Any, name: String?): String =
        name ?: "id:" + System.identityHashCode(sc)

    fun install(entry: XposedEntry, cl: ClassLoader) {
        installTilt(entry, cl)
        installRoute(entry, cl)
    }

    // ---- render point ----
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
            val fG = fCls.getDeclaredField("g").apply { isAccessible = true }   // appToRecentsAnimProgress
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

                    val mat = fD.get(f) as? android.graphics.Matrix ?: return@runCatching
                    val values = FloatArray(9)
                    mat.getValues(values)
                    val crop = fE.get(f) as? android.graphics.Rect ?: return@runCatching
                    val cropArr = floatArrayOf(crop.left.toFloat(), crop.top.toFloat(),
                        crop.right.toFloat(), crop.bottom.toFloat())
                    val bounds = TiltMath.mappedBounds(values, cropArr) ?: return@runCatching
                    val left = bounds[0]; val top = bounds[1]; val w = bounds[2]; val h = bounds[3]

                    val winW = crop.width().toFloat()
                    val winH = crop.height().toFloat()
                    if (winW < 1f || winH < 1f) return@runCatching

                    val scale = (h / winH).coerceIn(0f, 2f)
                    if (!scale.isFinite()) return@runCatching

                    val now = System.nanoTime()
                    val key = keyOf(sc, name)
                    val st = states.getOrPut(key) { SurfaceState() }

                    // Progress comes straight from the launcher's own field g
                    // (TransformParams.appToRecentsAnimProgress, 0 = app shown, 1 = recents/home).
                    // Deriving direction from frame-to-frame scale was unstable: the scale jumps
                    // between frames and flipped opening every other frame, resetting the spring.
                    var progress = runCatching { fG.getFloat(f) }.getOrElse { Float.NaN }
                    if (!progress.isFinite() || progress < 0f || progress > 1f) {
                        progress = ((scale - ANCHOR) / (1f - ANCHOR)).coerceIn(0f, 1f)
                    }
                    progress = progress.coerceIn(0f, 1f)

                    // Smooth the noisy per-frame scale, then flip direction only after the
                    // smoothed progress has moved 0.03 past the last direction anchor.
                    // Flipping on a single-frame comparison reset the spring every odd frame.
                    st.smooth = if (st.smooth.isNaN()) progress else st.smooth * 0.6f + progress * 0.4f
                    if (st.dirAnchor.isNaN()) {
                        st.dirAnchor = st.smooth
                        st.opening = false
                    } else if (st.smooth < st.dirAnchor - 0.03f) {
                        st.opening = true
                        st.dirAnchor = st.smooth
                    } else if (st.smooth > st.dirAnchor + 0.03f) {
                        st.opening = false
                        st.dirAnchor = st.smooth
                    }
                    val opening = st.opening
                    val minimized = (1.0 - progress).toDouble()
                    val remaining = (1f - scale).coerceAtLeast(.20f)
                    val centerX = crop.left + winW * .5f
                    val centerY = crop.top + winH * .5f
                    val objCenterX = left + w * .5f
                    val objCenterY = top + h * .5f
                    val row = ((objCenterY - centerY) * 2.0 / winH / remaining).coerceIn(-1.0, 1.0)
                    val column = ((objCenterX - centerX) * 2.0 / winW / remaining).coerceIn(-1.0, 1.0)
                    val iconWidth = (ANCHOR * winH / winW).toDouble()
                    val iconLeft = ((1.0 + column - iconWidth) * .5).coerceIn(0.0, 1.0)

                    val intensity = ((t.angleDeg / 12f) * (0.9f / t.depthFactor.coerceAtLeast(0.2f)))
                        .coerceIn(0f, 2.5f)
                    val damping = 1.0

                    val preserve = st.lastAt != 0L && now - st.lastAt < 400_000_000L
                    st.lastAt = now
                    val shape = synchronized(st) {
                        st.motion.update(minimized, iconLeft, iconWidth, row, intensity.toDouble(),
                            opening, OPEN_RESPONSE, CLOSE_RESPONSE, damping, now, preserveState = preserve)
                    }?.settleAtFullscreen(minimized)

                    if (Diag.allow("render", 200)) {
                        Diag.log(entry, "render",
                            "l s=%.3f prog=%.2f open=%s row=%.2f col=%.2f shape=%s name=%s".format(
                                scale, progress, opening, row, column,
                                if (shape == null) "null" else "top=%.3f bot=%.3f tw=%.3f bw=%.3f".format(
                                    shape.topOffset, shape.bottomOffset, shape.topWidth, shape.bottomWidth),
                                name))
                    }

                    val out = if (shape != null) TiltMath.compose(values, left, top, w, h, shape) else null
                    reentrant.set(true)
                    try {
                        if (out != null) {
                            setMatrix4.invoke(realTx, sc, out[0], out[3], out[1], out[4])
                            setPos.invoke(realTx, sc, out[2], out[5])
                            setPersp.invoke(realTx, sc, out[6], out[7])
                            synchronized(tilted) { tilted[key] = true }
                            if (Diag.allow("applied", 300)) {
                                Diag.log(entry, "render", "applied t=[%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.5f,%.5f]".format(
                                    out[0], out[3], out[1], out[4], out[2], out[5], out[6], out[7]))
                            }
                        } else {
                            val was = synchronized(tilted) { tilted.remove(key) } != null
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
            Diag.log(entry, "hook", "genie tilt hook ok")
        }.onFailure {
            entry.logError("tilt hook failed: $it")
            Diag.error(entry, "hook", "tilt hook failed: $it")
        }
    }

    // ---- force Java animation route ----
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
