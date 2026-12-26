# AndroidAutoHook v1.4.0

解除 OriginOS 底层与系统设置对 Android Auto 的双重封锁：

1. **解除 `com.vivo.daemonService`（`_V_SLService`）底层启动拦截（核心修复 `error code 102`）**：
   - 拦截 `com.vivo.daemonService` 中注册的 `ActivityController` Binder Stub 的 `activityStarting` 回调；
   - 检测到启动目标为 `com.google.android.projection.gearhead` 时直接返回 `true`（放行），跳过 `startIndex: 6 (Android Auto Intercept)` 拦截器。
2. **保留系统设置五路拦截与直达设置页**：
   - 在 `com.android.settings` 中拦截「更多连接 / 其他网络与连接 → Android Auto」点击与地区限制弹窗，直接拉起 `IA_SETTINGS` / `DefaultSettingsActivity`。

作用域需勾选：`com.android.settings` 与 `com.vivo.daemonService`。
