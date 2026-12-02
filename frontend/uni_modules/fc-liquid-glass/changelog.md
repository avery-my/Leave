## 1.0.0（2026-09-24）
首版发布，适配全端。
## 2.1.0（2026-09-22）

- Android 13+：接入 Gradle 依赖 `com.qmdeve.liquidglass:core`（AndroidLiquidGlassView），AGSL RuntimeShader 实现真·液态玻璃（实时折射 + 色散）
- 新增 Kotlin 混编包装类 FcLiquidGlassView.kt，UTS 胶水层按 API 版本分流：33+ 真液态玻璃，<33 降级 FcGlassBlurView
- 新增 prop：dispersion（色散 0~1，仅 Android 13+ 生效）
- 注意：Android 13+ 真液态玻璃需制作自定义基座后生效（Gradle 远程依赖不在标准基座内）

## 2.0.0（2026-09-22）

- 架构重构为标准模式 UTS 组件
- iOS：改用系统内置 glass-effect-view（iOS26 液态玻璃 / 以下降级毛玻璃）
- Android：新增 UTS 原生插件 FcGlassBlurView，实时背景高斯模糊（API31+ RenderEffect / 低版本 StackBlur）
- Web：CSS backdrop-filter 毛玻璃
- 新增 props：glass-style、interactive、tint-color、overlay-color

## 1.0.0（2026-09-22）

- 首次发布（纯 CSS 近似方案）
