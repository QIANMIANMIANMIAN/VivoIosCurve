// SPDX-License-Identifier: GPL-3.0-or-later
package com.mian.vivoioscurve

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Receives diagnostic lines broadcast by the hooked launcher process and appends them to
 * filesDir/diag.log. Lines carry a sequence number; already-seen ones are ignored, so the
 * launcher can safely re-send its whole ring buffer on every poll.
 */
class DiagReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Diag.ACTION_LOG) return
        val payload = intent.getStringExtra(Diag.EXTRA_LINES) ?: return
        runCatching {
            val f = File(context.filesDir, "diag.log")
            val stateFile = File(context.filesDir, "diag.seq")
            val state = runCatching { stateFile.readText().trim() }.getOrDefault("")
            var lastSession = state.substringBefore(':')
            var lastSeq = state.substringAfter(':', "0").toIntOrNull() ?: 0
            var session = lastSession
            val fresh = ArrayList<String>()
            for (line in payload.lineSequence()) {
                val p1 = line.indexOf('|')
                if (p1 <= 0) continue
                val p2 = line.indexOf('|', p1 + 1)
                if (p2 <= 0) continue
                val s = line.substring(p1 + 1, p2).toIntOrNull() ?: continue
                val sid = line.substring(0, p1)
                if (sid != session) {
                    // A new launcher process started: accept its lines from the beginning.
                    session = sid
                    lastSeq = 0
                }
                if (s > lastSeq) {
                    lastSeq = s
                    fresh.add(line.substring(p2 + 1))
                }
            }
            if (fresh.isEmpty()) return
            if (f.length() > MAX_BYTES) {
                val kept = f.readLines().takeLast(KEEP_LINES)
                f.writeText(kept.joinToString("\n") + "\n")
            }
            f.appendText(fresh.joinToString("\n") + "\n")
            stateFile.writeText("$session:$lastSeq")
        }
    }

    companion object {
        const val MAX_BYTES = 256 * 1024L
        const val KEEP_LINES = 1000
    }
}
