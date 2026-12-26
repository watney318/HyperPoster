package com.hyper.poster.xposed

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import com.hyper.poster.ipc.HyperPosterContract
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier
import java.util.concurrent.Executors

/**
 * Hooks for `com.miui.miwallpaper`:
 *  1) Injects `com.hyper.poster` into PermissionUtils$SuperWallpaperPkgHolder whitelist.
 *  2) Injects `com.hyper.poster` & HyperPosterWallpaperService into SuperWallpaperUtils lists.
 *  3) Forces `com.miui.superwallpaper.SuperWallpaperUtils.enableSuperWallpaper(Context)` -> true.
 *  4) Appends HyperPoster as an independent 7th slot in `SuperWallpaperResourceProvider.call(...)`.
 *  5) Mirrors keyguard unlock ratio / state signals from `MiuiKeyguardWallpaperRemoteService`.
 */
object MiWallpaperHooks {
    private const val METHOD_GET_RES = "METHOD_GET_SUPER_WALLPAPER_RESOURCE"
    private const val ARG_GET_ALL = "ARG_GET_SUPER_WALLPAPER_ALL_RESOURCE"
    private const val KEY_DATA = "result_super_wallpaper_data"
    private const val KEY_PREVIEW_DATA = "result_super_wallpaper_preview_data"

    private val componentName = ComponentName(
        HyperPosterContract.PACKAGE_NAME,
        HyperPosterContract.WALLPAPER_SERVICE_CLASS,
    )

    private val applyExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var applyReceiver: BroadcastReceiver? = null

    @Volatile
    private var registeredContext: Context? = null

    fun install(cl: ClassLoader) {
        val statusParts = mutableListOf<String>()

        val permHooked = hookPermissionCheck(cl)
        if (injectSuperWallpaperLists(cl)) statusParts.add("list=OK") else statusParts.add("list=MISS")
        if (hookEnableSuperWallpaper(cl)) statusParts.add("enable=OK") else statusParts.add("enable=MISS")
        if (hookResourceProvider(cl)) statusParts.add("slot=OK") else statusParts.add("slot=MISS")
        val remoteCount = hookKeyguardRemoteService(cl)
        statusParts.add("remote=$remoteCount")

        val initialDetail = (listOf(if (permHooked) "permHook=OK" else "permHook=MISS") + statusParts).joinToString(" ")
        XpBridge.log("MiWallpaperHooks installed: $initialDetail")

        Handler(Looper.getMainLooper()).postDelayed({
            val setOk = injectPermissionWhitelist(cl)
            val finalPerm = if (setOk || permHooked) "perm=OK" else "perm=MISS"
            val finalDetail = (listOf(finalPerm) + statusParts).joinToString(" ")
            val ctx = BridgeClient.currentApplication()
            if (ctx != null) {
                registerApplyReceiver(ctx, cl)
                BridgeClient.init(ctx, HyperPosterContract.PROCESS_MIWALLPAPER, finalDetail)
            }
        }, 1000L)
    }

    fun teardown() {
        val ctx = registeredContext
        val rec = applyReceiver
        if (ctx != null && rec != null) {
            runCatching { ctx.unregisterReceiver(rec) }
        }
        applyReceiver = null
        registeredContext = null
    }

    private fun registerApplyReceiver(ctx: Context, cl: ClassLoader) {
        if (applyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != HyperPosterContract.ACTION_APPLY_SUPER_WALLPAPER) return
                val appCtx = context?.applicationContext ?: ctx
                BridgeClient.updateHeartbeat("apply=STARTING")
                applyExecutor.execute {
                    applyHyperPosterAsSuperWallpaper(appCtx, cl)
                }
            }
        }
        runCatching {
            ctx.registerReceiver(
                receiver,
                IntentFilter(HyperPosterContract.ACTION_APPLY_SUPER_WALLPAPER),
                Context.RECEIVER_EXPORTED,
            )
            applyReceiver = receiver
            registeredContext = ctx
            XpBridge.log("Registered ACTION_APPLY_SUPER_WALLPAPER receiver in com.miui.miwallpaper")
        }.onFailure {
            XpBridge.warn("Failed registering apply receiver", it)
        }
    }

    private fun applyHyperPosterAsSuperWallpaper(ctx: Context, cl: ClassLoader) {
        runCatching {
            val mgrCls = XpBridge.findClassOrNull("com.miui.miwallpaper.MiuiWallpaperManager", cl)
                ?: error("MiuiWallpaperManager class not found")
            val initSync = mgrCls.getMethod("initSync", Context::class.java)
            val mgr = initSync.invoke(null, ctx) ?: error("MiuiWallpaperManager.initSync returned null")

            val homeBmp = createPreviewBitmap(Color.rgb(12, 48, 66), Color.rgb(18, 92, 98))
            val homeDarkBmp = createPreviewBitmap(Color.rgb(8, 28, 42), Color.rgb(12, 54, 62))
            val lockBmp = createPreviewBitmap(Color.rgb(20, 30, 74), Color.rgb(52, 32, 96))
            val lockDarkBmp = createPreviewBitmap(Color.rgb(10, 14, 34), Color.rgb(24, 16, 48))

            val setSw = mgrCls.getMethod(
                "setSuperWallpaper",
                ComponentName::class.java,
                Bitmap::class.java,
                Bitmap::class.java,
                Bitmap::class.java,
                Bitmap::class.java,
            )
            val ok = setSw.invoke(mgr, componentName, homeBmp, homeDarkBmp, lockBmp, lockDarkBmp) as? Boolean ?: false
            homeBmp.recycle()
            homeDarkBmp.recycle()
            lockBmp.recycle()
            lockDarkBmp.recycle()

            // MiuiWallpaperManager.setSuperWallpaper writes MiuiWallpaperData('super_wallpaper'),
            // but WallpaperManagerService still needs setWallpaperComponentWithFlags(comp, 3) to
            // actually bind HyperPosterWallpaperService for both Home (1) and Lock (2).
            val wm = ctx.getSystemService(android.app.WallpaperManager::class.java)
            var compDetail = "wm=null"
            if (wm != null) {
                runCatching {
                    org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/app/WallpaperManager;",
                        "Landroid/app/IWallpaperManager;",
                    )
                }
                val r1 = runCatching {
                    val m = android.app.WallpaperManager::class.java.getMethod(
                        "setWallpaperComponentWithFlags",
                        ComponentName::class.java,
                        Int::class.javaPrimitiveType,
                    )
                    m.invoke(wm, componentName, 3)
                }
                if (r1.isSuccess) {
                    compDetail = "withFlags=${r1.getOrNull()}"
                } else {
                    val e1 = r1.exceptionOrNull()?.let { (it.cause ?: it).let { c -> "${c.javaClass.simpleName}:${c.message}" } }
                    val r2 = runCatching {
                        val m2 = android.app.WallpaperManager::class.java.getMethod(
                            "setWallpaperComponent",
                            ComponentName::class.java,
                        )
                        m2.invoke(wm, componentName)
                    }
                    compDetail = if (r2.isSuccess) {
                        "setComp=${r2.getOrNull()}"
                    } else {
                        val e2 = r2.exceptionOrNull()?.let { (it.cause ?: it).let { c -> "${c.javaClass.simpleName}:${c.message}" } }
                        "ERR1=$e1|ERR2=$e2"
                    }
                }
            }

            android.util.Log.e("HyperPoster-Apply", "applyHyperPoster: sw=$ok, $compDetail")
            XpBridge.log("applyHyperPoster: sw=$ok, $compDetail")
            BridgeClient.updateHeartbeat("apply=sw:$ok,$compDetail")
        }.onFailure { err ->
            val cause = err.cause ?: err
            android.util.Log.e("HyperPoster-Apply", "applyHyperPosterAsSuperWallpaper failed", cause)
            XpBridge.warn("applyHyperPosterAsSuperWallpaper failed", cause)
            BridgeClient.updateHeartbeat("apply=ERR:${cause.javaClass.simpleName}:${cause.message}")
        }
    }

    private fun createPreviewBitmap(topColor: Int, botColor: Int): Bitmap {
        val bmp = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, 1200f, topColor, botColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, 540f, 1200f, paint)
        return bmp
    }

    private fun hookPermissionCheck(cl: ClassLoader): Boolean {
        val permCls = XpBridge.findClassOrNull("com.miui.miwallpaper.utils.PermissionUtils", cl)
            ?: return false
        val pkgUtilsCls = XpBridge.findClassOrNull("com.miui.miwallpaper.utils.PackageUtils", cl)
        val pkgGetter = pkgUtilsCls?.declaredMethods?.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.returnType == String::class.java &&
                m.parameterCount == 1
        }?.apply { isAccessible = true }

        val target = permCls.declaredMethods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.returnType == Boolean::class.javaPrimitiveType &&
                m.parameterCount == 1
        } ?: return false

        return XpBridge.hook("mw.perm_check", target) { chain ->
            val app = chain.args.getOrNull(0)
            if (app != null && pkgGetter != null) {
                val callerPkg = runCatching { pkgGetter.invoke(null, app) as? String }.getOrNull()
                if (callerPkg != null && callerPkg.substringBefore(':') == HyperPosterContract.PACKAGE_NAME) {
                    return@hook true
                }
            }
            chain.proceed()
        } != null
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectPermissionWhitelist(cl: ClassLoader): Boolean {
        val holderCls = XpBridge.findClassOrNull(
            "com.miui.miwallpaper.utils.PermissionUtils\$SuperWallpaperPkgHolder",
            cl,
        ) ?: return false

        // Trigger static init safely, then find the static HashSet field (f2537a or any Set field).
        val targetField = runCatching {
            Class.forName(holderCls.name, true, cl)
            holderCls.declaredFields.firstOrNull { f ->
                Modifier.isStatic(f.modifiers) && MutableSet::class.java.isAssignableFrom(f.type)
            }
        }.getOrNull() ?: return false

        return runCatching {
            targetField.isAccessible = true
            val set = targetField.get(null) as? MutableSet<String> ?: return false
            synchronized(set) {
                set.add(HyperPosterContract.PACKAGE_NAME)
            }
            XpBridge.log("Injected ${HyperPosterContract.PACKAGE_NAME} into SuperWallpaperPkgHolder.${targetField.name}")
            true
        }.onFailure {
            XpBridge.warn("Failed injecting SuperWallpaperPkgHolder", it)
        }.getOrDefault(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectSuperWallpaperLists(cl: ClassLoader): Boolean {
        val utilsCls = XpBridge.findClassOrNull(
            "com.miui.miwallpaper.utils.SuperWallpaperUtils",
            cl,
        ) ?: return false

        return runCatching {
            Class.forName(utilsCls.name, true, cl)
            var injectedPkg = false
            var injectedComp = false

            for (f in utilsCls.declaredFields) {
                if (!Modifier.isStatic(f.modifiers)) continue
                if (!MutableList::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = f.get(null) as? MutableList<Any> ?: continue
                if (list.isEmpty()) continue
                val sample = list.firstOrNull()
                if (sample is String && sample.startsWith("com.miui.miwallpaper.")) {
                    if (!list.contains(HyperPosterContract.PACKAGE_NAME)) {
                        list.add(HyperPosterContract.PACKAGE_NAME)
                    }
                    injectedPkg = true
                    XpBridge.log("Injected package into SuperWallpaperUtils.${f.name} (size=${list.size})")
                } else if (sample is ComponentName && list.size >= 5) {
                    if (!list.contains(componentName)) {
                        list.add(componentName)
                    }
                    injectedComp = true
                    XpBridge.log("Injected component into SuperWallpaperUtils.${f.name} (size=${list.size})")
                }
            }
            injectedPkg && injectedComp
        }.onFailure {
            XpBridge.warn("Failed injecting SuperWallpaperUtils lists", it)
        }.getOrDefault(false)
    }

    private fun hookEnableSuperWallpaper(cl: ClassLoader): Boolean {
        val cls = XpBridge.findClassOrNull("com.miui.superwallpaper.SuperWallpaperUtils", cl)
            ?: return false
        val count = XpBridge.hookAllMethods("mw.enable_sw", cls, "enableSuperWallpaper") {
            true
        }
        return count > 0
    }

    private fun hookResourceProvider(cl: ClassLoader): Boolean {
        val cls = XpBridge.findClassOrNull("com.miui.superwallpaper.SuperWallpaperResourceProvider", cl)
            ?: return false

        val count = XpBridge.hookAllMethods("mw.sw_provider_call", cls, "call") { chain ->
            val result = chain.proceed() as? Bundle ?: return@hookAllMethods null
            val args = chain.args
            val method = args.getOrNull(0) as? String
            val arg = args.getOrNull(1) as? String
            if (method == METHOD_GET_RES && arg == ARG_GET_ALL) {
                val provider = chain.thisObject as? ContentProvider
                val ctx = provider?.context
                if (ctx != null) {
                    appendHyperPosterSlot(ctx, cl, result)
                }
            }
            result
        }
        return count > 0
    }

    private fun appendHyperPosterSlot(ctx: Context, cl: ClassLoader, bundle: Bundle) {
        runCatching {
            val serviceInfo = resolveHyperPosterServiceInfo(ctx) ?: run {
                XpBridge.warn("HyperPosterWallpaperService not found by PackageManager")
                return
            }

            val summaryCls = XpBridge.findClassOrNull(
                "com.android.thememanager.settings.superwallpaper.activity.data.SuperWallpaperSummaryData",
                cl,
            ) ?: return
            val previewCls = XpBridge.findClassOrNull(
                "com.android.thememanager.settings.superwallpaper.activity.data.SuperWallpaperPreviewSummaryData",
                cl,
            ) ?: return

            @Suppress("DEPRECATION")
            val existingData = bundle.getParcelableArray(KEY_DATA)
            if (existingData != null && !containsHyperPoster(existingData, summaryCls)) {
                val item = buildSummaryObject(summaryCls, serviceInfo, isPreview = false)
                if (item != null) {
                    val extended = appendToTypedArray(existingData, summaryCls, item)
                    bundle.putParcelableArray(KEY_DATA, extended)
                }
            }

            @Suppress("DEPRECATION")
            val existingPreview = bundle.getParcelableArray(KEY_PREVIEW_DATA)
            if (existingPreview != null && !containsHyperPoster(existingPreview, summaryCls)) {
                val item = buildSummaryObject(previewCls, serviceInfo, isPreview = true)
                if (item != null) {
                    val extended = appendToTypedArray(existingPreview, previewCls, item)
                    bundle.putParcelableArray(KEY_PREVIEW_DATA, extended)
                }
            }
            XpBridge.log("Appended HyperPoster slot into SuperWallpaperResourceProvider result")
        }.onFailure {
            XpBridge.warn("Failed appending HyperPoster slot", it)
        }
    }

    private fun resolveHyperPosterServiceInfo(ctx: Context): ServiceInfo? {
        val intent = Intent("miui.service.wallpaper.SuperWallpaperService").apply {
            setPackage(HyperPosterContract.PACKAGE_NAME)
        }
        @Suppress("DEPRECATION")
        val resolved = ctx.packageManager.queryIntentServices(intent, PackageManager.GET_META_DATA)
        return resolved.firstOrNull {
            it.serviceInfo?.name == HyperPosterContract.WALLPAPER_SERVICE_CLASS
        }?.serviceInfo
    }

    private fun containsHyperPoster(arr: Array<Parcelable>, summaryCls: Class<*>): Boolean {
        val pkgField = runCatching { summaryCls.getField("f1707i") }.getOrNull() ?: return false
        return arr.any { item ->
            runCatching { pkgField.get(item) == HyperPosterContract.PACKAGE_NAME }.getOrDefault(false)
        }
    }

    private fun buildSummaryObject(cls: Class<*>, serviceInfo: ServiceInfo, isPreview: Boolean): Parcelable? {
        val meta = serviceInfo.metaData ?: return null
        val pkg = HyperPosterContract.PACKAGE_NAME
        val obj = cls.getDeclaredConstructor().newInstance() as Parcelable

        fun setField(name: String, value: Any?) {
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                try {
                    val f = c.getDeclaredField(name)
                    f.isAccessible = true
                    f.set(obj, value)
                    return
                } catch (_: NoSuchFieldException) {
                    c = c.superclass
                }
            }
        }

        val bannerRes = meta.getInt("banner", 0)
        val previewRes = meta.getInt("preview", 0)
        val aodRes = meta.getInt("aod_small_preview", 0)
        val aodDarkRes = meta.getInt("aod_small_preview_dark", aodRes)
        val lockRes = meta.getInt("lockscreen_small_preview", 0)
        val lockDarkRes = meta.getInt("lockscreen_small_preview_dark", lockRes)

        setField("f1699a", meta.getInt("desk_position_count", 1))
        setField("f1700b", meta.getFloat("clock_position_x", 0.34f))
        setField("f1701c", meta.getFloat("clock_position_y", 0.12f))
        setField("f1702d", meta.getFloat("dual_clock_position_x_anchor_right", 0.65f))
        setField("f1703e", meta.getFloat("dual_clock_position_y", 0.6f))
        setField("f1704f", HyperPosterContract.SUPER_WALLPAPER_ID)
        setField("f1705g", HyperPosterContract.SUPER_WALLPAPER_TITLE)
        setField("f1706h", HyperPosterContract.SUPER_WALLPAPER_SUMMARY)
        setField("f1707i", pkg)
        setField("f1708j", pkg)
        if (bannerRes != 0) setField("f1709k", Icon.createWithResource(pkg, bannerRes))
        setField("f1710l", true)  // hasCompleteInstall
        setField("f1711m", true)  // isCanPreview

        // Build SuperWallpaperLandData (f1712n)
        runCatching {
            val landCls = Class.forName(
                "com.android.thememanager.settings.superwallpaper.activity.data.SuperWallpaperSummaryData\$SuperWallpaperLandData",
                true,
                cls.classLoader,
            )
            val land = landCls.getDeclaredConstructor().newInstance()
            if (aodRes != 0) landCls.getDeclaredField("f1716d").apply { isAccessible = true }.set(land, Icon.createWithResource(pkg, aodRes))
            if (aodDarkRes != 0) landCls.getDeclaredField("f1717e").apply { isAccessible = true }.set(land, Icon.createWithResource(pkg, aodDarkRes))
            if (lockRes != 0) landCls.getDeclaredField("f1718f").apply { isAccessible = true }.set(land, Icon.createWithResource(pkg, lockRes))
            if (lockDarkRes != 0) landCls.getDeclaredField("f1719g").apply { isAccessible = true }.set(land, Icon.createWithResource(pkg, lockDarkRes))
            setField("f1712n", land)
        }

        if (isPreview && previewRes != 0) {
            setField("f1697o", Icon.createWithResource(pkg, previewRes))
        }
        return obj
    }

    @Suppress("UNCHECKED_CAST")
    private fun appendToTypedArray(
        existing: Array<Parcelable>,
        componentType: Class<*>,
        item: Parcelable,
    ): Array<Parcelable> {
        val out = ReflectArray.newInstance(componentType, existing.size + 1) as Array<Parcelable>
        System.arraycopy(existing, 0, out, 0, existing.size)
        out[existing.size] = item
        return out
    }

    private fun hookKeyguardRemoteService(cl: ClassLoader): Int {
        var hooks = 0
        val stubCls = XpBridge.findClassOrNull(
            "com.miui.miwallpaper.keyguard.MiuiKeyguardWallpaperRemoteService\$IMiuiKeyguardWallpaperServiceStub",
            cl,
        )
        if (stubCls != null) {
            hooks += XpBridge.hookAllMethods("mw.kg_ratio", stubCls, "updateKeyguardWallpaperRatio") { chain ->
                val ratio = chain.args.getOrNull(0) as? Float
                val dur = (chain.args.getOrNull(1) as? Number)?.toLong() ?: 0L
                if (ratio != null) BridgeClient.onKeyguardRatio(ratio, dur)
                chain.proceed()
            }
            hooks += XpBridge.hookAllMethods("mw.kg_state", stubCls, "updateKeyguardWallpaperState") { chain ->
                val showing = chain.args.getOrNull(0) as? Boolean
                if (showing != null) BridgeClient.onKeyguardState(showing, true, 0, false)
                chain.proceed()
            }
            hooks += XpBridge.hookAllMethods("mw.kg_screen_on", stubCls, "showWallpaperScreenOnAnim") { chain ->
                val on = chain.args.getOrNull(0) as? Boolean
                if (on != null) BridgeClient.onScreenState(on, "mw_screen_on")
                chain.proceed()
            }
            hooks += XpBridge.hookAllMethods("mw.kg_unlock", stubCls, "showWallpaperUnlockAnim") { chain ->
                BridgeClient.onKeyguardState(showing = false, animated = true, mode = 1, fromFullAod = false)
                chain.proceed()
            }
        }
        return hooks
    }
}
