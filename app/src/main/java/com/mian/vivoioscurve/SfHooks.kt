// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * Coverage for the transitions the launcher runs inside SurfaceFlinger.
 *
 * On this ROM (UniRender on) `b.c.f()` returns the SF strategy `b.t0`: the app open/close
 * window springs are packed into `n.p` objects (or a 24-float array) and sent to
 * SurfaceFlinger through `n.n.l(Object)` / `n.n.f(int,boolean,n.l)` / `n.n.e(...)`.
 * Those transitions never touch `p.b0`, so the tilt hook saw only gesture-close frames
 * (every `open=true` entry was missing from the log).
 *
 * Two fixes, both gated by the module config:
 *  1. rewrite the spring parameters of the SF payload with the module curve;
 *  2. when `tilt.forceJavaPath` is on, make `b.c.f()` return the Java strategy `b.j0`
 *     so the open animation runs through the Java surface path and the tilt hook gets
 *     frames for opening too.
 */
object SfHooks {
    private const val T_NN = "n.n"
    private const val T_BC = "b.c"
    private const val T_J0 = "b.j0"

    fun install(entry: XposedEntry, cl: ClassLoader) {
        runCatching {
            val nn = cl.loadClass(T_NN)
            hookAll(entry, nn, "l", 1) { chain ->
                runCatching { rewritePayload(entry, chain.args.getOrNull(0)) }
                chain.proceed()
            }
            hookAll(entry, nn, "f", 3) { chain ->
                runCatching { rewritePayload(entry, chain.args.getOrNull(2)) }
                chain.proceed()
            }
            for (name in arrayOf("i", "k")) {
                hookAll(entry, nn, name, 1) { chain ->
                    runCatching { rewritePayload(entry, chain.args.getOrNull(0)) }
                    chain.proceed()
                }
            }
            hookAll(entry, nn, "e", 10) { chain ->
                runCatching {
                    val arr = chain.args.getOrNull(2) as? FloatArray
                    if (arr != null && arr.size == 24) rewriteArray(entry, arr)
                }
                chain.proceed()
            }
            entry.logInfo("hooked $T_NN sf payloads")
            Diag.log(entry, "hook", "sf payload hook ok")
        }.onFailure {
            entry.logError("sf payload hook failed: $it")
            Diag.log(entry, "hook", "sf payload hook failed: $it")
        }
        runCatching {
            val bc = cl.loadClass(T_BC)
            val f = bc.declaredMethods.firstOrNull { it.name == "f" && it.parameterCount == 0 }
            val j0 = cl.loadClass(T_J0).getDeclaredConstructor().newInstance()
            if (f != null) {
                hook(entry, f) { chain ->
                    val t = entry.config.tilt
                    if (t.enabled && t.forceJavaPath) {
                        if (Diag.allow("route", 800)) Diag.log(entry, "route", "b.c.f -> j0 (java anim)")
                        j0
                    } else chain.proceed()
                }
                entry.logInfo("hooked $T_BC.f")
                Diag.log(entry, "hook", "java route hook ok")
            }
        }.onFailure {
            entry.logInfo("java route skipped: $it")
            Diag.log(entry, "hook", "java route skipped: $it")
        }
    }

    /** Rewrite every spring holder reachable from an SF transition object. */
    private fun rewritePayload(entry: XposedEntry, obj: Any?) {
        if (obj == null) return
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                f.isAccessible = true
                when (f.type) {
                    FloatArray::class.java -> {
                        val arr = runCatching { f.get(obj) as? FloatArray }.getOrNull()
                        if (arr != null && arr.size == 24) rewriteArray(entry, arr)
                    }
                    else -> {
                        val v = runCatching { f.get(obj) }.getOrNull() ?: continue
                        when (v.javaClass.name) {
                            "n.p" -> rewriteSpring(entry, v)
                            "n.j" -> for (g in v.javaClass.declaredFields) {
                                g.isAccessible = true
                                if (g.type.name == "n.p") {
                                    rewriteSpring(entry, runCatching { g.get(v) }.getOrNull())
                                }
                            }
                        }
                    }
                }
            }
            c = c.superclass
        }
    }

    private fun rewriteArray(entry: XposedEntry, arr: FloatArray) {
        val cfg = entry.config
        if (!cfg.enabled || cfg.strength <= 0f) return
        var n = 0
        for (i in 0..5) {
            val od = arr[i]
            val os = arr[6 + i]
            if (!od.isFinite() || !os.isFinite() || os <= 0f) continue
            val (z, k) = CurvePresets.blend(od, os, cfg.spec, cfg.strength, cfg.scale)
            arr[i] = z
            arr[6 + i] = k
            n++
        }
        if (n > 0 && Diag.allow("sf", 400)) {
            Diag.log(entry, "sf", "array 24 rewritten n=$n")
        }
    }

    /** n.p: a=name, b=start, c=end, d=delay, e=damping, f=stiffness, g=minVisi, h=velocity. */
    private fun rewriteSpring(entry: XposedEntry, p: Any?) {
        if (p == null) return
        val cfg = entry.config
        if (!cfg.enabled || cfg.strength <= 0f) return
        val floats = p.javaClass.declaredFields
            .filter { it.type == java.lang.Float.TYPE }.sortedBy { it.name }
        if (floats.size < 4) return
        val fd = floats[2].apply { isAccessible = true }
        val fs = floats[3].apply { isAccessible = true }
        val od = fd.getFloat(p)
        val os = fs.getFloat(p)
        if (!od.isFinite() || !os.isFinite() || os <= 0f) return
        val (z, k) = CurvePresets.blend(od, os, cfg.spec, cfg.strength, cfg.scale)
        fd.setFloat(p, z)
        fs.setFloat(p, k)
        if (Diag.allow("sf", 400)) {
            Diag.log(entry, "sf", "spring ζ %.2f→%.2f k %.0f→%.0f".format(od, z, os, k))
        }
    }

    private fun hookAll(
        entry: XposedEntry, cls: Class<*>, name: String, argc: Int,
        hooker: XposedInterface.Hooker,
    ) {
        for (m in cls.declaredMethods) {
            if (m.name != name || m.parameterCount != argc || !java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
            hook(entry, m, hooker)
        }
    }

    private fun hook(entry: XposedEntry, m: Method, hooker: XposedInterface.Hooker) {
        runCatching { entry.deoptimize(m) }
        entry.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(hooker)
    }
}
