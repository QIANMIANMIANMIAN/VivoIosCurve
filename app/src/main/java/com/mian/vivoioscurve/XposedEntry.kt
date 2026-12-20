// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed API 102 module entry. Injected into the vivo launcher process (com.bbk.launcher2).
 *
 * Hooks the launcher's spring force setters so that every app open/close/gesture spring
 * uses the selected iOS-style (damping ratio, response) curve.
 */
class XposedEntry : XposedModule() {

    private val installed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile
    var config: Prefs.Config = Prefs.Config(false, CurvePresets.IOS26.spec, 1f, 1f)
        private set

    private var classLoader: ClassLoader? = null

    private var appContext: android.content.Context? = null
    private var lastClearSeq: Int = 0

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollTask = object : Runnable {
        override fun run() {
            refreshConfig()
            pollHandler.postDelayed(this, 600L)
        }
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != LAUNCHER_PACKAGE) return
        classLoader = param.defaultClassLoader
        appContext = findAppContext()
        logInfo("loaded in ${param.packageName} first=${param.isFirstPackage}")
        Diag.log(this, "entry", "loaded in ${param.packageName} api=${apiVersion}")
        refreshConfig()
        installHooks(param.defaultClassLoader)
        if (started.compareAndSet(false, true)) {
            pollHandler.post(pollTask)
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != LAUNCHER_PACKAGE) return
        if (appContext == null) appContext = findAppContext()
        if (!installed.get()) installHooks(param.classLoader)
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
    }

    /** Best effort: get the launcher's Application context for sending broadcasts. */
    private fun findAppContext(): android.content.Context? {
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val cur = at.getDeclaredMethod("currentActivityThread").invoke(null) ?: return@runCatching
            val m = at.getDeclaredMethod("getApplication")
            m.isAccessible = true
            val app = m.invoke(cur) as? android.app.Application
            if (app != null) return app.applicationContext
        }
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val m = at.getDeclaredMethod("currentApplication")
            val app = m.invoke(null) as? android.app.Application
            if (app != null) return app.applicationContext
        }
        return null
    }

    private fun refreshConfig() {
        if (appContext == null) appContext = findAppContext()
        runCatching {
            val prefs: SharedPreferences? = getRemotePreferences(Prefs.REMOTE_GROUP)
            val cfg = Prefs.fromRemote(prefs)
            if (cfg != config) {
                logInfo("config $config -> $cfg")
                Diag.log(this, "config", "cfg tilt=${cfg.tilt}")
            }
            config = cfg
            runCatching {
                Diag.enabled = prefs?.getBoolean(Prefs.KEY_DIAG_ENABLED, true) ?: true
                val clearSeq = prefs?.getInt(Prefs.KEY_DIAG_CLEAR, 0) ?: 0
                if (clearSeq != lastClearSeq) {
                    lastClearSeq = clearSeq
                    Diag.clear()
                    Diag.log(this, "diag", "log cleared (seq=$clearSeq)")
                }
            }
            Diag.flush(appContext)
        }
    }

    private fun installHooks(cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching { CurveHooks.install(this, cl) }
            .onSuccess { logInfo("curve hooks installed") }
            .onFailure { logError("curve hooks failed: $it") }
        runCatching { TiltHooks.install(this, cl) }
            .onSuccess { logInfo("tilt hooks installed") }
            .onFailure { logError("tilt hooks failed: $it") }
        runCatching { SfHooks.install(this, cl) }
            .onSuccess { logInfo("sf hooks installed") }
            .onFailure { logError("sf hooks failed: $it") }
    }

    internal fun logInfo(msg: String) {
        runCatching { log(4, TAG, msg) }
    }

    internal fun logError(msg: String) {
        runCatching { log(6, TAG, msg) }
    }

    internal fun rawLog(priority: Int, tag: String, msg: String) {
        runCatching { log(priority, tag, msg) }
    }

    companion object {
        const val TAG = "VivoIosCurve"
        const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
    }
}
