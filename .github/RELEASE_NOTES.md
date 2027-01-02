# MMD GO 1.2.6（Minecraft 26.2 / 26.3 / 26.4 统一发布）

> 首次基于统一单仓库 `main` 分支一次构建并发布全部 3 个 Minecraft 版本（`26.2` Fabric、`26.3` Fabric & NeoForge、`26.4` Fabric & NeoForge）。内部 Mod ID 保持 `mmdskin`，完全兼容既有配置与存档。

## 本次更新内容
- **统一单仓库架构（`main`）**：合并 `26.2` / `26.3` / `26.4` 三条分支为单一共享代码库 + 版本覆盖层（`versions/<mc_version>/`），一次编译 Rust 原生库、矩阵构建全版本模组。
- **Super Resolution 超分共存与逐顶点运动向量（实验）**：
  - 新增 `irisMotionVectorEnabled` 设置项（默认开启），在 Iris + Super Resolution 同时生效时通过 `IrisAPI.EVENT_BUS`（`BeforePassRender`）在 `upscale` 前以 `GL_LEQUAL` 深度测试叠加写入 `motion_vectors` 的 `.rg` 通道（融合相机 + 实体 + 骨骼 + 物理变形），缓解移动/转身/摆动时的 DLSS/FSR 拖影。
  - 拆分独立的 `SrVelocityFrameQueue`、`SrVelocityOverlayRenderer`、`SrMotionVectorBridge`、`IrisVertexLayout`、`IrisVelocityTracker` 与 Rust `iris_velocity.rs` 模块，保持标准 56B Iris 与非 SR 环境零开销。
  - 完善光影设置说明、游戏内说明书（`/mmdguide`）与 `README.md`，明确全部触发条件与 `VBGI` 静态抖动噪点边界。
- **界面与体验打磨**：全部模组按钮升级为无描边扁平风格 `FlatButton`，与原版/自定义界面更贴合。
- **多人联机同步与说明书**：联机同步（实验）默认改为关闭，并在游戏内说明书补齐「联机同步」专节与侧边栏自适应高度。
- **开源合规**：补充 `libjuice`（MPL-2.0）完整许可证文本、第三方许可说明与 `NOTICE` 并随 JAR 一并打包。

## 构建产物
- `MMD-GO-fabric-1.2.6-26.2.jar`
- `MMD-GO-fabric-1.2.6-26.3.jar`
- `MMD-GO-neoforge-1.2.6-26.3.jar`
- `MMD-GO-fabric-1.2.6-26.4.jar`
- `MMD-GO-neoforge-1.2.6-26.4.jar`
- 全平台 Rust 原生动态库（`windows-x64/arm64`、`linux-x64/arm64/loongarch64/riscv64`、`android-arm64/amd64`，及可用的 `macos` 产物）
