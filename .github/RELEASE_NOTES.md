# MMD GO 1.2.7（Minecraft 26.2 / 26.3 / 26.4 统一发布）

> 基于统一单仓库 `main` 分支一次构建并发布全部 3 个 Minecraft 版本（`26.2` Fabric、`26.3` Fabric & NeoForge、`26.4` Fabric & NeoForge）。内部 Mod ID 保持 `mmdskin`，完全兼容既有配置与存档（配置自动升级至 `schemaVersion = 7`）。

## 本次更新内容
- **纯 Rust P2P 穿透引擎（完全移除 `libjuice` C 依赖）**：
  - 以纯 Rust `std` 实现替代原裁剪版 `libjuice` C 源码（共删除 45 个 C/H 文件、减少约 1.2 万行 C 代码），零额外重型异步依赖，同步更新 `NOTICE` 与 `THIRD_PARTY_LICENSES.md`。
  - 双轨并存标准 RFC 8445 ICE/STUN 与多 STUN 增强打洞（支持 Observed-Source 反射、按出口 NAT 分类、LAN 发夹弯规避、端口预测/喷洒、轻量 UPnP/NAT-PMP 映射及 TCP 同时打开回落），Windows 下兼容跳过 `WSAECONNRESET (10054)` 与多网卡回环选择。
- **多人联机稳定性与实测修复**：
  - **断线秒清与重连零丢帧**：Fabric / NeoForge 断线钩子立即广播 `TYPE_PEER_RESET`（并在 `handleHello` 首次登记前置兜底），客户端完整清理 `lastPoseSeq` / `lastMorphSeq` / `dictHash` / 布娃娃缓存与离线 `remotePeers`，彻底修复重连后姿态帧被旧序号拦截（`Drop` 飙升）的问题。
  - **应答端状态机与早熟验证竞态修复**：`MpPeerStateMachine#onProbeSucceeded` 支持从 `IDLE` / `RELAY_ACTIVE` / `RELAY_ONLY` / `P2P_PROBING` 直接切入 `P2P_DIRECT`（不重置 `P2P_GRACE` 宽限期），修复应答端提前验证成功后遇离场/死亡误发 `SUB_TEARDOWN` 的问题。
  - **应答端双 STUN 预热与早到候选缓存**：进服/切服后台异步预热 STUN 列表，应答端遇冷缓存不再退回 `stuns=none`，新增 `pendingAnswers`、`pendingSignals`（上限 64 条）与 `peerGenerations` 防过期异步回调。
- **多人布娃娃同步升级（`schemaVersion 7`）**：
  - 联机布娃娃同步开关 `mpSyncRagdoll` 默认改为关闭（旧配置 `< 7` 自动迁移为 `false`），开启后仅在倒地瞬间发送单包 `77 B` 权威初态（坐标、朝向、速度方向向量、关节强度、物理参数与随机种子），掉落全程 0 持续带宽。
  - 按 `(UUID, corpseSyncId)` 隔离多玩家尸体 ID、消费式读取防止二次死亡瞬移、补齐旧版 `37 B` 包兼容与 `closeEyesOnDeath` 同步，并清理遗留死字段。
- **全面安全审计修复（23 项 + 返工加固）**：
  - 修复 `SrVelocityOverlayRenderer` 在 Reversed-Z 深度约定下的判定错误，改为基于纯 `srProjMatrix` 判定并传入队列。
  - 同步补齐 26.2 / 26.4 `MmdGpuDrawDevice#prepareBatch` 纹理租约泄漏与 `encoder.submit()` 异常保护、`LocalPlayerRenderContributor` 空指针与 Vivecraft VR 切换崩溃保护。
  - 补齐 `MpSyncServerRegistry` 全包令牌桶限流、`MpP2pCrypto` 双向独立派生密钥与滑动窗口抗重放、PMX 纹理路径越界与 NTFS ADS（`:`）拦截、FBX 64 位属性数截断前校验、Bullet 越界/空指针防御、`PHYSICS_CONFIG` 原子更新等安全与并发加固。

## 构建产物
- `MMD-GO-fabric-1.2.7-26.2.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.7-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.7-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.7-26.4.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.7-26.4.jar`（及 `-universal.jar`）
- 全平台 Rust 原生动态库（`windows-x64/arm64`、`linux-x64/arm64/loongarch64/riscv64`、`macos-x64/arm64`、`android-arm64/amd64`）
