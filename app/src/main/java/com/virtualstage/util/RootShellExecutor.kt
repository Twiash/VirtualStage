package com.virtualstage.util

import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class ShellExecResult(
    val exitCode: Int,
    val output: List<String>,
    val timedOut: Boolean = false,
    val completedCleanly: Boolean = false
)

internal class RootShellExecutor {
    companion object {
        private const val TAG = "VirtualStage-SU"
        val default: RootShellExecutor by lazy { RootShellExecutor() }
    }

    private val lock = Any()
    private val pool = ArrayDeque<PersistentSession>()
    private val seq = AtomicInteger(0)
    private val random = SecureRandom()

    fun executeCommand(cmd: String, timeoutSeconds: Long = 5): Boolean {
        val res = runCommand(cmd, timeoutSeconds)
        return res.completedCleanly && !res.timedOut && res.exitCode == 0
    }

    fun executeShellWithOutput(cmd: String, timeoutSeconds: Long = 5): List<String> {
        val res = runCommand(cmd, timeoutSeconds)
        return if (res.completedCleanly && !res.timedOut) res.output else emptyList()
    }

    private fun runCommand(cmd: String, timeoutSeconds: Long): ShellExecResult {
        if (com.virtualstage.BuildConfig.SHIZUKU_ONLY) return ShellExecResult(-1, emptyList())
        var session = borrow()
        for (attempt in 0..1) {
            if (session == null) return ShellExecResult(-1, emptyList())
            val res = session.exec(cmd, timeoutSeconds)
            if (res.completedCleanly && !res.timedOut) {
                giveBack(session)
                return res
            }
            session.close()
            if (attempt == 0 && !res.timedOut) {
                session = borrow()
            } else {
                return res
            }
        }
        return ShellExecResult(-1, emptyList())
    }

    private fun borrow(): PersistentSession? {
        synchronized(lock) {
            while (pool.isNotEmpty()) {
                val s = pool.removeLast()
                if (s.isAlive()) return s
                s.close()
            }
        }
        return try {
            PersistentSession()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start root shell", t)
            null
        }
    }

    private fun giveBack(s: PersistentSession) {
        if (!s.isAlive()) {
            s.close()
            return
        }
        synchronized(lock) {
            if (pool.size < 2) {
                pool.addLast(s)
            } else {
                s.close()
            }
        }
    }

    private inner class PersistentSession {
        private val process = ProcessBuilder("su").redirectErrorStream(true).start()
        private val writer = BufferedWriter(OutputStreamWriter(process.outputStream))
        private val reader = BufferedReader(InputStreamReader(process.inputStream))
        private val closed = AtomicBoolean(false)

        fun isAlive(): Boolean = !closed.get() && process.isAlive

        @Synchronized
        fun exec(cmd: String, timeoutSeconds: Long): ShellExecResult {
            if (!isAlive()) return ShellExecResult(-1, emptyList())
            val nonce = java.lang.Long.toHexString(random.nextLong())
            val marker = "__PS_END_${seq.incrementAndGet()}_${nonce}__"
            val wrapped = "( $cmd ); printf '\\n%s:%d\\n' '$marker' \$?\n"

            val lines = ArrayList<String>()
            val future = CompletableFuture.supplyAsync {
                writer.write(wrapped)
                writer.flush()
                var code = -1
                while (true) {
                    val line = reader.readLine() ?: return@supplyAsync ShellExecResult(-1, lines, completedCleanly = false)
                    val idx = line.indexOf("$marker:")
                    if (idx >= 0) {
                        if (idx > 0) lines.add(line.substring(0, idx))
                        code = line.substring(idx + marker.length + 1).trim().toIntOrNull() ?: -1
                        return@supplyAsync ShellExecResult(code, lines, completedCleanly = true)
                    }
                    lines.add(line)
                }
                @Suppress("UNREACHABLE_CODE")
                ShellExecResult(-1, lines)
            }

            return try {
                future.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                future.cancel(true)
                ShellExecResult(-1, lines, timedOut = true, completedCleanly = false)
            }
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { writer.close() }
                runCatching { reader.close() }
                runCatching { process.destroyForcibly() }
            }
        }
    }
}
