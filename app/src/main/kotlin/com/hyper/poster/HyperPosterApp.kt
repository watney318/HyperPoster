package com.hyper.poster

import android.app.Application
import android.util.Log
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object XposedStatusHolder {
    private const val TAG = "HyperPoster-Xposed"

    private val _service = MutableStateFlow<XposedService?>(null)
    val service: StateFlow<XposedService?> = _service

    @Volatile
    private var initialized = false

    @Volatile
    private var lastLoggedTargets: String? = null

    data class StaleTargets(
        val targets: List<HookedTarget>?,
    ) {
        val count: Int get() = targets?.size ?: 0
        val hasStale: Boolean get() = count > 0

        companion object {
            val NONE = StaleTargets(emptyList())
        }
    }

    fun init() {
        if (initialized) return
        initialized = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    _service.value = service
                    HyperPosterEngineHub.appendLog(
                        "LSPosed bound: ${runCatching { service.frameworkName }.getOrDefault("Xposed")} " +
                            "API ${runCatching { service.apiVersion }.getOrDefault(102)}",
                    )
                }

                override fun onServiceDied(service: XposedService) {
                    if (_service.value === service) {
                        _service.value = null
                    }
                    HyperPosterEngineHub.appendLog("LSPosed service disconnected")
                }
            })
        }.onFailure {
            Log.w(TAG, "XposedServiceHelper unavailable: ${it.message}")
        }
    }

    /**
     * Queries all currently hooked processes via LSPosed service (Binder IPC; call off main thread).
     * Returns null if LSPosed service is not bound.
     */
    fun runningTargets(): List<HookedTarget>? {
        val svc = _service.value ?: return null
        return runCatching { svc.runningTargets }.getOrNull()?.also { list ->
            val summary = list.joinToString { t ->
                "${t.processName}/${t.pid}/${t.state}/${t.loadedVersionCode}"
            }
            if (summary != lastLoggedTargets) {
                lastLoggedTargets = summary
                Log.d(TAG, "runningTargets: $summary")
            }
        }
    }

    /**
     * Returns processes still running an older build or whose hot-reload failed.
     * Call off main thread.
     */
    fun staleTargets(): StaleTargets {
        val targets = runningTargets() ?: return StaleTargets(null)
        val stale = targets.filter { target ->
            target.state == HookedTarget.State.STALE ||
                target.state == HookedTarget.State.FAILED ||
                (target.state == HookedTarget.State.RELOADING &&
                    target.loadedVersionCode < BuildConfig.VERSION_CODE)
        }
        return StaleTargets(stale)
    }
}

class HyperPosterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        HyperPosterEngineHub.init(this)
        com.hyper.poster.library.PosterLibraryRepository.init(this)
        XposedStatusHolder.init()
    }
}
