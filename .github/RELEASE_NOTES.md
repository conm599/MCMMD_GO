# MMD GO 1.2.5（Minecraft 26.3）

> 重大性能架构升级与布娃娃稳定性修复版本：新增「极低 / MAX」画质预设、严格安全键同材质合批与共享骨骼槽位、`Arc<PmxAsset>` 只读静态资产共享、两段拆分多模型并行物理（Bullet3 `BT_THREADSAFE=1`），并修复布娃娃倒地裙摆撕裂/拍平大平面问题（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容

### 1. 简单设置新增「极低 / MAX」画质预设
- 预设栏升级为 **6 档（极低 / 低 / 中 / 高 / 最高 / MAX）**，支持常规单行与窄屏自动换行响应式排布，补齐中/英/日三语词条。
- **极低（`ULTRA_LOW`）**：以保 FPS 为第一优先（同屏 4 人、物理 1 人、仅本地玩家高精度、物理距离 6 格、加载距离 20 格、中/远距降频 4/12 帧、布娃娃自动冻结、Iris 抽样最高省电），保持 GPU 蒙皮与视锥体剔除开启。
- **MAX（`MAX`）**：将所有人数、物理、距离与采样滑块拉至上限（同屏 128 人、物理 64 人、物理距离 128 格、加载距离 256 格、中/远距满帧 1 帧、关闭高精度限制、交互高档、Iris 抽样关闭）。

### 2. 阶段 1：合批、共享骨骼槽位与 LOD 错峰
- **严格安全键材质合批**：在 GPU 拓扑构建中新增 `GpuMaterialMergeKey`，仅在同时满足 **可见（未在 `hiddenMaterials` 隐藏）+ 不透明 + 不受任何材质 Morph（含全局 `material_index < 0`）影响 + 同贴图 + 同 `materialColor` + 同双面/描边/脸部标记 + 骨骼并集 ≤ 96** 时合并子网格；动态切换材质显隐引起合批布局平移时，Java 侧通过 `(materialId, firstIndex, indexCount, paletteOffset, paletteCount)` 自动触发拓扑重建，保证 GPU 缓冲与 draw command 严格同代（普通材质 Morph 不误触发重建）。
- **共享骨骼 UBO 槽位 & 释放多余 staging**：Rust 按规范化骨骼集去重复用 `palette_offset`；Java 侧新增 `BoneSlotPlan` 与 `packUniqueBonePalettes`，`SubmitState` 缓存 `lastBoneBuffer` / `lastBoneSlot` 跳过重复绑定；GPU 蒙皮路径释放多余 `indexStaging`（并在描边索引上传后清空源引用），Iris Java 回退分支补上 `indexStaging != null` 防御。
- **动画 LOD 错峰分摊**：基于稳定 `modelInstanceId` 对远距降频实体进行错峰；同时修复新实体首帧可能被 LOD 跳过导致的短暂 T-pose。

### 3. 阶段 2：PMX 只读静态资产共享（`Arc<PmxAsset>`）
- `MmdModel` 8 个只读大表（顶点/索引/权重/材质/子网格/贴图路径/刚体/关节）与 `Morph` 5 个只读偏移表统一 `Arc` 化。
- Rust 按 `(path, len, modified)` 缓存 `Weak<PmxAsset>`：同款角色仅解析 1 次、共享静态几何体/静态 UV 缓存与懒构建的默认 GPU 拓扑；所有同款实例释放后自动回收堆内存。
- `BoneSet` 与 `MorphManager` 新增 `clone_with_new_id()`，确保克隆实例拥有唯一管理器 ID，杜绝动画层绑定缓存 ABA 串骨。

### 4. 阶段 3：路线 A2（两段拆分多模型并行物理）
- `build.rs` 启用 Bullet3 **`BT_THREADSAFE=1`**，并通过 32 个带刚体/关节独立物理世界 × 500 帧 `rayon` 并发压测（零崩溃、零 NaN、零 C++ 对象泄漏）。
- `tick_animation_internal` 拆分为 `tick_pre_physics`（主线程同步求值动画/Morph/主骨骼，保证手持物与骑乘 0 延迟）+ `UpdateModelsPostPhysicsBatch`（单次 JNI 按模型 `rayon` 并行推进独立物理与蒙皮，内层蒙皮强制串行防抢线程，共享布娃娃世界留在主线程串行）。
- 修复并加固冻结尸体短路守卫：`UpdateModelsPostPhysicsBatch` 统一传 `elapsed_override = None`，`tick_post_physics` 顶部拦截 `ragdoll_frozen`。

### 5. 布娃娃倒地裙摆撕裂 / 大平面修复
- 新增 `MMDPhysics::ragdoll_active` 标记（在 `enable_ragdoll`、`disable_ragdoll` 与 `init_physics` 懒初始化时同步）：倒地态跳过基于站立 `-Y` 假设的 `resolve_leg_cloth_collisions` 硬投影与 `riding_proxy_active` 骑乘腿部代理。
- 对有父骨链（`parent_index >= 0`）的 `PhysicsMode::Physics` 动态布料骨加入最大拉伸距离球面硬钳制（保留旋转），杜绝挤压穿透时裙子被扯成大平面。
- 进入布娃娃瞬间调用 `clear_dynamic_velocities()` 清零动态刚体线速度/角速度与残余惯性。

## 重要提示
- 本版本新增批量 JNI 接口（`UpdateModelPrePhysics` / `UpdateModelsPostPhysicsBatch`）并启用 `BT_THREADSAFE=1`，请使用完整发布包（配套最新原生库）。

## 构建产物
- `MMD-GO-fabric-1.2.5-26.3.jar` / `MMD-GO-fabric-1.2.5-26.3-universal.jar`
- `MMD-GO-neoforge-1.2.5-26.3.jar` / `MMD-GO-neoforge-1.2.5-26.3-universal.jar`
