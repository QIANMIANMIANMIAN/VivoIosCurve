# VivoIosCurve — iOS 动画曲线（vivo 系统桌面）

基于 LSPosed API 102 的模块，把 vivo 系统桌面（`com.bbk.launcher2`）的**应用打开/关闭/手势返回弹簧动画**
重映射为 iOS 风格的弹簧曲线（阻尼比 + 响应时长）。

## 原理

vivo 桌面 16.0.0.x 的打开/关闭应用、上滑返回等动画由 `apptransition.utils.b`（自研 SpringForce）驱动，
所有弹簧统一通过 `f(float)`（阻尼比）和 `h(float)`（刚度）配置。本模块 hook 这两个方法，
按设定强度把 (ζ, k) 向目标 iOS 曲线插值，并同步处理 `SpringAnimationBuilder` / `SpringAnimationHelper`。

| 预设 | 阻尼比 | 响应 |
|---|---|---|
| iOS 26 极速灵动 | 0.82 | 260ms |
| iOS 灵动弹簧 | 0.86 | 340ms |
| iOS 舒缓果冻 | 0.78 | 400ms |
| 疾速直达 | 0.95 | 240ms |
| 丝滑阻尼 | 0.98 | 380ms |
| 柔和回弹 | 0.72 | 420ms |
| 周-zhou 的预设 | 1.00 | 408ms |

## 使用

1. 安装 APK，在 LSPosed 中启用模块，作用域勾选「系统桌面」(`com.bbk.launcher2`)。
2. 打开模块 App 选择预设或自定义参数。
3. 重启桌面（或重启手机）后生效。
