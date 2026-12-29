# MMD GO 1.2.51-04（Minecraft 26.3）

> 手臂避让与 CI 发布修复版本：修复手臂避让距离偏移双重叠加问题并将默认值对齐为 `0.00`，同时让 macOS runner 排队取消不再阻塞其余平台发布（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容
- **手臂避让修复**：移除 `arm_avoidance.rs` 对 `user_distance_offset * 0.45` 弧度的重复叠加，滑条现在仅线性调整安全裕量距离（`max(0.04, 0.26 + offset * 0.45)`），不再在空手/未接触时强行常驻外八，负值也可自然贴近身体。
- **默认值对齐 `0.00`**：Rust 与 Java（`ConfigData`、`ConfigManager`、`IPhysicsConfig`、`SettingsSchema` 及 `NaN` 兜底）统一改为默认 `0.00`。
- **CI 发布容错**：`release` 任务改为校验除 macOS 外的全部 8 个原生平台与主模组包；当 GitHub `macos-latest` 队列取消时自动跳过 macOS 与 universal 包并在发布说明中标注，不再阻塞 Windows / Linux / Android 正常发布。
- **包含 `1.2.51-03` 全部稳定性加固**：4 批代码审查修复（CI 守卫、移除死依赖 `cloth-config`、NeoForge `.optional()`、Rust 畸形文件防护、渲染租约与缓存泄漏、玩家动画/舞台/UI 与配置安全）。

## 构建产物
- `MMD-GO-fabric-1.2.51-04-26.3.jar`
- `MMD-GO-neoforge-1.2.51-04-26.3.jar`
