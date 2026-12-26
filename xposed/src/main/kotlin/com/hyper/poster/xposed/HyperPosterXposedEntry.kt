package com.hyper.poster.xposed

import com.hyper.poster.ipc.HyperPosterContract
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Modern Xposed API 102 entry point declared in `META-INF/xposed/java_init.list`.
 */
class HyperPosterXposedEntry : XposedModule() {

    @Volatile
    private var loadedPackage: String? = null

    @Volatile
    private var loadedClassLoader: ClassLoader? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        XpBridge.attach(this)
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        XpBridge.attach(this)
        val pkg = param.packageName
        val cl = param.defaultClassLoader
        loadedPackage = pkg
        loadedClassLoader = cl
        installForPackage(pkg, cl)
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        val pkg = loadedPackage ?: BridgeClient.currentApplication()?.packageName
        XpBridge.log("HotReload retiring in $pkg")
        if (pkg == HyperPosterContract.PROCESS_SYSTEMUI) {
            SystemUiHooks.teardown()
        } else if (pkg == HyperPosterContract.PROCESS_MIWALLPAPER) {
            MiWallpaperHooks.teardown()
        } else if (pkg == HyperPosterContract.PROCESS_MIUI_AOD) {
            AodEditorHooks.teardown()
        }
        BridgeClient.unbind()
        XpBridge.retire()
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        XpBridge.attach(this)
        val app = BridgeClient.currentApplication()
        val pkg = loadedPackage ?: app?.packageName ?: return
        val cl = loadedClassLoader ?: app?.classLoader ?: return
        loadedPackage = pkg
        loadedClassLoader = cl
        XpBridge.log("HotReload adopting in $pkg")
        installForPackage(pkg, cl)
    }

    private fun installForPackage(pkg: String, cl: ClassLoader) {
        runCatching {
            when (pkg) {
                HyperPosterContract.PROCESS_MIWALLPAPER -> MiWallpaperHooks.install(cl)
                HyperPosterContract.PROCESS_SYSTEMUI -> SystemUiHooks.install(cl)
                HyperPosterContract.PROCESS_MIUI_AOD -> AodEditorHooks.install(cl)
            }
        }.onFailure {
            XpBridge.warn("installForPackage($pkg) failed", it)
        }
    }
}
