<p align="center">
  <img src="common/src/main/resources/assets/icon.png" alt="MCMMD！GO" width="148" />
</p>

<h1 align="center">MCMMD！GO</h1>

<p align="center">
  <strong>把 MMD / VRM 角色模型、动画、实时物理与布娃娃带进 Minecraft 26.x 的高性能开源模组</strong>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue.svg" alt="License: GPL v3" /></a>
  <img src="https://img.shields.io/badge/Minecraft-26.3-55AA55.svg" alt="Minecraft 26.3" />
  <img src="https://img.shields.io/badge/Loader-Fabric%20%7C%20NeoForge-3B82F6.svg" alt="Fabric & NeoForge" />
  <img src="https://img.shields.io/badge/Engine-Rust%20%2B%20Bullet3-DEA584.svg" alt="Rust + Bullet3" />
</p>

<p align="center">
  <a href="#项目简介与开源目的">项目简介</a> ·
  <a href="#核心功能">核心功能</a> ·
  <a href="#支持平台与版本">支持平台</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#常用功能指南">功能指南</a> ·
  <a href="#架构与从源码构建">架构与构建</a> ·
  <a href="#许可证">许可证</a> ·
  <a href="#贡献者与致谢">贡献者与致谢</a>
</p>

---

## 项目简介与开源目的

**MCMMD！GO** 是一个基于 Rust 物理动画引擎与 Minecraft 原生渲染管线（`RenderPipeline` / `GpuBuffer` / `GpuTexture`）构建的 **MMD（MikuMikuDance）与 VRM 模型模组**。

我们选择将本项目持续开源（GPL v3），主要想做三件事：

1. **让玩家开箱即用**：在最新的 Minecraft 26.x 上稳定加载 PMX / PMD / VRM 角色模型，流畅播放动作与表情，享受自然的头发裙摆物理、死亡布娃娃与灵魂出窍体验。
2. **持续死磕性能与兼容**：针对高面数角色同屏卡顿、120 FPS 物理抖动、以及 **Iris 光影兼容** 下的性能瓶颈，把顶点展开、切线计算、蒙皮与物理热路径逐步下沉到 Rust + `rayon` 多线程并行处理。
3. **开放架构便于交流与二次开发**：提供一套干净、无裸指针泄漏的 Rust ↔ Java 受检 JNI 桥接与声明式设置界面方案，方便其他模组作者参考、反馈问题、提 PR 或移植新版本。

> 本仓库已统一收口至 **`main` 分支**单仓多版本构建：一次维护同时支持 `MC 26.2`（Fabric）、`MC 26.3`（Fabric & NeoForge）与 `MC 26.4`（Fabric & NeoForge），按自己的游戏版本取用对应发布产物或通过 `-Pmc_version` 切换即可。

---

## 核心功能

| 分类 | 主要特性 |
| --- | --- |
| **模型与动画** | 支持 `.pmx` / `.pmd` / `.vrm` 模型（VRM 自动提取内嵌贴图）与 `.vmd` / `.fbx` / `.vpd` 动作、表情、镜头和姿态；支持多层动画混合、自定义动作/表情轮盘与模型专属 `animations.json` 映射。 |
| **实时物理与布娃娃** | 内置 `Bullet3` 引擎驱动头发、衣物、配饰实时物理，支持防穿模（身体全局碰撞 / 手臂自动避让 / 裙摆防腿穿模）、标准兼容与柔顺消抖双求解器，适配 30 / 60 / 120 FPS；支持**死亡布娃娃**（可开启世界物理交互、水流/爆炸/堆叠推挤、静止冻结与随机物理区间）及**灵魂出窍**自由飞行视角。 |
| **渲染与性能优化** | 48 骨骼 palette 顶点着色器 **GPU 蒙皮**（不可用时自动回退 CPU）；内置**自研双模式设置 UI**（普通 / 高级一键切换、`低/中/高/最高` 全局质量预设、搜索、实时侧视预览）；提供 `[实验]` 视锥体剔除、远距 LOD 预设、同屏高精度模型上限、静态尸体常驻显存 VBO。 |
| **Iris 光影兼容（测试/实验性）** | 支持在开启 Iris 光影时将 MMD 实体纳入光影渲染管线；使用 **Rust `rayon` 按模型批量展开 56B 退化四边形与切线**，配合局部空间复用与懒上传机制降低 CPU 和显存带宽开销。已内置 **Super Resolution 逐顶点运动向量叠加**（`irisMotionVectorEnabled`，默认开启），在 SR upscale 前按深度测试写入 `motion_vectors` 的 `.rg` 通道以减少移动拖影。 |
| **玩法与本地定制** | 第一人称模型显示（三角形级头部掩码与手动脖子切割平面、眼锚点对齐、头部运动跟随）、**原版生物模型替换**、**本地指定玩家模型**（纯客户端生效）、**场景模型放置** 与 **多人舞台联机共舞**。 |
| **VR 模式 / Vivecraft 联动（暂不支持）** | 目前无法继续适配与优化（暂无实机 VR 环境且上游接口变动频繁），暂不保证显示与交互稳定性，仅保留既有兼容代码。 |

---

## 支持平台与版本

| 平台 | 状态 | 运行环境 |
| --- | --- | --- |
| **Fabric** | ✅ 已实机验证 | Fabric Loader `0.20.1` + Fabric API `0.165.0+26.3` |
| **NeoForge** | ✅ 已实机验证 | NeoForge `26.3.0.97` + ModDevGradle `2.0.148` |

两个平台共用同一份 `common/` 源码与资源，实现语义完全等价。

---

## 快速开始

### 1. 安装

1. 下载对应游戏版本的 `.jar` 放入 `.minecraft/mods/`。
2. 启动一次游戏，模组会自动创建 `.minecraft/3d-skin/` 目录并释放内置默认动画。
3. 把自己的模型与动画放进对应子文件夹即可。

### 2. 资源目录结构

```text
.minecraft/
└── 3d-skin/
    ├── EntityPlayer/          # 角色模型目录（每个模型放一个独立子文件夹）
    │   └── 模型A/
    │       ├── model.pmx      # 模型文件（支持 .pmx / .pmd / .vrm）
    │       ├── *.png          # 贴图（.png / .jpg / .bmp / .tga；VRM 自动提取内嵌贴图）
    │       ├── anims/         # 模型专属动画子文件夹（推荐，同名自动覆盖）
    │       │   ├── idle.vmd
    │       │   └── walk.vmd
    │       ├── animations.json # 动画槽位映射配置（可通过游戏内 UI 自动生成）
    │       └── smile.vpd      # 模型专属表情（可选）
    ├── SceneModel/            # 场景模型目录
    ├── StageAnim/             # 舞台包目录（动作 .vmd + 镜头 .vmd + .mp3/.ogg/.wav 音频）
    ├── DefaultAnim/           # 系统预设动画（首次启动自动释放）
    ├── CustomAnim/            # 全局自定义动作（供动作轮盘调用）
    ├── DefaultMorph/          # 系统预设表情
    ├── CustomMorph/           # 全局自定义表情（供表情轮盘调用）
    └── shader/                # 可选自定义着色器目录
```

> **模型识别规则**：同一模型文件夹内若存在多个模型文件，按 `model.pmx` / `model.pmd` 优先；否则按文件名排序取第一个（`PMX` 优先于 `PMD`）。

---

## 常用功能指南

### 主配置轮盘（按住左 `Alt`）

| 选项 | 功能 |
| --- | --- |
| **模型切换** | 切换本地使用的 MMD 模型，或进入「本地指定玩家模型」/「模型设置」 |
| **动作选择 / 表情选择** | 打开动作或表情轮盘，支持点击右下角 `⚙` 自定义槽位与顺序 |
| **材质控制** | 单独开关模型各材质部位的显示/隐藏 |
| **场景放置** | 加载、摆放或移除 `SceneModel/` 中的场景模型 |
| **舞台模式** | 打开舞台工作台，播放 `StageAnim/` 舞台包并邀请附近玩家联机同步 |
| **模组设置** | 打开自研双模式设置界面（支持普通/高级切换、全局质量预设、`/` 搜索、`Ctrl+Enter` 保存） |

> 所有快捷键及 4 个快捷模型切换槽位均可在「游戏设置 → 按键绑定 → **MMD GO**」中自定义。

### 动画加载优先级（从高到低）

1. `EntityPlayer/模型名/animations.json`（UI 显式映射）
2. `EntityPlayer/模型名/anims/*.vmd`（同名自动匹配，推荐）
3. `EntityPlayer/模型名/*.vmd`（根目录向后兼容）
4. `CustomAnim/*.vmd`（全局自定义动画）
5. `DefaultAnim/*.vmd`（系统预设兜底）

常用槽位名：`idle`、`walk`、`sprint`、`sneak`、`air`、`swim`、`crawl`、`sleep`、`die`、`ride`、`onHorse`、`elytraFly`、`onClimbable` / `onClimbableUp` / `onClimbableDown`、`lieDown`、`swingLeft` / `swingRight`、`itemLeft` / `itemRight`、`ridden`、`driven`。

### Iris 光影与 Super Resolution 运动向量

在「模组设置 → 光影兼容」中可控制「输出角色运动向量」（`irisMotionVectorEnabled`，默认开启，标记为 `[实验]`）。与 Super Resolution 模组共存时，建议搭配自带 `superresolution.json` 的光影包（如 `Sundial Lite`），**不要**对未适配光影强开兼容模式（如 `MakeUp` 会直接白屏）；若模型呈折面/马赛克着色，请在光影设置 →「法线」开启「实体顶点TBN」（`ENTITY_VERTEX_TBN`）。

**运动向量在以下条件全部满足时才会自动开启并写入：**
1. 已安装并开启 Iris 光影，且在「光影兼容」中同时打开 **「让角色吃光影效果」**（`irisShaderEntityCompatEnabled`）与 **「输出角色运动向量」**（`irisMotionVectorEnabled`）；
2. 已安装 **Super Resolution**，且当前光影包带有有效的 `superresolution.json` 配置、正在实际触发 `upscale` 阶段（`IrisAPI.EVENT_BUS` 收到对应 `BeforePassRender` 事件，1.5 秒内未触发则自动休眠跳过，零额外开销）；
3. 仅作用于当前帧**活动中的 CPU 蒙皮 MMD 角色**（不包含冻结尸体、GPU 蒙皮及 GUI 预览；连续帧间隔 `<= 3` 帧，首帧/断帧/瞬移自动重置基线）。

**作用边界说明**：运动向量叠加速度为 `(prevUv - currUv) * upscaleRatio`（融合相机 + 实体 + 骨骼 + 物理变形），以 `GL_LEQUAL` 深度测试仅覆盖 `.rg` 通道，主要缓解角色**跑动、转身、挥手、摆动**时的 DLSS/FSR 拖影。角色**完全静止**时真实速度为 `0`，暗部细密黑点颗粒通常来自光影自身的时间抖动（如 `Sundial Lite` 默认开启的 `VBGI`）。若未来 Super Resolution 启用 68B `at_velocity` 顶点管线，Rust 引擎 `iris_velocity.rs` 也会自动协同输出。

### 死亡布娃娃与灵魂出窍

在「模组设置 → 布娃娃系统」中可调整：
- **关节强度与死亡物理随机**：默认开启死亡物理随机（区间 `0.20 ~ 1.70`，固定关节强度默认 `1.20`），每次死亡按区间抽取不同手感。
  - *已知现象说明*：同时关闭「倒地随机姿势」与「死亡物理随机」后，多数死亡姿势会保持一致，但受实时帧率步长（`dt`）、死亡瞬间骨骼贴近关节限位触发 `STOP_ERP` 回弹以及按帧防微抖阻尼/清零（`rust_engine/src/ragdoll/mod.rs`）影响，少数死亡仍可能显得关节略硬或姿势略有差异；且关节强度在引擎侧经非对称钳制（`erp` 约在 `0.40 ~ 2.40` 区间内有效变化）。
- **保留与性能**：支持附近半径 / 定时（秒）/ 永久保留、数量上限、物理保持时长（默认 `5` 秒到期冻结）与静止自动冻结降频。
- **世界物理交互（高开销）**：开启后尸体进入共享物理世界，支持堆叠、水流冲刷、爆炸炸飞与活体碰撞推挤（低 / 中 / 高三档）。
- **灵魂出窍**：开启「劫持死亡界面」后，点击死亡屏右下角「灵魂出窍」即可在已加载区块内自由飞行（`WASD` 移动、`空格` 上升、`Shift` 下降、`Ctrl` 加速、`滚轮` 调速、`右键`/`ESC` 返回）。

### 本地指定玩家模型

在「模型切换」顶部进入「本地指定玩家模型」：
- **纯客户端本地生效**：不写服务器、不广播、不影响他人视角。
- **支持在线补全与离线预填**：按玩家名绑定（`TAB` 补全），优先级高于对方自选模型，保存于 `config/mmdskin/model_overrides.json`。

### 模型独立设置

选中模型后点击「模型设置」，可独立调整眼球追踪与最大角度、模型缩放（`0.5x ~ 2.0x`）、手持物品缩放（`0.25x ~ 2.0x`）、快捷槽位绑定（1~4）与动画映射。

---

## 架构与从源码构建

### 架构概览

1. **`rust_engine/`（Rust + Bullet3）**：负责 PMX/PMD/VRM/VMD/FBX/VPD 解析、骨骼与 IK 求解、Morph 与衣物/布娃娃 Bullet3 物理模拟、以及面向 Iris 的 `rayon` 批量顶点展开；通过受检 JNI 桥接与 Java 通信，不暴露裸指针。
2. **Minecraft Mod（Java，单模块共享 `common/`）**：由于 Architectury 依赖的 `de.oceanlabs.mcp:mcp_config:26.3` 在 Mojang 侧不存在，本仓库直接将 `common/` 源码与资源挂入 `fabric/` 与 `neoforge/` 两个模块的 `sourceSet`，负责生命周期管理、异步资产解码、GPU 渲染管线与 UI 交互。

### 构建环境

- **Rust**：`1.88+`
- **JDK**：`25`（可直接使用 Minecraft 自带的 `java-runtime-epsilon`）
- **Gradle**：`9.8.2`（Loom `1.19.3` 要求 ≥ `9.8.0`）

> 若拉取依赖走代理，建议将 `maven.fabricmc.net` 加入 `nonProxyHosts`。

### 构建命令

```bash
# 仅构建 Rust 引擎
cd rust_engine
cargo build --release --locked

# 构建 Fabric 与 NeoForge 模组（会自动触发 Rust Release 构建并打包原生库）
cd ..
./gradlew :fabric:build :neoforge:build -Pmc_version=26.3
# 单仓库 main 分支同时支持 26.2（Fabric）、26.3 与 26.4（Fabric + NeoForge）
# 切换目标版本只需改动 -Pmc_version=26.2 / 26.3 / 26.4
```

产物输出至 `fabric/build/libs/` 与 `neoforge/build/libs/`。

---

## 许可证

本项目及其本分支修改部分采用 **[GNU General Public License v3.0（GPL v3）](LICENSE)** 开源。

本项目衍生自以下开源项目，依法完整保留原作者信息与上游 MIT 原始版权及许可声明（详见 [UPSTREAM_MIT_LICENSE](UPSTREAM_MIT_LICENSE) 与 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)）：

- **上游原作**：[MC-MMD-rust](https://github.com/shiroha-233/MC-MMD-rust) — `Copyright (c) 2026 shiroha`（上游最高至 **MC 1.21.5**；原 MIT 许可证完整文本保留于 [UPSTREAM_MIT_LICENSE](UPSTREAM_MIT_LICENSE)）
- **社区前身**：[KAIMyEntity-C](https://github.com/Gengorou-C/KAIMyEntity-C)（`Gengorou-C`，MIT 许可证）
- **原始模组**：[KAIMyEntity](https://github.com/kjkjkAIStudio/KAIMyEntity)（`kjkjkAIStudio`、`tarsin`，MIT 许可证）

---

## 贡献者与致谢

### 贡献者名单

1. **`conm599`** — 本仓库维护与开发（独立完成 **Minecraft 26.2 / 26.3 / 26.4** 全版本移植与后续核心架构重构，含 RenderPearl / Blaze3D 渲染管线适配、自研双模式设置 UI、二次元赛璐珞 3渲2 与自发光、Iris 兼容与 Rust 并行批量优化、第一人称视野与头部追踪校准、本地指定玩家模型、生物替换、场景与舞台联机、物理防穿模与 120 FPS 稳态修复、布娃娃世界物理交互与灵魂出窍相机）
2. **`shiroha233`** — `MC-MMD-rust` 上游原作者（最高至 **MC 1.21.5** 的早期版本与基础 Rust 引擎）
3. **`kjkjkAIStudio`** — `KAIMyEntity` 原作者
4. **`asuka-mio`** — 上游早期贡献者
5. **`Gengorou-C`** — `KAIMyEntity-C` 作者

### 核心依赖

| 库 | 许可证 | 说明 |
| --- | --- | --- |
| [Bullet3](https://github.com/bulletphysics/bullet3) | zlib | 3D 刚体与约束求解物理引擎 |
| [glam](https://github.com/bitshifter/glam-rs) | MIT/Apache-2.0 | 高性能 3D 数学库 |
| [mmd-rs](https://github.com/aankor/mmd-rs) | BSD-2-Clause | MMD 模型格式解析器 |

### 设计参考与相关项目

| 项目 | 许可证 | 参考内容 |
| --- | --- | --- |
| [KAIMyEntity](https://github.com/kjkjkAIStudio/KAIMyEntity) | MIT | 原始 Minecraft MMD 模组 |
| [KAIMyEntity-C](https://github.com/Gengorou-C/KAIMyEntity-C) | MIT | 本项目的直接前身（Java 层架构基础） |
| [Saba](https://github.com/benikabocha/saba) | MIT | 物理系统架构与坐标系约定 |
| [nphysics](https://github.com/dimforge/nphysics) | Apache-2.0 | 骨骼层次管理设计 |
| [mdanceio](https://github.com/ReaNAiveD/mdanceio) | MIT | 动画系统与贝塞尔曲线插值 |
| [MikuMikuDance](https://sites.google.com/view/vpvp/) | — | 樋口優开发的原版 MMD 软件 |

> 完整致谢与第三方许可证清单请参阅 [ACKNOWLEDGMENTS.md](ACKNOWLEDGMENTS.md) 与 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)。
