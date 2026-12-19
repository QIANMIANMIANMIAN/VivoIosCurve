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
        logInfo("loaded in ${param.packageName} first=${param.isFirstPackage}")
        refreshConfig()
        installHooks(param.defaultClassLoader)
        if (started.compareAndSet(false, true)) {
            pollHandler.post(pollTask)
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != LAUNCHER_PACKAGE) return
        if (!installed.get()) installHooks(param.classLoader)
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
    }

    private fun refreshConfig() {
        runCatching {
            val prefs: SharedPreferences? = getRemotePreferences(Prefs.REMOTE_GROUP)
            val cfg = Prefs.fromRemote(prefs)
            if (cfg.enabled != config.enabled || cfg.spec != config.spec ||
                cfg.strength != config.strength || cfg.scale != config.scale) {
                logInfo("config ${config.enabled}->${cfg.enabled} spec=${cfg.spec} strength=${cfg.strength} scale=${cfg.scale}")
            }
            config = cfg
        }
    }

    private fun installHooks(cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching { CurveHooks.install(this, cl) }
            .onSuccess { logInfo("hooks installed") }
            .onFailure { logError("install failed: $it") }
    }

    internal fun logInfo(msg: String) {
        runCatching { log(4, TAG, msg) }
    }

    internal fun logError(msg: String) {
        runCatching { log(6, TAG, msg) }
    }

    companion object {
        const val TAG = "VivoIosCurve"
        const val LAUNCHER_PACKAGE = "com.bbk.launcher2"
    }
}
