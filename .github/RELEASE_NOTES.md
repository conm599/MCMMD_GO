# MMD GO 1.2.51-01（Minecraft 26.3）

> 维护更新版本：补齐多人联机通道探测守卫与多场景单元测试，修复 VR 相关崩溃/NaN 边界问题，并将 VR / Vivecraft 集成标注为当前暂不支持/暂停优化（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容

### 1. 多人联机同步防护与场景测试
- 在 `MmdSkinNetworkPack` 新增 `canSend()`（Fabric `ClientPlayNetworking.canSend` / NeoForge `hasChannel`），对客户端全部发包入口与进服钩子（`FabricClientRuntimeHooks.onJoin` / `NeoForgeClientRuntimeHooks.onPlayerLoggedIn`）增加通道探测守卫，避免在未安装本模组的原版服务器或局域网环境下发送无效同步包。
- 新增 `MultiplayerSyncScenariosTest`（4 项场景单测），覆盖双端装模组、局域网联机、单端装模组连原版服务器等场景。

### 2. VR / Vivecraft 状态标注与基础崩溃防护
- 在 `README.md` 与设置界面 `SettingsSchema.java`（`vrEnabled` 选项说明与警告）中明确标注：VR / Vivecraft 集成目前无法继续优化适配、暂不支持。
- 修复 Vivecraft 26.3 下 `VRArmHelper.renderVRHands` Mixin 描述符匹配（`@Coerce` + 完整 10 参数 `I` 返回值描述符）与 `toggleVRState` 期间 `vrdata_world_render` 空指针防护。
- 在 Rust 引擎 `rust_engine/src/vr/vr_ik/hand_pose.rs` 的 `clamp_scalar` 中增加 `!value.is_finite()` / `!limit.is_finite()` 防护，避免异常浮点输入导致原生锁中毒崩溃。

## 构建产物
- `MMD-GO-fabric-1.2.51-01-26.3.jar` / `MMD-GO-fabric-1.2.51-01-26.3-universal.jar`
- `MMD-GO-neoforge-1.2.51-01-26.3.jar` / `MMD-GO-neoforge-1.2.51-01-26.3-universal.jar`
