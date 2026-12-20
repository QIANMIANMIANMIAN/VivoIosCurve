// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * On-device diagnostic log for the launcher process.
 *
 * Lines are buffered in a ring buffer and periodically broadcast (explicitly targeted at
 * the module package, action com.mian.vivoioscurve.LOG) because remote preferences are
 * read-only on the hooked side. Each line carries a monotonic sequence number, and the
 * whole ring is re-sent every poll, so nothing is lost if the module app was not running
 * yet: DiagReceiver only appends lines whose seq is newer than the last one it saw.
 * Everything also goes to the normal Xposed log under tag "VivoIosCurve/<tag>".
 */
object Diag {
    const val ACTION_LOG = "com.mian.vivoioscurve.LOG"
    const val MODULE_PACKAGE = "com.mian.vivoioscurve"
    const val EXTRA_LINES = "lines"
    const val TAG = "VivoIosCurve"
    /** Build stamp, shown in every logged line so the device can tell which build runs. */
    const val BUILD = "b7-genie"
    private const val MAX_QUEUE = 300

    private val lock = Any()
    private val queue = ArrayDeque<String>()
    private val lastAt = HashMap<String, Long>()
    private var seq = 0
    private var flushedSeq = 0

    /** Identifies this launcher process so the receiver can tell restarts apart. */
    private val sessionId: String = System.currentTimeMillis().toString(36)

    @Volatile var enabled: Boolean = true

    fun clear() {
        synchronized(lock) { queue.clear(); lastAt.clear() }
    }

    /** Rate limit per key; returns true when this event should be logged. */
    fun allow(key: String, intervalMs: Long): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val last = lastAt[key] ?: 0L
            if (now - last < intervalMs) return false
            lastAt[key] = now
            return true
        }
    }

    fun log(entry: XposedEntry, tag: String, msg: String, priority: Int = 4) {
        runCatching { entry.rawLog(priority, "$TAG/$tag", msg) }
        // Also emit to logcat so `logcat -s VivoIosCurve` works on the launcher process.
        runCatching {
            val line = "[$BUILD][$tag] $msg"
            when (priority) {
                6, 7 -> Log.e(TAG, line)
                5 -> Log.w(TAG, line)
                else -> Log.i(TAG, line)
            }
        }
        if (!enabled) return
        val t = System.currentTimeMillis()
        synchronized(lock) {
            seq++
            val line = "$seq|%tT.%tL [$BUILD][%s] %s".format(t, t, tag, msg)
            queue.addLast(line)
            while (queue.size > MAX_QUEUE) queue.removeFirst()
        }
    }

    fun error(entry: XposedEntry, tag: String, msg: String) = log(entry, tag, msg, 6)

    /**
     * Called from the launcher main-thread poll loop; re-broadcasts the ring to the module app
     * AND appends it to the launcher's own filesDir/diag.log.
     *
     * The file channel matters: broadcasting from a platform app to our module package can be
     * blocked, and LSPosed's own module log file is often empty. The launcher's private dir is
     * readable with root (`su -c cat /data/user/0/com.bbk.launcher2/files/diag.log`), which
     * gives a reliable way to see whether the module actually ran.
     */
    fun flush(ctx: Context?) {
        if (ctx == null) return
        val batch = synchronized(lock) {
            if (queue.isEmpty() || seq == flushedSeq) return
            flushedSeq = seq
            ArrayList(queue)
        }
        val session = sessionId
        runCatching {
            val f = java.io.File(ctx.filesDir, "diag.log")
            if (f.length() > MAX_FILE) {
                val kept = f.readLines().takeLast(KEEP_LINES)
                f.writeText(kept.joinToString("\n") + "\n")
            }
            f.appendText(batch.joinToString("\n") + "\n")
        }.onFailure {
            runCatching { Log.e(TAG, "diag file write failed: $it") }
        }
        val lines = batch.map { "$session|$it" }.joinToString("\n")
        runCatching {
            // Explicit component: Android 8+ blocks implicit manifest broadcasts,
            // and setPackage() alone is still an implicit broadcast.
            val i = Intent(ACTION_LOG)
            i.component = ComponentName(MODULE_PACKAGE, "$MODULE_PACKAGE.DiagReceiver")
            i.putExtra(EXTRA_LINES, lines)
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            ctx.sendBroadcast(i)
        }.onFailure {
            runCatching { Log.e(TAG, "diag broadcast failed: $it") }
        }
    }

    private const val MAX_FILE = 256 * 1024L
    private const val KEEP_LINES = 1000
}
