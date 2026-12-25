package com.stremio.mobile.server

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded, in-memory stdout/stderr ring buffer for the streaming server log file.
 *
 * The native server writes its own rotating logs under `configDir/logs/`; this ring only
 * mirrors the newest lines so the UI / diagnostics endpoint can show them without touching
 * disk, and so log growth on a full device cannot take the service down.
 */
class LogRing(private val capacity: Int = 400, private val maxLineLength: Int = 1024) {
    private val lock = ReentrantLock()
    private val lines = ArrayDeque<String>(capacity)

    fun append(line: String) {
        val clean = sanitize(line, maxLineLength)
        lock.withLock {
            lines.addLast(clean)
            while (lines.size > capacity) lines.removeFirst()
        }
    }

    fun snapshot(): List<String> = lock.withLock { lines.toList() }

    fun clear() = lock.withLock { lines.clear() }

    fun tail(n: Int): List<String> = lock.withLock { lines.toList().takeLast(n.coerceAtLeast(0)) }

    companion object {
        private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
        private val CONTROL_CHARS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")

        /** Strips ANSI escapes and control characters, and caps line length. */
        fun sanitize(line: String, maxLineLength: Int = 1024): String {
            var s = ANSI_ESCAPE.replace(line, "")
            s = CONTROL_CHARS.replace(s, "")
            s = s.trimEnd('\r', '\n')
            return if (s.length > maxLineLength) s.take(maxLineLength) + "…" else s
        }
    }
}
