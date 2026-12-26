package com.hyper.poster.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight wrapper over Modern Xposed API 102 ([XposedInterface]).
 * Keeps track of all installed [XposedInterface.HookHandle]s so hot-reload retirement can
 * cleanly unhook everything before the new generation attaches.
 */
object XpBridge {
    private const val LOG_TAG = "HyperPoster-Xposed"

    @Volatile
    private var api: XposedInterface? = null

    @Volatile
    private var alive: Boolean = true

    private val handles = CopyOnWriteArrayList<XposedInterface.HookHandle>()

    fun attach(xposed: XposedInterface) {
        api = xposed
        alive = true
    }

    fun retire() {
        alive = false
        for (h in handles) {
            runCatching { h.unhook() }
        }
        handles.clear()
    }

    fun log(msg: String) {
        val x = api
        if (x != null) {
            x.log(Log.INFO, LOG_TAG, msg)
        } else {
            Log.i(LOG_TAG, msg)
        }
    }

    fun warn(msg: String, t: Throwable? = null) {
        val full = if (t != null) "$msg: ${t.javaClass.simpleName}: ${t.message}" else msg
        val x = api
        if (x != null) {
            x.log(Log.WARN, LOG_TAG, full)
        } else {
            Log.w(LOG_TAG, full, t)
        }
    }

    fun findClassOrNull(name: String, loader: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    fun hook(
        id: String,
        target: Executable,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        hooker: XposedInterface.Hooker,
    ): XposedInterface.HookHandle? {
        val x = api ?: return null
        val guarded = XposedInterface.Hooker { chain ->
            if (alive) hooker.intercept(chain) else chain.proceed()
        }
        return runCatching {
            val h = x.hook(target)
                .setPriority(priority)
                .setId(id)
                .intercept(guarded)
            handles.add(h)
            h
        }.onFailure {
            warn("Hook failed [$id] on $target", it)
        }.getOrNull()
    }

    fun hookAllMethods(
        idPrefix: String,
        cls: Class<*>,
        methodName: String,
        hooker: XposedInterface.Hooker,
    ): Int {
        var count = 0
        for (m in cls.declaredMethods) {
            if (m.name == methodName) {
                val sig = m.parameterTypes.joinToString(",") { it.simpleName }
                if (hook("$idPrefix#$methodName($sig)", m, hooker = hooker) != null) {
                    count++
                }
            }
        }
        return count
    }
}
