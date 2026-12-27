# MMD GO 1.2.0_fix2（Minecraft 26.4）

> 多生物群体性能、内存泄漏、上限闪烁与动作系统（拉弓/挥剑）综合修复版本，并包含 CI 原生库跨分支缓存优化（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容

### 1. 群体渲染性能与内存泄漏修复
- **消除 GPU 蒙皮每帧重传风暴**：
  - Rust 侧新增 `animation_morph_evaluation_enabled` 开关（保留静态/常驻 Morph、自动眨眼与布娃娃死亡闭眼）及 `1/255` 浮点微抖量化；超出 `highPrecisionModelLimit` 的群体生物跳过 `default_anim_new` VMD 的连续 Morph 轨道。
  - `MmdGpuDrawDevice` 改用全局可复用单块 `sharedVertexUploadStaging`（仅 GPU 蒙皮分支），彻底消除每帧重复 `ByteBuffer.allocateDirect` 堆外分配抖动；CPU 蒙皮 / Iris 回退路径继续保留每网格独立 staging。
  - `copy_gpu_frame_vertices` 接入 `rayon` 并行编码（顶点数 ≥ 4096 时启用），保持逐字节一致输出与源顶点越界报错。
- **大幅削减 DrawCall**：
  - `MAX_PALETTE_BONES` 由 `48` 提升至 `96`（Rust / Java / VSH 锁步对齐），以纳西妲实测模型为例单模 DrawCall 从 `55` 降至 `27`（-50.9%），且 `boneBuffer` 显存反而略降。
  - 超出高精度上限的群体生物自动跳过 `TOON_OUTLINE` 描边 DrawCall。
- **模型池与热路径优化**：
  - `ModelRepository.disposeEntry` 补齐 `animations.invalidate(...)` 防止句柄泄漏，Rust 侧新增只读 `Arc<VmdAnimation>` 共享缓存。
  - Bullet3 物理改为懒初始化；`ModelInfo` 移除渲染主线程 5 秒自动扫盘并改 O(1) 哈希查找；`MmdRenderRouter` 视锥剔除升级为圆锥余弦判定；`MmdModelInstance` 缓存 `physicsEnabled` / `ridingMode` / `animationMorphEvaluationEnabled` 减少冗余 JNI 与锁争抢；拆分模型与贴图独立加载线程池。

### 2. 低帧率闪烁与上限调度修复
- `ModelRepository.evictUnused()` 升级为 **「渲染帧号 + 5 秒冷却时间」双保护**，修复低 FPS (< 20) 或卡顿连跑多个 client tick 时误销毁屏幕内活跃模型、闪回原版并反复重载的死循环。
- `PhysicsBudgetCoordinator` 补上 `modelInstanceId` 稳定平局键、`0.80` 距离迟滞带与统一的 `isVisibleAllowed(...)` 准入，与 `FrameRenderQueue` 对齐“活体优先于尸体”并消除边界错帧闪烁。
- `MmdFrameUpdater` 新增 `markSkipped(...)`，修复预算超限与已初始化模型回视野时击穿动画 LOD 降频的问题。

### 3. 动作系统修复（拉弓 & 挥剑）
- **拉弓保持**：修复新版 `default_anim_new/itemActive_minecraft.bow_Left_using.vmd` 后半段（`f=35..54`）自动放手的缺陷，延展 `f=34` 满弓姿态至 `f=9000`，并通过一次性 `.bow_hold_v1` 标记自动更新已解压旧文件。
- **挥剑兼容与完整收尾**：剑类判定升级为优先 `ItemTags.SWORDS`（兜底 `endsWith("_sword")`），非铁剑缺专属动作时自动复用新版挥剑动作；新增 `layer1OneShotSwing` 让 32 帧挥剑完整播完再收层、连砍上升沿立即重播（拉弓与喝水/吃东西松手仍立即收手）。
- 修复 `MmdAnimationIntent` 与 `MmdAnimationIntent$Action` 之间的循环静态初始化隐患。

### 4. CI 构建优化
- `.github/workflows/build-mod.yml` 新增 `prepare-natives` 任务按 `HEAD:rust_engine` 树哈希跨分支缓存全平台原生库，命中后直接跳过冗余 Rust 编译；`libc++_shared.so` 随 Android artifact 打包，移除 Java 构建阶段多余的 NDK 安装。

## 重要提示
- 本版本 `MAX_PALETTE_BONES` 已升级至 `96`，请使用完整发布包（配套最新原生库）。

## 构建产物
- `MMD-GO-fabric-1.2.0_fix2-26.4.jar` / `MMD-GO-fabric-1.2.0_fix2-26.4-universal.jar`
- `MMD-GO-neoforge-1.2.0_fix2-26.4.jar` / `MMD-GO-neoforge-1.2.0_fix2-26.4-universal.jar`
