# MMD GO 1.1.0（Minecraft 26.4）

> 正式更名为 **MMD GO**（兼容说明：内部 Mod ID 仍保持 `mmdskin`，原有配置、模型目录与存档完全兼容，无需迁移）。

## 重点更新

### 1. 品牌与产物统一更名为 MMD GO
- Fabric 与 NeoForge 模组显示名统一更新为 **MMD GO**（修复 NeoForge 遗留的旧显示名 `3D Skin Layers`）。
- 构建产物统一为 `MMD-GO-fabric-1.1.0-26.4.jar`、`MMD-GO-neoforge-1.1.0-26.4.jar` 及对应 `-universal.jar`。
- 设置界面标题与键位分类（`zh_cn` / `en_us` / `ja_jp`）统一为 **MMD GO**。
- 重构 `README.md`，前置项目简介、开源目的与功能说明，将贡献者与致谢移至文末。

### 2. 全新自定义设置界面（`MmdSettingsScreen`）
- 新增 **普通 / 高级** 双模式切换与实时搜索过滤。
- 新增全局质量预设（低 / 中 / 高 / 最高）与远距 LOD 预设，支持自定义微调徽章。
- 滑块右侧数值框支持**点击直接键盘输入精确小数**（整数项自动禁止输入小数点），并修复编辑中直接点击重置/预设时被旧草稿覆盖的问题。
- 新增截断提示与警告的鼠标悬停 Tooltip。
- 修复高 GUI 缩放下打开高级设置时预览面板高度与 `Math.clamp` 越界崩溃（`IllegalArgumentException`）、裁剪区外点穿、禁用子项仍可点击、「全部重置」漏清生物替换以及 `saveAndClose()` 漏同步 `lodPreset` / 区间归一化等问题。

### 3. Iris 光影管线与渲染性能大幅升级
- 将 Iris 56B 退化四边形展开与切线计算下沉至 Rust `rayon` 并行执行（`copy_iris_quads`），并进一步升级为**按模型批量展开**（`copy_iris_quads_batch`），大幅减少 JNI 往返与锁竞争。
- 光影模式下跳过冗余的 28B CPU 顶点缓冲上传（仅在回退或旁路绘制时按需懒上传）。
- 移除微面剔除（避免五官与薄饰品破洞），保留按距离与帧间隔的局部空间复用。
- 强化 `SubmitState` 渲染状态去重（含 `lastIndexType` 校验与管线切换时重置 uniform/sampler 缓存），批量打包整帧 uniform 上传。
- 调试 HUD 新增 GPU / CPU 蒙皮绘制数统计，并修复复用帧计数闪烁问题。
- 修复第一人称无头冻结尸体在切换视角后 `StaticIrisCorpse` 漏失效（`commandRevision` / `indexCount` / 头部掩码变更刷新）。
- 修复冻结尸体在光影开关切换时不同步蒙皮后端导致冷暖色调不一致的问题；同时在 Rust 切换蒙皮后端时立即重建顶点基线或补跑一次 CPU 蒙皮，彻底防止双向切换爆裂。

### 4. 布娃娃系统与 Rust 核心引擎深度优化
- 新增 `RagdollTemplate` 缓存，消除死亡瞬间重复全顶点分析模型导致的掉帧。
- 尸体冻结后同步冻结软体物理并彻底短路 `tick_animation_internal()` 与 `step()`，大幅降低多尸体开销。
- Bullet3 Release 编译开启 `-O3` 与 `BT_NO_PROFILE`。
- 拆分 `NativeRuntime` 读写锁、非 VRM 模型跳过冗余 `*_raw` 写入、蒙皮热路径借用 `&Mat4`。
- `BoneSet` 引入世代号 `visited_gen`、`Vec<bool>` 掩码与 IK 查表；`IkSolver` / `AnimationLayer` 减少热路径堆分配；`arm_avoidance` 预缓存逆矩阵；`MMDPhysics` 优化刚体质量缓存、布料掩码与子集插值。
- 新增 `uvs_raw_dirty` 脏标记、刚体/四元数快速求逆、`StaticRenderCache` 静态渲染缓存与 `RagdollWorldInteraction` 零分配流体采样池（`WorldScratch` 按 75% 负载自动扩容）。
- 调整默认布娃娃参数：`ragdollJointStrength = 1.20`，默认开启 `ragdollRandomPhysicsEnabled`（区间 `0.20 ~ 1.70`）。
- 新增实验性性能选项：同屏高精度模型上限、远距 LOD 预设与视锥体剔除开关。
- 修复 NeoForge 客户端 tick 中重复调用 `PlayerViewpointSyncService.onJoin()` 的问题。

## 平台说明
- 本分支（`port/26.4`）提供 **Fabric** 与 **NeoForge** 双端版本。
