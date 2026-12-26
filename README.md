# HyperPoster

> 将 Apple iOS 原生多状态交互壁纸（PosterBoard / `.tendies` / `.ca` / `main.caml`）满血移植到小米 HyperOS 的独立渲染引擎与 LSPosed 系统桥接方案。

* **命名含义**：`HyperOS` + `PosterBoard` = **`HyperPoster`**
* **当前状态**：**阶段 1（超级壁纸通道 + 120Hz 上滑跟手 + 双 Surface 时钟景深）、阶段 2（`.tendies` / `main.caml` 核心解析与 6 状态渲染）、阶段 3（`CAGradientLayer` / `CAShapeLayer` / `CAEmitterLayer` / `CAReplicatorLayer` / `CATransform3D` / `CAFilter` / 陀螺仪视差）与阶段 4（缩略图画廊、AOD 护眼压暗调节、零闲置传感器功耗）已全部实现**。

---

## 核心特性规划

1. **原生格式直导**：直接导入 iOS `.tendies` 归档与裸 `.ca` / `.wallpaper` 目录（兼容 `LayeredAnimation` 与 `ParameterizedCA` 两代规范，原生解码 PNG / JPEG / WebP / HEIC）。
2. **完整三态 + 深浅色 6 状态**：原生打通 `Sleep (AOD)` ↔ `Locked (锁屏)` ↔ `Unlock (桌面)` 及 `Light / Dark` 昼夜双生，支持 `CASpringAnimation` 物理可打断过渡与息屏 `speed=0` 冻结省电。
3. **1:1 连续跟手形变**：通过 LSPosed 桥接 HyperOS `SystemUI` 锁屏上滑进度与息屏过渡，零延迟驱动 `ParameterizedCA`（`v_sleep / v_lock / v_home`）与陀螺仪视差。
4. **零撕裂时钟夹心景深**：借鉴 HyperOS `VideoDepthManager` 双 Surface 架构，在独立渲染进程的同一 VSync 周期内同步绘制 `Background.ca`（时钟下方）与 `Floating.ca / Foreground.ca`（时钟上方）。
5. **独立超级壁纸槽位**：通过 LSPosed 动态扩展超级壁纸白名单，不占用、不覆盖任何官方超级壁纸 APK，同时享有 HyperOS 原生全屏 AOD 透出与防烧屏位移机制。

---

## 相关文档

* **架构蓝图与开发计划**：[docs/ARCHITECTURE.md](file:///d:/develop/project/Hyperos/HyperPoster/docs/ARCHITECTURE.md)
* **iOS 多状态壁纸机制深度调研**：[iOS多状态交互壁纸实现机制深度调研.md](file:///d:/develop/project/Hyperos/iOSWallpaperResearch/iOS多状态交互壁纸实现机制深度调研.md)
* **HyperOS 4 大 APK 逆向与移植可行性调研**：[HyperOS壁纸与超级壁纸机制逆向及移植可行性调研.md](file:///d:/develop/project/Hyperos/iOSWallpaperResearch/HyperOS壁纸与超级壁纸机制逆向及移植可行性调研.md)
