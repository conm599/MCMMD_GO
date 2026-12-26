# MMD GO 1.2.0（Minecraft 26.4）

> 三端统一大版本更新（内部 Mod ID 仍保持 `mmdskin`，原有配置、模型目录与存档完全兼容）。

## 本次更新内容

### 1. 界面体验、品牌统一与国际化
- 统一 `MMD GO` 品牌名称（包含键位说明等文档文案），设置界面与轮盘视觉风格统一收口。
- 补齐 `zh_cn.json` / `en_us.json` 完整对称国际化（共 **1145** 条键位），清理 `ActionWheelConfig` 与 `AnimationSelectionScreen` 残留硬编码中文。
- 新增文案模式切换（**简易 / 严谨**），重排普通 / 高级设置分区，并在高级模式中开放 5 项布娃娃物理参数供进阶调整。
- 补齐 NeoForge `IConfigScreenFactory` 入口，统一两端配置目录为小写 `mmdskin`（NeoForge 兼容读取旧 `MmdSkin` 目录并在双目录并存时输出警告日志）。
- 补齐 **3 个内置新动作选择槽位**：`铁剑挥砍`（`itemActive_minecraft.iron_sword_Right_swinging`）、`拉弓`（`itemActive_minecraft.bow_Left_using`）与 `饮用`（`Drink`），默认规则指向 `NEW` 内置动作。
- 修复设置界面滑块/列表 scissor 裁剪抢点击、`/` 聚焦搜索框误输字符、`MaterialVisibilityScreen` 窄屏底栏溢出，以及 `ConfigWheelScreen` 打开表情轮盘时的按键串台问题。
- 修复 `SettingsPresets.ULTRA` 误关视锥体剔除的问题（恢复为开启）。

### 2. 玩法补齐与安全性加固
- 生物模型替换补齐动画意图驱动，不再僵直滑行；`applyModelConfig` 补齐 `hiddenMaterials` 与眼球追踪参数持久化并同步至第一人称实例。
- 动作轮盘新增「停止动作 / 恢复站立」槽位并接通 `syncAnimStop`，补齐独立未绑定快捷键与动态重载；修正外圈悬停判定半径。
- 多人舞台缺包时提示明确缺失清单、房主不在渲染距离内优化名称兜底，并收紧舞台邀请/中继安全白名单。
- `RagdollSharedWorldSync` 的 8 处空 `catch (Throwable ignored)` 收窄为 `catch (RuntimeException | LinkageError)` 并增加单次限流告警日志；`RagdollManager.enableRagdollOn` 幂等重置基准重力，避免二次启用累乘或锁死为 `0`。
- 并发与原生安全加固：修复 `static_render_cache` 静态 UV 污染、`AnimationLayer` 缓存键裸指针 ABA 风险（改为递增唯一 `instance_id`）、`ModelRepository` 锁与回收、GPU/Iris `ByteBuffer` 身份校验与调色板溢出防护、`TextureRepository` 上传前显存预算驱逐、`NeoForgeClientRuntimeHooks` 服务端线程与 `CameraMixin` 双重更新修复，以及 Rust 多处 `.unwrap()` / `is_finite` / 空指针 / 异常回滚加固。

### 3. 性能优化
- 不透明绘制按管线/状态排序减少切换，骨骼调色板按模型合批上传，纹理上传增加单帧预算。
- 描边索引按需懒构建，`Iris` 批量复用签名补齐 `materialRevision` 与 `packedLight`（保留隔帧复用收益）。
- Rust 侧 `copy_frame_vertices` 与 VRM 贴图导出并行化，VMD 预编译 `track -> bone index`，缓存静态 `mid_uv` 与 UV 导数。

### 4. CI、代码卫生与开源合规
- 整理 CI 发布工作流：`build-java-neoforge` 移除无用 Rust 工具链安装并补齐 `android-arm64` 原生库拷贝；`build-java` 清理无效 NeoForge 上传步骤；`build-java-universal` 补上 NeoForge 通用版构建（`continue-on-error: true`）。
- 清理 6 个零引用死文件（`IrisCompat`、`VRHandRenderer`、`StagePlaybackPlan`、`AssetsUtil`、`BoneSyncManager`、`BoneSyncNetworkHandler`）及对应无效网络发送器绑定。
- 同步 `NOTICE` 至 Bullet3，并在 `THIRD_PARTY_LICENSES.md` 补齐 `JLayer`（LGPL-2.1）、`Cloth Config`（LGPL-3.0）、`babylon-mmd` 与 DDS 说明，去重设计参考条目。

### 5. 自动测试
- Java 单测：**295/295** 通过；Rust 单测：**169/169** 通过。

## 构建产物
- `MMD-GO-fabric-1.2.0-26.4.jar` / `MMD-GO-fabric-1.2.0-26.4-universal.jar`
- `MMD-GO-neoforge-1.2.0-26.4.jar` / `MMD-GO-neoforge-1.2.0-26.4-universal.jar`
