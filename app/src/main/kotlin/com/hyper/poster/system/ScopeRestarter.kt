package com.hyper.poster.system

import android.util.Log
import com.hyper.poster.HyperPosterEngineHub
import com.hyper.poster.XposedStatusHolder
import com.hyper.poster.ipc.HyperPosterContract
import java.util.concurrent.TimeUnit

/**
 * In-app quick scope restart helper powered by Root (`su`) and LSPosed `runningTargets`.
 *
 * Adapted from HyperMusicCover's scope restart design:
 *  - Prefers live PIDs reported by LSPosed's `XposedService.runningTargets` (exact active targets,
 *    sub-processes included).
 *  - Falls back to `META-INF/xposed/scope.list` and kills process trees (`^<pkg>($|:)`) so
 *    sub-processes such as `com.miui.aod:keyguardeditor` are restarted too.
 *  - Always puts `com.android.systemui` last in a single `su` command so SystemUI dying never
 *    interrupts restarting the remaining targets, and Root managers only show one grant event.
 */
object ScopeRestarter {
    private const val TAG = "HyperPoster-Restart"
    private const val SU_TIMEOUT_SECONDS = 8L

    enum class Target {
        ALL_SCOPE,
        SYSTEM_UI,
        MI_WALLPAPER,
        MIUI_AOD,
    }

    data class RestartResult(
        val success: Boolean,
        val label: String,
    )

    fun restart(target: Target): RestartResult = when (target) {
        Target.ALL_SCOPE -> restartAllScope()
        Target.SYSTEM_UI -> restartPackage(
            pkg = HyperPosterContract.PROCESS_SYSTEMUI,
            label = "系统界面",
        )
        Target.MI_WALLPAPER -> restartPackage(
            pkg = HyperPosterContract.PROCESS_MIWALLPAPER,
            label = "壁纸",
        )
        Target.MIUI_AOD -> restartPackage(
            pkg = HyperPosterContract.PROCESS_MIUI_AOD,
            label = "息屏与锁屏编辑",
        )
    }

    fun restartAllScope(): RestartResult {
        val running = XposedStatusHolder.runningTargets()
        if (!running.isNullOrEmpty()) {
            val ordered = running.sortedBy { if (it.processName == HyperPosterContract.PROCESS_SYSTEMUI) 1 else 0 }
            val cmd = ordered.joinToString("; ") { "kill ${it.pid} 2>/dev/null" } + "; true"
            val ok = runSuCommand(cmd)
            if (ok) {
                val pkgs = ordered.map { it.processName.substringBefore(':') }.toSet()
                HyperPosterEngineHub.onScopeRestartRequested(pkgs, "全部作用域 (${ordered.size} 个进程)")
            }
            return RestartResult(ok, "全部作用域")
        }

        val scoped = shippedScope() ?: listOf(
            HyperPosterContract.PROCESS_MIUI_AOD,
            HyperPosterContract.PROCESS_MIWALLPAPER,
            HyperPosterContract.PROCESS_SYSTEMUI,
        )
        val orderedPkgs = orderPackagesSystemUiLast(scoped)
        val cmd = buildBatchKillTreeCommand(orderedPkgs)
        val ok = runSuCommand(cmd)
        if (ok) {
            HyperPosterEngineHub.onScopeRestartRequested(orderedPkgs, "全部作用域 (scope.list)")
        }
        return RestartResult(ok, "全部作用域")
    }

    fun restartStale(staleSet: XposedStatusHolder.StaleTargets): RestartResult {
        val stale = staleSet.targets ?: return RestartResult(false, "更新的作用域")
        if (stale.isEmpty()) return RestartResult(true, "更新的作用域")

        // Re-verify PIDs against live runningTargets so we never kill a recycled PID.
        val running = XposedStatusHolder.runningTargets() ?: return RestartResult(false, "更新的作用域")
        val live = stale.filter { s ->
            running.any { it.pid == s.pid && it.processName == s.processName }
        }
        if (live.isEmpty()) return RestartResult(true, "更新的作用域")

        val ordered = live.sortedBy { if (it.processName == HyperPosterContract.PROCESS_SYSTEMUI) 1 else 0 }
        val cmd = ordered.joinToString("; ") { "kill ${it.pid} 2>/dev/null" } + "; true"
        val ok = runSuCommand(cmd)
        if (ok) {
            val pkgs = ordered.map { it.processName.substringBefore(':') }.toSet()
            HyperPosterEngineHub.onScopeRestartRequested(pkgs, "更新的作用域 (${ordered.size} 个旧进程)")
        }
        return RestartResult(ok, "更新的作用域")
    }

    private fun restartPackage(pkg: String, label: String): RestartResult {
        val cmd = "${killTreeSnippet(pkg)}; true"
        val ok = runSuCommand(cmd)
        if (ok) {
            HyperPosterEngineHub.onScopeRestartRequested(setOf(pkg), "$label ($pkg)")
        }
        return RestartResult(ok, label)
    }

    /**
     * Orders target packages so `com.android.systemui` is always terminated last, preventing
     * SystemUI's restart from interrupting earlier kills in the same batch.
     */
    internal fun orderPackagesSystemUiLast(packages: List<String>): List<String> =
        packages.sortedBy { if (it == HyperPosterContract.PROCESS_SYSTEMUI) 1 else 0 }

    /**
     * Kills the package's main process and every `pkg:subproc` child process (e.g.
     * `com.miui.aod:keyguardeditor`), with `pidof` fallback in case `pkill` is absent.
     */
    internal fun killTreeSnippet(pkg: String): String =
        "(pkill -f '^${pkg}(\$|:)' 2>/dev/null || kill \$(pidof $pkg) 2>/dev/null)"

    internal fun buildBatchKillTreeCommand(packages: List<String>): String =
        orderPackagesSystemUiLast(packages).joinToString("; ") { killTreeSnippet(it) } + "; true"

    private fun shippedScope(): List<String>? = runCatching {
        ScopeRestarter::class.java.classLoader
            ?.getResourceAsStream("META-INF/xposed/scope.list")
            ?.bufferedReader()
            ?.useLines { lines ->
                lines.map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
            }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun runSuCommand(command: String): Boolean {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                Log.w(TAG, "su command timed out: $command")
                false
            } else {
                val exit = process.exitValue()
                if (exit != 0) {
                    val out = runCatching { process.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
                    Log.w(TAG, "su command failed (exit=$exit): $out")
                }
                exit == 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "su execution error: ${t.message}")
            false
        }
    }
}
