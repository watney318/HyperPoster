# HyperPoster

面向 HyperOS 的 iOS 多状态交互壁纸（`.tendies` / `.ca` / `main.caml`）独立渲染引擎与 LSPosed 模块（libxposed API 102，`autoHotReload=true`）。
宿主 UI 采用 Kotlin + Compose + miuix；Hook 运行在 `com.android.systemui`、`com.miui.miwallpaper`、`com.miui.aod` 中，所有重型解析与双 Surface 硬件渲染隔离在独立进程 `com.hyper.poster` 内。

模块划分：
- `:app` — 宿主 UI、`HyperPosterWallpaperService`、`HyperPosterBridgeService`、`HyperPosterStatusProvider`
- `:xposed` — 三个系统作用域的极薄胶水层（`HyperPosterXposedEntry`、`XpBridge`、`BridgeClient`）
- `:caml-core` — 纯 Kotlin/JVM 的 `.tendies` / `plist` / `main.caml` 解析与弹簧物理内核
- `:renderer` — 独立渲染线程单 VSync 双 Surface 硬件渲染器（`DualSurfaceRenderer`、AGSL 着色器、陀螺仪视差）
- `:ipc` — `oneway` AIDL 契约与进程常量（`HyperPosterContract`）

## 协作与工作流规则

1. 在进行一个长任务时，每进行到一个阶段就为用户进行反馈，说明当前的进度，而不是直接等到全过程结束。
2. 对于长任务、复杂任务，除非用户明确指出直接或立即进行解决，都要先总结执行方案，判断可行性，等待用户的指令再进行实际执行。若是不需要改动文件且较简单的任务，则可以自行直接完成。
3. 改动默认对 `HyperPoster` 进行。

## 命令

- 发布版构建：`./gradlew assembleRelease`（开启 R8 与资源压缩；debug 无 R8，不能代表真机手感，也不能暴露混淆缺失）
- 纯内核单测：`./gradlew :caml-core:test`；只跑单个类：`./gradlew :caml-core:test --tests '*SpringPhysicsTest'`
- App 单测：`./gradlew :app:testDebugUnitTest`
- Lint：`./gradlew lintDebug`
- 诊断探针：`adb shell content call --uri content://com.hyper.poster.status --method status`（支持 `status` / `list` / `select` / `import_file`），日志看 `adb logcat -d | Select-String "HyperPoster"`
- 别用 `-q` 跑 gradle 再过滤错误：构建失败时旧 APK 仍留在 outputs 里会被误装。以 `BUILD SUCCESSFUL` 为准。
- 模块启用了 `autoHotReload=true`，但改了 `AndroidManifest`、资源、AIDL 或热重载未生效时，需重启对应作用域；批量重启时把 `com.android.systemui` 放最后，重启 `com.miui.aod` 时要连带 `:keyguardeditor` 子进程一起杀。
- 交回工作时贴出跑了什么命令和输出，只说“好了”不算证据。

## 来自真实崩溃与线上问题的规则

- **极薄 Hook 原则**：`xposed` 里绝不跑渲染、位图解码或重型解析。宿主向渲染进程推送进度/状态全部走 `oneway` AIDL（`BridgeClient`），绝不阻塞 `SystemUI` / `miwallpaper` / `aod` 主线程。
- **每个 Hook 单独失败**：所有 Hook 经 `XpBridge` 单独包裹安装并汇总状态；单处系统符号找不到只能降级该项能力，绝不从 `onPackageLoaded` 里直接中断整个包的安装。
- **热重载必须完全可逆**：`HyperPosterXposedEntry.onHotReloading` 会调 `XpBridge.retire()` 摘掉所有 `HookHandle`；各作用域的 `teardown()` 必须注销 `BroadcastReceiver`、移除挂载的前景 `TextureView`、恢复被改过的 OEM View 状态、清掉 `Handler` 回调并 `BridgeClient.unbind()`。
- **非激活态零入侵**：当 HyperPoster 不是当前生效壁纸时（`isHyperPosterActive() == false`），`SystemUI` 前景 `TextureView` 保持 `GONE` 且不触碰任何界面，`com.miui.aod` 所有 Hook 必须直接 `chain.proceed()`，不影响其他 MIUI 壁纸。
- **宿主类查找与 R8 防护**：跨 ClassLoader 查找宿主类统一用 `XpBridge.findClassOrNull`；不要依赖未经 ProGuard keep 的内部类字面名，避免只在 release 下找不到类。
- **断连防残影**：`BridgeClient` 断连或绑定死亡时，必须立即移除 `SystemUI` 侧前景 `TextureView`；重连时强制重建干净的 `SurfaceTexture`，避免旧锁屏前景帧残留在屏幕上。
- **事件驱动帧循环与零闲置功耗**：`DualSurfaceRenderer` 仅在弹簧未收敛、存在 `speed > 0` 的持续动画、或手势/陀螺仪活跃时挂载 `Choreographer`；静止或 `SLEEP (AOD)` 收敛后必须停帧（0% GPU 占用），息屏或不可见时立刻注销陀螺仪传感器。
- **渲染线程所有权**：`DualSurfaceRenderer` 的场景树、弹簧与状态机严格归属独立渲染线程（`renderHandler`），外部事件只能通过 `post` 投递；重资源预加载放 `preloadExecutor`，不要在 VSync 帧回调里同步解码。
- **每个自我重投的 `post`/`postDelayed` 都要有明确停止条件和 `teardown` 清理**，锁屏与息屏路径尤其注意。

## 坑

- `HyperPosterXposedEntry`（`META-INF/xposed/java_init.list`）、`HyperPosterWallpaperService`、`HyperPosterBridgeService`、`HyperPosterStatusProvider`、`MainActivity` 以及 `com.hyper.poster.xposed.**`、`com.hyper.poster.ipc.**` 不能随意改包名或类名。
- `app/proguard-rules.pro` 里对 `com.hyper.poster.xposed.**`、`com.hyper.poster.ipc.**`、`io.github.libxposed.**` 以及 `HyperPosterWallpaperService$*` 隐藏框架回调（`shouldZoomOutWallpaper()`、`onAmbientModeChanged(boolean, long)`）的 keep 规则不能删，否则 release 下系统缩放或息屏回调会静默失效。
- `HyperPosterWallpaperService` 与 `HyperPosterBridgeService` 必须在同一进程运行，保证前景 `Surface` 移交和 120Hz `unlockRatio` 零额外 IPC 跳转直达 `DualSurfaceRenderer`。
- `gradle.properties` 里的 `android.overridePathCheck=true` 不能删（上级路径含非 ASCII 字符）。

## HyperOS 的坑（读代码看不出来，都在真机上踩过）

- **双窗口重影与跨窗口通知模糊**：在 `SLEEP`、`SLEEP↔LOCKED`、`UNLOCK→LOCKED`、上滑拖拽和 `UNLOCK` 期间，前景叠加层 `fgOverlayAlpha` 必须保持为 `0`，由 `WallpaperService` 单画布统一绘制 `Background + Floating` 避免双窗口重影；仅在 `LOCKED` 静止且 SystemUI Full-AOD 父缩放稳定后再平滑升至 `1`。同时 `WallpaperService` 底层**必须持续绘制 `Floating.ca`**，因为 HyperOS 跨窗口通知模糊（`BLUR_MODE_WINDOW`）采样的是锁屏窗口之下的已合成图层，不画底层就会在模糊里丢掉景深主体。
- **`ACTION_AOD_OFFSET` 不是壁纸相对偏移**：HyperOS `AODUpdatePositionController` 广播的 `action_aod_offset` 是 AOD 时钟的屏幕绝对坐标（如 `[0, 300..1200, 0]`），不是全屏壁纸的防烧屏位移；绝不能拿它平移 CAML 画布。
- **状态机防闪回合并窗口**：`SLEEP → LOCKED` 需保留短暂合并窗口（约 110ms），让紧随其后的指纹秒解直接升级为 `SLEEP → UNLOCK`，避免锁屏闪一下；`UNLOCK → LOCKED` 需短暂保持（约 80ms），让电源键息屏直接合并为 `UNLOCK → SLEEP`，避免绕道 `LOCKED`。
- **超级壁纸生效需要两步**：`MiuiWallpaperManager.setSuperWallpaper` 只写入 `MiuiWallpaperData('super_wallpaper')`，仍需通过 `HiddenApiBypass` 调用 `WallpaperManager.setWallpaperComponentWithFlags(comp, 3)` 才能把 `HyperPosterWallpaperService` 真正绑定到桌面（1）和锁屏（2）。
- **全屏 AOD 让位**：当用户开启「息屏样式 → 和锁屏一致」（`full_screen_aod_on == 1` 且 `full_screen_aod_support == 1`）且 HyperPoster 激活时，`com.miui.aod.Utils.isUsingSuperWallpaperStyle` 需返回 `false`，把旧版超级壁纸 AOD 链路让给 HyperOS 原生全屏 AOD；切回「自定义」时自动恢复经典超级壁纸 AOD。
- **锁屏编辑器与玻璃时钟限制**：HyperOS 锁屏编辑器默认对 `super_wallpaper` 禁用自定义入口，并对非 `image` 资源禁用玻璃时钟（`clockEffect == 5`）；需在 `AodEditorHooks` 中仅对激活的 HyperPoster 放行。
- **隐藏 `shouldZoomOutWallpaper()` 回调**：必须保留并覆写 `WallpaperService.Engine.shouldZoomOutWallpaper() -> false`，否则 WindowManager 会在双 Surface 动画之上叠加一层不同步的系统缩放。

## 审代码

分三类报：`Important`（本次改动引入、会造成下面那些问题）、`Nit`（最多 5 条，多的写“另有 N 条类似”）、`Pre-existing`（改动之前就有，单独列，不卡合并）。开头先写各类数量；没有要改的就直接说没有。每条都要有 `文件:行号` 和触发它的状态。同一类问题报一次，列出所有位置。

这里的 `Important` 指：宿主进程崩溃、卡死或阻塞主线程；一个符号找不到就连带别的功能；热重载未清理干净或非激活态污染其他壁纸；只在 release 里坏；每帧空转或 AOD/静止不停帧；OEM View 状态未恢复；注释或文档说的和代码做的不一样；用户看得见的错——双窗口重影、时钟遮挡错位、通知模糊丢主体、状态闪回/跳变或手势卡住（要写出是哪个状态、用户看到什么）。

改动碰到锁屏时钟/前景层、AOD、状态机切换、超级壁纸应用或三个 Xposed 作用域时，把上面「HyperOS 的坑」逐条对着 diff 过一遍：新代码有没有踩到其中一条。

不报：CI/Gradle 已经检查的（编译、lint、单测）、命名和格式、给不出具体交错顺序的并发担忧。

复审只看上一轮以来的 diff，已经报过的不再重复。第三轮还有 `Important`，就停下来质疑方案，不要继续逐行修。

## 风格

代码、注释、提交信息用英文，照周围代码写；用户可见文案按 `values` / `values-zh` 维护。注释写为什么，尤其是 HyperOS 真机踩过的坑和时序约束。
