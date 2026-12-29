# MMD GO 1.2.51-03（Minecraft 26.3）

> 稳定性、安全性与 CI 全面加固版本：合入 4 批代码审查修复（CI 守卫、Rust 畸形文件防护、渲染租约与缓存泄漏、玩家动画/舞台/UI 体验与配置安全），内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档。

## 本次更新内容
- **构建、CI 与双端 Loader 加固**：`build-java-universal` 改用正向平台白名单守卫并显式校验原生库产物；`restore_one` 查询 `per_page` 升至 `100`；本地构建按 `os.arch` 自动区分 `macos-arm64` / `macos-x64`；移除双端零引用的 `cloth-config` 死依赖与 NeoForge `jarJar`（修复 Fabric 专用服务端缺依赖启动失败）；NeoForge 网络通道补充 `.optional()`（支持加入未装模组服务器）；双端 `IrisRenderTargetsMixin` 补充 `require = 0`；清理 NeoForge `pack.mcmeta` 与废弃 `loom.platform`。
- **Rust 原生引擎防护**：FBX 解析增加深度/属性/解压大小上限；VMD 尾部遇 EOF 立即停止防止死循环；IK `clamp` 防御反序/非有限限制；VRM 网格校验索引与 morph target 边界；`copyIrisQuadsBatch` 判空且仅拷贝实际所需元信息；`GetBoneNames` 完整 JSON 转义；切换柔顺求解器不再烘焙当前变形姿态；共享布娃娃 `next_slot` 单调递增防撞槽穿透；地板降低/受击/爆炸自动唤醒冻结尸体；单段越界/NaN 整具协同复位；`PmxAsset` 模板重置洁净初态；`AnimationLayer` 淡入淡出改用原始 `dt`；`GpuSkinningTopology` 统一权重阈值。
- **渲染管线与泄漏修复**：Iris 模式下不兼容 draw（GPU 蒙皮/GUI/描边）逐条分流至 `bypassDraws` 防丢模；`prepareBatch()` 增加异常处理防 `TextureLease` 泄漏；`MmdRenderPipelines` 加锁并延迟释放旧管线；`boneSlot < 0` 跳过绘制防复用上一模型骨骼；Iris `Sampler1`/`Sampler2` 改用 `CLAMP_TO_EDGE`；模型/纹理仓库清理长期失败空条目；`PhysicsBudgetCoordinator` 分离真实距离与可见迟滞、去重并在重载时重置；Toon 描边乘光照衰减；`MmdSkinApi` 改用 Gson；模型关闭时联动清理 `ModelMorphCatalog` 与 `ExpressionApplicationService`。
- **安全、配置、玩家动画、舞台与 UI**：`PathConstants` / `MORPH_SYNC` / `PlayerModelSyncManager` 拦截路径穿越与空 UUID；`VIEWPOINT_SYNC` 在非单人且无 OP 权限时钳制 Reach 倍率为 `1.0`；`ModelSelectorConfig` 与 `ConfigData` 损坏 JSON 自动备份 `.corrupt.*.bak` 并补齐物理/相机有限性与上限钳制；对齐 `ragdollJointStrength` 兜底默认值至 `1.20f`；修复玩家死亡/爬行/潜行叠加/拉弓动作判定；修复 `StageAudioPlayer` 句柄泄漏、`StageAnimSyncHelper` 租约泄漏、`MMDCameraController` 状态清理与 `StageServerSessionService` 空会话回收；`SettingsNumberEditor` 支持 `Ctrl+V` 粘贴数字过滤；修复多处选择器/舞台/轮盘屏幕在矮屏与过滤下的交互问题。

## 构建产物
- `MMD-GO-fabric-1.2.51-03-26.3.jar` / `MMD-GO-fabric-1.2.51-03-26.3-universal.jar`
- `MMD-GO-neoforge-1.2.51-03-26.3.jar` / `MMD-GO-neoforge-1.2.51-03-26.3-universal.jar`
