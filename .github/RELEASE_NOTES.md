# MMD GO 1.2.9（Minecraft 26.2 / 26.3 / 26.4 统一发布）

> 基于统一单仓库 `main` 分支一次构建并发布全部 3 个 Minecraft 版本（`26.2` Fabric、`26.3` Fabric & NeoForge、`26.4` Fabric & NeoForge）。内部 Mod ID 保持 `mmdskin`，完全兼容既有配置与存档。

## 本次更新内容
- **修复死亡状态进服循环坠落与死亡态第一人称无头遮罩**：
  - `FirstPersonSession#desktopRequested` 补充 `!player.isDeadOrDying()` 判定，避免死亡中的本地玩家继续启用第一人称头部隐藏遮罩（无头渲染）。
  - `LocalPlayerRenderContributor`（`26.2` / `26.3` / `26.4`）在 `MmdSnapshotFactory.capture(...)` 后二次检查 `shouldSuppressEntityRender(player)`，消除登记尸体当帧漏画一帧本体的问题。
  - `RagdollManager` 与 `CorpseRecord` 新增 `localAliveObserved` / `localJoinedDead` 与 `joinDeadFreezePending`：当玩家刚进世界就已经处于死亡状态时（服务端可能尚未下发地形区块），该具尸体改用本地脚底地面平面（`params[16] = 0`、`params[0] = 0`）并清零初速度，保留 1 秒（`JOIN_DEAD_FREEZE_DELAY_MS = 1000L`）自然塌倒物理后再永久冻结，且不向外广播旧死亡包；复活后正常死亡仍走完整物理流程。

## 测试与回归说明
- 单元回归测试与编译在 `MC 26.2 / 26.3 / 26.4`（各 374 项，合计 1122 项全部通过，0 失败；含 `26.3` `:fabric:jar` 及 `26.3 / 26.4` `:neoforge:compileJava`）。
- 实机验证：
  - 单人 `AI` 存档死亡重进：1000ms 本地地面塌倒后准时冻结，零逐出、零循环、零无头遮罩，复活后可见尸体自然平躺在草地上。
  - 双 `26.3-Fabric` 客户端局域网联机：验证进服即死亡冻结、复活恢复第一人称、再次死亡正常启用真实布娃娃物理。
- 本次未改动 `rust_engine/` 原生代码，发布 CI 可直接复用既有原生库构建缓存。

## 构建产物
- `MMD-GO-fabric-1.2.9-26.2.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.9-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.9-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.9-26.4.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.9-26.4.jar`（及 `-universal.jar`）
- 全平台 Rust 原生动态库（`windows-x64/arm64`、`linux-x64/arm64/loongarch64/riscv64`、`macos-x64/arm64`、`android-arm64/amd64`）
