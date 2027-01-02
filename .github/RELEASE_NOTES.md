# MMD GO 1.2.8-fix1（Minecraft 26.2 / 26.3 / 26.4 统一发布）

> 基于统一单仓库 `main` 分支一次构建并发布全部 3 个 Minecraft 版本（`26.2` Fabric、`26.3` Fabric & NeoForge、`26.4` Fabric & NeoForge）。内部 Mod ID 保持 `mmdskin`，完全兼容既有配置与存档。

## 本次更新内容
- **修复联机布娃娃开启后尸体瞬间消失/瞬移（过期初态包误消费）**：
  - `MpRagdollSyncCoordinator` 为待认领的远端 `RagdollStart` 初态包记录接收时间戳（`PendingRagdollStart`），新增 4 秒 TTL 过期校验与上一次死亡因果校验（`receivedAtMs < corpseDeathTimeMs - 1500ms` 视为旧死亡遗留包），使用原子 `remove(playerId, pending)` 丢弃过期包以避免误删并发到达的新包；`removeRemote` 补充 `corpseSyncId` 核对；发送/应用/丢弃日志补充坐标与距离信息。
  - `RagdollManager` 在已应用远端初态（`corpse.mpRemoteStart != null`）后跳过 `trackSourceEntity` 坐标回拽，避免重新把尸体拽回原实体当前坐标。
  - `MpEndToEndSyncTest` 补充旧死亡包拒绝、4 秒 TTL 过期与新包单次消费回归断言。
- **修复 `MpStunProber` 并发探测竞态（漏收第 2 个 STUN 节点）**：
  - 将命中的节点改为先写入 `ConcurrentLinkedQueue` 再调用 `countDown()`，消除唤醒后 `CompletableFuture.isDone()` 尚未置位导致丢弃并发命中节点的竞态。
- **第一人称未开「第一人称模型」同步说明补充**：
  - 在联机指南与设置选项卡（`zh_cn` / `en_us` / `ja_jp`）补充说明：玩家处于第一人称且未开启「第一人称模型」时不会发送自身姿态同步数据；同时修正联机指南中 `•` 符号单独成行的排版问题。
- **低耦合文件拆分、跨版本去重与仓库卫生清理（零行为变更）**：
  - 将 `SettingsSchema.java` 拆出 `SettingsVisualTabs.java`、`SettingsPhysicsTabs.java`、`SettingsNetworkTabs.java`；将 `MpSyncClientManager.java` 拆出 `MpPoseSmoother.java`、`MpRagdollSyncCoordinator.java`。
  - 将 `versions/{26.2,26.3,26.4}` 中重复的 `MMDCameraController.java`、`StageSelectScreen.java`、`MmdSettingsScreen.java` 上提到 `common/`（保留薄版本子类与 `CameraInputCompat.java`）。
  - 清理过时 `libjuice` 注释、`versions/26.4` 着色器注释版本标号、`README.md` 单仓描述与 `.gitignore` 重复规则。

## 测试与回归说明
- 单元回归测试在 `MC 26.2 / 26.4`（各 374 项，合计 748 项）以及 `MC 26.3`（`test :fabric:build`）全部通过。
- 双 `26.3-Fabric` 客户端局域网清场实测（日志 + 并排录屏）：Guest 死亡发送 `77` 字节 `RagdollStart` 与 Host 应用远端初态坐标完全一致（`pos=(24.50, 64.00, -22.50)`），尸体在原地倒下并在 5 秒保持期后平稳冻结，无瞬移、无消失、`Drop:0`。
- 本次未改动 `rust_engine/` 原生代码，发布 CI 可直接复用既有原生库构建缓存。

## 构建产物
- `MMD-GO-fabric-1.2.8-fix1-26.2.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.8-fix1-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.8-fix1-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.8-fix1-26.4.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.8-fix1-26.4.jar`（及 `-universal.jar`）
- 全平台 Rust 原生动态库（`windows-x64/arm64`、`linux-x64/arm64/loongarch64/riscv64`、`macos-x64/arm64`、`android-arm64/amd64`）
