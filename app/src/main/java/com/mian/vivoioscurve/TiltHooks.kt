// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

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

    /** Fallback anchor (icon height / window height) when unknown. */
    private const val ANCHOR = 0.065f

    /**
     * One live transition. Mirrors FlexMotion's Slot minus the parts vivo does not have:
     *  - startedAt: monotonic start of the animation (used by the spring clock)
     *  - motion: the SpringMotion for this transition (opening/closing, damping, response)
     *  - from: previous tilt gain/pose for a short blend when the animation is interrupted
     *  - grid: icon position weight (0 = centre, 1 = corner), retimes the return
     */
    private class SurfaceState {
        var motion: SpringMotion? = null
        var startedAt = 0L
        var lastProgress = -1f
        var opening = true
        var lastAt = 0L
        var grid = 0f
        var fromGain = 0f
        var blendStart = 0L
        var lastGain = 0f
        var idleFrames = 0
    }

    /** Keyed by the surface's name (stable across compat wrappers), not the object identity. */
    private val states = java.util.Collections.synchronizedMap(HashMap<String, SurfaceState>())

    /**
     * Surface names look like "Surface(name=Task=3145)/@0x741539d_pkg_transition-leash".
     * Keep the pointer: within one animation it is constant, and it is what separates two
     * live leash instances of the same task. Without it the old and new leash shared one
     * state and their scales overwrote each other (0.90 -> 0.38 -> 0.93 -> 0.12).
     */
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
            val fC = fCls.getDeclaredField("c").apply { isAccessible = true }   // corner radius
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
            val setCorner = runCatching {
                txImplCls.getDeclaredMethod(
                    "setCornerRadius", scCls, java.lang.Float.TYPE, java.lang.Boolean.TYPE)
            }.getOrNull()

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

                    // ---- FlexMotion-style spring clock (native/flex.cpp) ----
                    // Instead of trusting a single noisy field, the animation is timed from
                    // its first frame and evaluated analytically. Opening and closing both
                    // get a real tilt curve (peak then settle), which ONextBox's model
                    // could not do on the opening side.
                    val gRaw = runCatching { fG.getFloat(f) }.getOrElse { Float.NaN }
                    val scaleProgress = ((scale - ANCHOR) / (1f - ANCHOR)).coerceIn(0f, 1f)
                    val minimizedF = 1f - scaleProgress

                    // grid: how far from the screen centre the icon is (0 centre, 1 corner)
                    // FlexMotion: gx = min(1, 2|dx|/w), gy = min(1, 2|dy|/h)
                    val gx = minOf(1f, 2f * kotlin.math.abs(left + w * .5f - (crop.left + winW * .5f)) / winW)
                    val gy = minOf(1f, 2f * kotlin.math.abs(top + h * .5f - (crop.top + winH * .5f)) / winH)
                    val gridNow = (0.7f * maxOf(gx, gy) + 0.3f * kotlin.math.sqrt(0.5f * (gx * gx + gy * gy)))
                        .coerceIn(0f, 1f)

                    // Fallback damping/response when the launcher's own spring values are
                    // unavailable: same defaults as the module's own curve config.
                    val springDamping = entry.config.spec.dampingRatio.coerceIn(.2f, 1.6f)
                    val springResponse = entry.config.spec.response.coerceIn(.05f, 1.2f)

                    val idle = st.lastAt != 0L && now - st.lastAt > 700_000_000L
                    if (idle) {
                        st.motion = null
                        st.lastGain = 0f
                        st.fromGain = 0f
                    }
                    val hasPrev = st.lastProgress >= 0f
                    val gap = st.lastAt != 0L && now - st.lastAt > 90_000_000L
                    val delta = if (hasPrev) scaleProgress - st.lastProgress else 0f
                    val movingUp = delta > .02f
                    val movingDown = delta < -.02f
                    val cur = st.motion
                    val directionFlipped = cur != null && !cur.isDone(now) &&
                        ((movingUp && !cur.opening) || (movingDown && cur.opening))

                    if (cur == null) {
                        // First frame of a new transition. When we have a previous frame the
                        // scale movement tells the direction (opening grows, closing shrinks);
                        // otherwise fall back to where the window started.
                        val opening = if (hasPrev && !gap) scaleProgress > st.lastProgress
                            else scaleProgress < 0.5f
                        st.motion = SpringMotion(
                            opening = opening, damping = springDamping, response = springResponse,
                            grid = gridNow, pace = t.pace, startNs = now,
                        )
                        st.opening = opening
                        st.startedAt = now
                    } else if (gap || directionFlipped) {
                        val flipping = directionFlipped
                        st.fromGain = if (flipping) st.lastGain else 0f
                        st.blendStart = if (flipping) now else 0L
                        val opening = if (flipping) movingUp else (if (gap) scaleProgress < 0.5f else cur.opening)
                        st.motion = SpringMotion(
                            opening = opening, damping = springDamping, response = springResponse,
                            grid = gridNow, pace = t.pace, startNs = now,
                        )
                        st.opening = opening
                        st.startedAt = now
                    }
                    st.lastProgress = scaleProgress
                    st.lastAt = now
                    val motion = st.motion!!

                    // evaluate the tilt curve for this frame
                    val tSec = (now - motion.startNs) * 1e-9f
                    val clock = motion.gridClock(tSec)
                    val phase = SpringClock.progress(clock, motion.damping, motion.response)
                    var gain = motion.turn(clock, phase)
                    gain = gain.coerceIn(-1.2f, 1.2f)

                    // blend from previous pose on interruption (FlexMotion's 85ms blendStart)
                    if (st.blendStart != 0L) {
                        val u = ((now - st.blendStart) * 1e-9f / .085f).coerceIn(0f, 1f)
                        val k = (1f - u) * (1f - u) * (1f + 2f * u)
                        gain = gain + (st.fromGain - gain) * k
                        if (u >= 1f) st.blendStart = 0L
                    }
                    st.lastGain = gain
                    val opening = motion.opening
                    val progress = phase
                    val minimized = (1.0 - phase).toDouble()

                    val intensity = ((t.angleDeg / 12f) * (0.9f / t.depthFactor.coerceAtLeast(0.2f)))
                        .coerceIn(0f, 1.6f)

                    // ---- geometry: ONextBox's genie homography, driven by the clock ----
                    // The three "rows" are no longer integrated springs (that is why the
                    // opening side died out). They are the same analytic spring clock
                    // sampled with slightly different responses, so the top/bottom lag
                    // still appears mid-transition and naturally returns to 0 at both ends.
                    val remaining = (1f - scale).coerceAtLeast(.20f)
                    val centerX = crop.left + winW * .5f
                    val centerY = crop.top + winH * .5f
                    val objCenterX = left + w * .5f
                    val objCenterY = top + h * .5f
                    val row = ((objCenterY - centerY) * 2.0 / winH / remaining).coerceIn(-1.0, 1.0).toFloat()
                    val column = ((objCenterX - centerX) * 2.0 / winW / remaining).coerceIn(-1.0, 1.0).toFloat()
                    val iconWidth = (ANCHOR * winH / winW).toFloat()
                    val iconLeft = ((1.0 + column - iconWidth) * .5).coerceIn(0.0, 1.0).toFloat()

                    val shape = synchronized(st) {
                        genieShape(motion, now, row, iconLeft, intensity, gain)
                    }

                    if (Diag.allow("frame", 60)) {
                        Diag.log(entry, "f", "f g=%.2f gain=%+.3f phase=%.2f open=%s grid=%.2f row=%+.2f col=%+.2f shape=%s".format(
                            gRaw, gain, phase, opening, gridNow, row, column,
                            if (shape == null) "null" else "%.3f/%.3f/%.3f/%.3f".format(
                                shape.topOffset, shape.bottomOffset, shape.topWidth, shape.bottomWidth)))
                    }
                    if (Diag.allow("render", 200)) {
                        Diag.log(entry, "render",
                            "l g=%.2f s=%.3f prog=%.2f open=%s gain=%+.2f grid=%.2f shape=%s name=%s".format(
                                gRaw, scale, progress, opening, gain, gridNow,
                                if (shape == null) "null" else "top=%.3f bot=%.3f tw=%.3f bw=%.3f".format(
                                    shape.topOffset, shape.bottomOffset, shape.topWidth, shape.bottomWidth),
                                name))
                    }

                    // ONextBox droplet corners: while the window is deformed, its corner radius
                    // grows toward half the shorter side.
                    val nativeRadius = runCatching { fC.getFloat(f) }.getOrElse { -1f }
                    val droplet = if (shape != null) GenieShape.droplet(progress, opening) else 0f
                    val cornerRadius = if (setCorner != null && droplet > 0f && nativeRadius >= 0f) {
                        val limit = minOf(w, h) * .5f
                        val base = nativeRadius.coerceIn(0f, limit)
                        base + (limit - base) * droplet.coerceIn(0f, 1f)
                    } else Float.NaN

                    val out = if (shape != null) TiltMath.compose(values, left, top, w, h, shape) else null
                    reentrant.set(true)
                    try {
                        if (out != null) {
                            setMatrix4.invoke(realTx, sc, out[0], out[3], out[1], out[4])
                            setPos.invoke(realTx, sc, out[2], out[5])
                            setPersp.invoke(realTx, sc, out[6], out[7])
                            if (cornerRadius.isFinite()) setCorner!!.invoke(realTx, sc, cornerRadius, true)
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
                }.onFailure { e ->
                    if (Diag.allow("err", 1000)) {
                        Diag.log(entry, "err", "tilt frame failed: " + e.toString(), 6)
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

    /**
     * ONextBox's genie deformation, but driven by the FlexMotion spring clock instead of
     * an integrated state machine. The three rows are the same analytic spring sampled
     * with slightly different response times, so the top/bottom lag appears mid-transition
     * on BOTH opening and closing, and vanishes exactly at the ends (shape -> null).
     */
    private fun genieShape(
        motion: SpringMotion, now: Long, row: Float, iconLeft: Float, intensity: Float,
        gain: Float,
    ): GenieShape? {
        if (intensity <= 0f) return null
        val amp = kotlin.math.abs(gain).coerceIn(0f, 1.2f)
        if (amp < .0005f) return null
        val sign = if (gain < 0f) -1f else 1f
        val t = ((now - motion.startNs) * 1e-9f).coerceAtLeast(0f)
        val clock = motion.gridClock(t)
        val main = SpringClock.progress(clock, motion.damping, motion.response)
        val open = motion.opening
        val b = if (open) 1f - main else main
        val amount = row.coerceIn(-1f, 1f).let { if (it < 0f) .75f * it else it }
        val dir = if (open) -1f else 1f
        // A base stagger keeps the deformation visible even when the icon sits at the
        // vertical centre (row = 0 would otherwise make all three rows identical and
        // shape = null, which is what the log showed: gain 0.96 but shape=null).
        val rows = FloatArray(3) { index ->
            val r = index * .5f
            val w = if (amount >= 0f) kotlin.math.sqrt(r) else 1f - kotlin.math.sqrt(1f - r)
            val relative = 1f + .5f * amount * dir * (1f - 2f * w) + (index - 1) * .22f * dir
            val rel = relative.coerceIn(.3f, 3f)
            val pi = SpringClock.progress(clock, motion.damping,
                (motion.response * rel).coerceIn(.02f, 2f))
            if (open) 1f - pi else pi
        }
        val icon = (ANCHOR / .4f).coerceIn(.05f, .95f)
        val scl = (1f - b + b * icon) / (1f - b + b * icon * .4f)
        val pivot = (iconLeft.coerceIn(0f, 1f) - .5f) * .6f
        val centerOffset = pivot * (rows[1] - b)
        val topOff = sign * intensity * amp * .3f * scl * (rows[0] - b)
        val botOff = -sign * intensity * amp * .3f * scl * (rows[2] - b)
        val topX = sign * intensity * amp * (centerOffset + scl * pivot * (rows[0] - rows[1]))
        val botX = sign * intensity * amp * (centerOffset + scl * pivot * (rows[2] - rows[1]))
        if (maxOf(kotlin.math.abs(topOff), kotlin.math.abs(botOff),
                kotlin.math.abs(topX), kotlin.math.abs(botX)) < .00002f) return null
        return GenieShape(
            topOffset = topOff,
            bottomOffset = botOff,
            topWidth = (1f - 2f * topOff).coerceAtLeast(.2f),
            bottomWidth = (1f + 2f * botOff).coerceAtLeast(.2f),
            topCenter = .5f + topX,
            bottomCenter = .5f + botX,
        )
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
