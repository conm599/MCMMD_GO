# MMD GO 1.2.51（Minecraft 26.3）

> 维护与问题修复版本：修复 MC 26.3（SDL3 `TextInputManager`）下自研设置界面数字输入框无法直接输入字符的问题，收窄开光影打开背包时的静态 Iris 尸体缓存清理条件，并完成 11 阶段核心大文件模块化拆分（零对外 API 破坏，内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容

### 1. 设置界面数字输入框无法输入修复（SDL3 / 中文输入法兼容）
- **根因**：MC 26.3 切换到 SDL3 `TextInputManager`，自绘数字输入框不是 `EditBox`，未调用 `onTextInputFocusChange` 开启文本输入，导致 `charTyped` 不触发而物理按键退格/回车/Esc 仍生效。
- 在 `SettingsNumberEditor.handleKeyPressed` 中直接按 `InputConstants` 显式 `switch` 映射主键盘/小键盘 `0–9`、`.`、`-`（兼容 SDL 不连续 scancode，排除 Ctrl/Alt/Shift 组合键），同步支持中文输入法下直接输入且不弹候选框。
- 新增 `pendingSuppressChar` 单字符去重机制，防止输入法或 `charTyped` 重复输入；并在 `MmdSettingsScreen` 覆写 `isInputCaptured()`，编辑数字时拦截全局快捷键。
- 新增 `SettingsNumberEditorTest` 单元测试覆盖数字输入、防双输去重、退格、Esc 取消与回车钳制 Toast。

### 2. 开光影背包 PiP 渲染细节优化（Stage 6.5）
- 将 `MmdGpuDrawDevice` 中的 `irisCoordinator.clearStaticIrisCorpses()` 收窄为仅在 `!isTargetOverride` 时触发，避免开光影打开背包（PiP 离屏渲染）时误清冻结尸体的静态 Iris VBO。
- 清理 `RagdollManager` 与 `MmdDrawUniformPacker` 中遗留的未使用导入、局部变量和冗余比较器副本。

### 3. 核心模块结构拆分（Stage 1–11，纯结构重构）
- **Rust 引擎**：拆分为子模块目录 `physics/mmd_physics/`、`model/runtime/`（含 `animation.rs`、`skinning_topology.rs`、`asset.rs`）、`model/vrm_extensions/`、`jni_bridge/render_data/`、`vr/vr_ik/`、`ragdoll/`（`template.rs`、`impulse.rs`、`world_interaction.rs`）。
- **Java 端**：拆分 `MmdGpuDrawDevice`（`GpuMesh`、`MmdDrawUniformPacker`、`IrisCorpseBatchCoordinator`）、`RagdollManager`（`CorpseRecord`、`CorpseFreezeController`、`RagdollNativeGateway`、`CorpseModelLifecycle`、`CorpseRenderSubmitter`）与 `MmdSettingsScreen`（`SettingsNumberEditor`、`SettingsPreviewPanel`、`SettingsRowRenderer`）。
- 全量离线测试通过：Rust debug/release `179/179`，Java `81 套件 / 320 测试 / 0 失败`。

## 重要提示
- 本版本仍沿用 `1.2.5` 的原生库接口（含 `UpdateModelPrePhysics` / `UpdateModelsPostPhysicsBatch` 与 Bullet3 `BT_THREADSAFE=1`），请使用完整发布包。

## 构建产物
- `MMD-GO-fabric-1.2.51-26.3.jar` / `MMD-GO-fabric-1.2.51-26.3-universal.jar`
- `MMD-GO-neoforge-1.2.51-26.3.jar` / `MMD-GO-neoforge-1.2.51-26.3-universal.jar`
