# MMD GO 1.2.8（Minecraft 26.2 / 26.3 / 26.4 统一发布）

> 基于统一单仓库 `main` 分支一次构建并发布全部 3 个 Minecraft 版本（`26.2` Fabric、`26.3` Fabric & NeoForge、`26.4` Fabric & NeoForge）。内部 Mod ID 保持 `mmdskin`，完全兼容既有配置与存档。

## 本次更新内容
- **服务器同端口 UDP STUN 与无 UDP 自动降级 TCP 中转**：
  - 专属服务器（Fabric / NeoForge）在 `SERVER_STARTED` 时绑定游戏服务器同端口 `server.getPort()` 作为 UDP STUN 应答端口（不再随机开端口），并通过仅服务端可下发的 `TYPE_SERVER_META = 11`（3 字节，`SERVER_SENDER_UUID` 校验）通知客户端。
  - 客户端将服务器同端口 STUN 作为最高优先级进行探测，静默时自动回落公共 STUN 池；若对公网/非私有地址全部 STUN 均无响应，立即跳过 UDP ICE 探测并平滑降级为 MC 服务端 TCP 中转。
  - 补充 `MpStunResponder` 绑定日志级别为 `INFO` 与 `MpStunProber.isPrivateOrLoopbackHost` 地址判定，优化 `setGameServerStun` 在主机/端口未变时避免无效 `invalidate()`。
- **第一人称未开「第一人称模型」A-Pose 修复**：
  - 当玩家处于第一人称视角且未开启「第一人称模型」时，暂停广播未更新的 `Usage.ENTITY` 姿态，并在切入时发送一帧 11 字节空关键帧通知对端立即清除骨骼覆盖，退回自然本地动画（保持 P2P 链路不断线）；按 `F5` 切回第三人称后自动恢复实时姿态同步。
- **文档与鸣谢整理**：
  - 更新「自定义骨骼同步」「P2P 直连」设置项说明及联机指南（`zh_cn` / `en_us` / `ja_jp`），写明第一人称同步策略、服务器同端口 UDP STUN 及无 UDP 自动降级 TCP 中转行为。
  - 将已于 `v1.2.7` 完全移除的 `libjuice` 移至 `ACKNOWLEDGMENTS.md` 的「历史鸣谢」。

## 测试与回归说明
- `common` 单元回归测试在 `MC 26.2 / 26.3 / 26.4` 均已通过（各 374 项，合计 1122 项全部通过）。
- 双 `26.3-Fabric` 客户端实测接入升级后的远程服务器：首帧通过服务器同端口 UDP STUN 建连（初始 RTT 21ms/23ms，稳定后 8ms~10ms），第一人称未开模型时对端收包归零且自然待机无 A-Pose，`F5` 来回切换第三人称/第一人称全程不断线。
- 本次未改动 `rust_engine/` 原生代码，发布 CI 可直接复用 `v1.2.7` 原生库构建缓存。

## 构建产物
- `MMD-GO-fabric-1.2.8-26.2.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.8-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.8-26.3.jar`（及 `-universal.jar`）
- `MMD-GO-fabric-1.2.8-26.4.jar`（及 `-universal.jar`）
- `MMD-GO-neoforge-1.2.8-26.4.jar`（及 `-universal.jar`）
- 全平台 Rust 原生动态库（`windows-x64/arm64`、`linux-x64/arm64/loongarch64/riscv64`、`macos-x64/arm64`、`android-arm64/amd64`）
