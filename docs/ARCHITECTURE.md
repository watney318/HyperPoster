# HyperPoster 系统架构与实施蓝图（Root + LSPosed 满血方案）

> 本文档基于对 iOS 真实 `.tendies` 样本（见 [iOS多状态交互壁纸实现机制深度调研.md](file:///d:/develop/project/Hyperos/iOSWallpaperResearch/iOS多状态交互壁纸实现机制深度调研.md)）及 HyperOS 4 个系统 APK（见 [HyperOS壁纸与超级壁纸机制逆向及移植可行性调研.md](file:///d:/develop/project/Hyperos/iOSWallpaperResearch/HyperOS壁纸与超级壁纸机制逆向及移植可行性调研.md)）的一手源码分析设计，仅作设计蓝图，待确认后分阶段开发。

---

## 一、总体架构：独立渲染进程 + 极薄 LSPosed 胶水层

设计原则：**将所有重型解析与图形渲染留在独立 App 进程中，LSPosed 模块仅负责“权限白名单注入 + 实时信号采集 + 前景 Surface 句柄移交”**，最大限度保障 `SystemUI` 与 `com.miui.miwallpaper` 的稳定性。

```mermaid
flowchart TB
    subgraph HOOK_MW["LSPosed Scope: com.miui.miwallpaper"]
        H1["白名单动态注入<br/>PermissionUtils / SuperWallpaperUtils / ResourceProvider"]
        H2["解锁机型限制<br/>enableSuperWallpaper() -> true"]
    end

    subgraph HOOK_UI["LSPosed Scope: com.android.systemui"]
        H3["连续进度 & 状态监听<br/>updateKeyguardWallpaperRatio / FullAOD / 指纹"]
        H4["锁屏时钟夹心层 Host<br/>时钟上方透明 SurfaceView / SurfaceControl"]
    end

    subgraph APP["HyperPoster 独立进程 (com.hyper.poster)"]
        IMP["原生格式导入器<br/>.tendies (ZIP) / .ca / bplist / main.caml"]
        IR["统一图层树 IR<br/>CALayer / States / Transitions / PropertyGroups"]
        ENG["状态机与物理引擎<br/>LayeredAnimation + ParameterizedCA + 陀螺仪"]
        REN["统一 VSync 双 Surface 渲染器<br/>Skia Hardware Canvas / OpenGL / AGSL Shader"]
    end

    H1 -.->|"新增独立超级壁纸槽位<br/>自动打通 com.miui.aod 全屏息屏"| APP
    H3 -->|"oneway Binder / SharedMemory<br/>120Hz 实时推 unlockProgress / backlight / 唤醒源"| ENG
    H4 -->|"Binder 移交前景 Surface 句柄"| REN
    IMP --> IR --> ENG --> REN
    REN -->|"Surface 1 (Background.ca)"| BG["WallpaperService 主层 (时钟下方)"]
    REN -->|"Surface 2 (Floating + Foreground.ca)"| H4
```

---

## 二、已核验的 HyperOS Hook 契约清单

### 2.1 `com.miui.miwallpaper` 作用域（赋予独立超级壁纸身份）

| 目标类 | 目标成员 / 方法 | Hook 目的 |
| :--- | :--- | :--- |
| `com.miui.miwallpaper.utils.PermissionUtils$SuperWallpaperPkgHolder` | `f2537a` (`HashSet<String>`) | 静态初始化后追加自有包名，放行 `IMiuiWallpaperManagerService` 访问权限。 |
| `com.miui.miwallpaper.utils.SuperWallpaperUtils` | `f2545b`（包名列表）、`f2546c`（`ComponentName` 列表） | 追加自有超级壁纸服务 `ComponentName`，确保重启/恢复壁纸与类型判定稳定识别为 `super_wallpaper`。 |
| `com.miui.superwallpaper.SuperWallpaperUtils` | `enableSuperWallpaper(Context)` | 返回 `true`，解除非旗舰机型无法在设置中展示超级壁纸入口的限制。 |
| `com.miui.superwallpaper.SuperWallpaperResourceProvider` | `call(METHOD_GET_SUPER_WALLPAPER_RESOURCE, ...)` | 在返回数组中追加自有超级壁纸条目（使其原生出现在系统超级壁纸列表，且不覆盖任何官方槽位）。 |

> **说明**：`com.miui.aod` 的 `SuperWallpaperReceiver` 与 `WallPaperUtils` 经源码验证**不校验包名和签名**，只读取当前壁纸 `ServiceInfo.metaData`（`clock_position_x/y`、`aod_small_preview` 等）及 `MI_WALLPAPER_TYPE_SUPER_WALLPAPER`，因此无需对 `com.miui.aod` 做重度入侵。

### 2.2 `com.android.systemui` 作用域（补齐跟手进度与景深夹层）

| 能力维度 | 关键系统类 / 接口（已从本地 `系统界面.apk` 核验） | 桥接方式 |
| :--- | :--- | :--- |
| **连续解锁进度 (`unlockProgress`)** | `MiuiWallpaperManager.updateKeyguardWallpaperRatio(float, long)` / `KeyguardPanelViewController` | Hook 进度更新入口，将 `0.0f..1.0f` 实时写入共享内存或通过 `oneway` Binder 推送至 HyperPoster。 |
| **息屏与全屏 AOD 阶段 (`backlightProgress`)** | `NotifiFullAodController` / `INotifiFullAodListener` / `KeyguardStateControllerImpl` | 监听全屏 AOD 进入/退出与唤醒状态，精准驱动 `Sleep ↔ Locked` 过渡与冻结。 |
| **指纹秒解事件** | `MiuiGxzwUtils` / `com.android.systemui.SCREEN_ON`（`wakeupWay=fp`） | 区分普通点亮与指纹直接解锁（支持 `Sleep → Unlock` 直达弹簧过渡）。 |
| **时钟夹心前景 Surface (`Floating.ca`)** | `VideoDepthSurfaceHolder` / `KeyguardDepthInteractor` / `KeyguardClockInjector` | 在锁屏时钟容器正上方创建或复用透明硬件加速 `SurfaceView` / `SurfaceControl`（遵循通知展开避让逻辑 `adjustDepthViewHierarchy`），仅在锁屏/AOD 可见时显示，并将 `Surface` 句柄通过 Binder 交由 HyperPoster 渲染进程绘制；解锁后与底层同步动画淡出/归位。 |

---

## 三、HyperPoster 独立引擎模块规划

拟划分为 4 个高内聚 Gradle 模块（暂不创建源码）：

```text
HyperPoster/
├── app/                 # 宿主应用、WallpaperService (SuperWallpaper 协议实现)、壁纸库与多状态预览 UI
├── xposed/              # LSPosed 伴生模块（SystemUI & miwallpaper 极薄 Hook + Binder 客户端）
├── caml-core/           # 纯 Kotlin 解析与物理内核（无 Android View 强依赖，可跑 JVM 单元测试）
│   ├── importer/        # .tendies ZIP 安全解包、bplist/XML Wallpaper.plist 解析、.ca 索引读取
│   ├── parser/          # main.caml XML 解析（LayeredAnimation + ParameterizedCA + ParallaxGroups）
│   ├── ir/              # 统一图层树 IR + 全状态覆写对称补齐器（复刻 CAPlayground 必踩坑修复）
│   └── physics/         # CASpringAnimation 阻尼谐振子解析解（支持任意时刻速度继承打断）
├── renderer/            # 双 Surface 统一 VSync 硬件渲染器
│   ├── surface/         # Background + Floating 双 Surface 同帧同步提交器
│   ├── canvas/          # Skia Hardware Canvas / RenderNode 图层渲染（含 CATransform3D、zPosition 排序）
│   └── shader/          # Android 13+ AGSL RuntimeShader 滤镜库（高斯模糊、饱和度、色彩矩阵等）
└── ipc/                 # AIDL 契约与 SharedMemory 环形状态通道定义
```

---

## 四、关键工程细节设计

### 4.1 双 Surface 零撕裂同步机制
* **问题**：如果 `Background.ca` 在壁纸进程渲染、`Floating.ca` 在 `SystemUI` 进程各自跑独立动画循环，120Hz 弹簧快速运动时前景与背景必然错位。
* **解法**：借鉴 HyperOS `VideoDepthManager` 架构，**`SystemUI` 只负责托管前景透明 `Surface` 的窗口层级（置于锁屏时钟之上、通知之下），不跑任何渲染逻辑**；通过 Binder 将前景 `Surface` 移交给 HyperPoster 进程，由同一个 `Choreographer.FrameCallback` 在同一时间戳 `t` 下对整棵场景树求值，并在同一帧内顺序 `lockHardwareCanvas → draw → unlockCanvasAndPost` 提交 `Background` 与 `Floating` 两块画布。

### 4.2 混合多状态驱动模型（兼容 iOS 两代规范）
* **`LayeredAnimation` 壁纸**：
  * 导入阶段自动执行“全状态覆写对称补齐”（将任一 `<LKState>` 修改过的 `(targetId, keyPath)` 补齐基准值到所有其他状态，避免回退跳变）。
  * 支持 3 状态（`Sleep / Locked / Unlock`）与 6 状态（`* Light / * Dark`，监听系统深浅色自动映射）。
  * 任何状态切换在运行中均可无缝打断，新的阻尼谐振子继承当前实时值与瞬时速度。
* **`ParameterizedCA` 壁纸**：
  * 手指上滑期间直接按 `unlockProgress` 在 `v_lock ↔ v_home` 间线性/曲线插值；松手后若未解锁（回弹）或触发解锁，接管给弹簧物理平滑收敛至 `0.0` 或 `1.0`。
  * 结合 `Sensor.TYPE_ROTATION_VECTOR` 驱动 `wallpaperParallaxGroups` 陀螺仪视差（仅在亮屏可见时注册传感器，息屏即注销）。

### 4.3 严格的息屏与静止功耗控制
* **事件驱动帧循环**：仅在以下 3 种情况挂载 `Choreographer` 回调：① 存在未收敛的状态切换弹簧动画；② 当前状态存在持续循环动画（`repeatCount="inf"`）且 `speed > 0`；③ 正在响应手势/陀螺仪连续变化。动画收敛且静止后**立刻注销帧回调（0% GPU 占用）**。
* **`Sleep`（AOD）态冻结**：严格执行 iOS 策略，进入 `Sleep` 态动画收敛后强制渲染 1 帧静态画面即停止重绘（`speed = 0` / `birthRate = 0`），配合 HyperOS LTPO 1Hz 息屏刷新率与 `ACTION_AOD_OFFSET` 防烧屏偏移。

---

## 五、分阶段开发路线图（待确认启动）

| 阶段 | 目标 | 实机验收标准 |
| :--- | :--- | :--- |
| **阶段 1：通道原型验证** | 跑通 LSPosed 超级壁纸白名单注入 + `SystemUI` 连续进度透传 + 时钟上方透明 `Surface` 移交 | 在 HyperOS 实机上新增第 7 个超级壁纸入口；测试色块/占位图完成 AOD 透出、上滑跟手缩放，以及前景图准确遮挡锁屏时钟且无撕裂。 |
| **阶段 2：CAML 核心引擎** | 完成 `caml-core`（`.tendies`/`.ca` 导入、`bplist`、`main.caml`、`LayeredAnimation`、`ParameterizedCA`、阻尼弹簧）与基础 Skia 渲染器 | 直接导入本地 `18_ios.tendies`、`A7X_dark_and_light_wallpaper.tendies`、`iPhone_Air_Violet_AOD.tendies`，完整跑通三态、浅深色 6 状态、子层持续循环动画与景深遮挡。 |
| **阶段 3：高级图形与功耗打磨** | 补齐 `CATextLayer` / `CAShapeLayer` / `CAGradientLayer` / `CAEmitterLayer`、`CATransform3D` 透视、AGSL 滤镜、`zPosition` 视频帧及息屏功耗控制 | 复杂社区 `.tendies` 壁纸稳定 120Hz 运行，静止/AOD 状态下 GPU 渲染回调归零。 |
| **阶段 4：壁纸库 UI 与体验完善** | 完成壁纸导入管理页、多状态交互预览器（滑动条模拟 `Sleep / Locked / Unlock` 与深浅色）、诊断面板与异常兜底 | 支持一键导入任意 `.tendies` / `.ca` 并热切换，无重启生效。 |
