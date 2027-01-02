# 致谢

本项目的实现离不开以下开源项目及其贡献者的工作。

---

## 核心依赖

### 物理引擎

#### Bullet3 物理引擎
- **仓库**: https://github.com/bulletphysics/bullet3
- **作者**: Erwin Coumans 及贡献者
- **许可证**: zlib
- **说明**: 开源 3D 刚体碰撞检测与约束求解物理引擎（通过 C++ FFI 封装集成在 `rust_engine/deps/bullet3`）
- **用途**: 作为 `rust_engine` 的核心物理后端，驱动头发/衣物/配饰 6DOF 弹簧物理模拟与死亡布娃娃物理世界

### 数学库

#### glam
- **仓库**: https://github.com/bitshifter/glam-rs
- **作者**: Cameron Hart
- **许可证**: MIT 或 Apache-2.0
- **说明**: 简洁高效的 3D 数学库
- **用途**: 主要数学库，用于向量、矩阵和四元数计算

### MMD 格式解析

#### mmd-rs
- **仓库**: https://github.com/aankor/mmd-rs
- **作者**: aankor
- **许可证**: BSD-2-Clause
- **说明**: Rust 实现的 MikuMikuDance 格式解析器
- **用途**: PMX/PMD 模型文件解析

### JNI 绑定

#### jni-rs
- **仓库**: https://github.com/jni-rs/jni-rs
- **作者**: Josh Groves 及贡献者
- **许可证**: MIT 或 Apache-2.0
- **说明**: Rust 的 JNI 绑定库
- **用途**: Rust-Java 交互，用于 Minecraft Mod 集成

---

### Java 模组依赖（含内嵌分发）

| 库名 | 坐标 | 许可证 | 用途 |
|------|------|--------|------|
| JLayer | `javazoom:jlayer:1.0.1` | LGPL-2.1 | 舞台模式 MP3 音频解码（Fabric `include` / NeoForge `jarJar`） |
| Cloth Config | `me.shedaniel.cloth:cloth-config` | LGPL-3.0 | 配置界面兼容框架（NeoForge `jarJar` / Fabric 依赖） |

---

## 设计参考与上游原作

### MC-MMD-rust（本项目直接上游原作）
- **仓库**: https://github.com/shiroha-233/MC-MMD-rust
- **作者**: shiroha233（及贡献者 asuka-mio 等）
- **原许可证**: MIT（`Copyright (c) 2026 shiroha`，完整声明保留于 [UPSTREAM_MIT_LICENSE](UPSTREAM_MIT_LICENSE)）
- **说明**: 上游最高至 **MC 1.21.5** 的早期版本与基础 Rust 引擎；Minecraft 26.2 / 26.3 / 26.4 全版本移植与后续核心架构由本仓库独立完成

### KAIMyEntity（原始 Minecraft MMD 模组）
- **仓库**: https://github.com/kjkjkAIStudio/KAIMyEntity
- **作者**: kjkjkAIStudio, tarsin
- **许可证**: MIT
- **说明**: 在 Minecraft 中加载和显示 MMD 模型的原始模组及配套原生库 (KAIMyEntitySaba)
- **参考内容**:
  - Minecraft MMD 集成方案与渲染逻辑
  - JNI 接口定义与 native 方法签名
  - C++ 原生库架构设计

### KAIMyEntity-C（本项目直接前身）
- **仓库**: https://github.com/Gengorou-C/KAIMyEntity-C
- **作者**: Gengorou-C（基于 kjkjkAIStudio 原作修改）
- **许可证**: MIT
- **说明**: KAIMyEntity 的社区改进版本
- **参考内容**:
  - 本项目的整体 Java 层架构基础


### babylon-mmd（MMD 物理与关节构建参考）
- **仓库**: https://github.com/noname0310/babylon-mmd
- **许可证**: MIT
- **说明**: TypeScript/Babylon.js MMD 实现
- **参考内容**:
  - 物理系统与 6DOF 关节构建逻辑（`rust_engine/src/physics/mmd_physics.rs` / `mmd_joint.rs`）

### Saba（C++ MMD 库）
- **仓库**: https://github.com/benikabocha/saba
- **作者**: benikabocha
- **许可证**: MIT
- **说明**: MMD（PMD/PMX/VMD）播放和加载库，附带查看器
- **参考内容**:
  - 物理系统架构（`MMDPhysics`、`MMDRigidBody`、`MMDJoint`）
  - 坐标系变换（InvZ：左手系转右手系）
  - 刚体偏移矩阵计算
  - 欧拉角转四元数顺序（Y-X-Z）

### nphysics（Rust 物理引擎，已归档）
- **仓库**: https://github.com/dimforge/nphysics
- **作者**: Sébastien Crozet (Dimforge)
- **许可证**: Apache-2.0
- **说明**: 2D/3D 实时物理引擎（历史设计参考）
- **参考内容**:
  - 骨骼层次管理设计（`Multibody` / `MultibodyLink` 模式）
  - 变换传播算法
  - 排序索引确保父骨骼先于子骨骼更新

### mdanceio（Rust MMD WASM 实现）
- **仓库**: https://github.com/ReaNAiveD/mdanceio
- **作者**: NAiveD
- **许可证**: MIT
- **说明**: 面向浏览器的 MMD 兼容实现（WASM）
- **参考内容**:
  - 动画系统架构
  - 贝塞尔曲线插值

---

## 历史鸣谢

以下项目曾在本项目早期开发或原型阶段使用过，现已替换为现有实现，当前代码库与编译依赖中不再包含这些库：

### Rapier 与 nalgebra（早期物理后端，已弃用移除）
- **仓库**: https://github.com/dimforge/rapier / https://github.com/dimforge/nalgebra
- **作者**: Sébastien Crozet (Dimforge)
- **许可证**: Apache-2.0
- **历史用途**: 早期 Rust 物理模拟与线性代数后端实验（含配套的 `parry3d` / `simba`），现已全面切换回 `Bullet3` + `glam`

### libjuice（早期 P2P ICE 穿透引擎，已弃用移除）
- **仓库**: https://github.com/paullouisageneau/libjuice
- **作者**: Paul-Louis Ageneau 及贡献者
- **许可证**: MPL-2.0
- **历史用途**: 早期多人联机 P2P 阶段（至 `v1.2.6`）曾内嵌裁剪版 C 语言 ICE/STUN 引擎，现已于 `v1.2.7` 完全移除并替换为纯 Rust 实现（`rust_engine/src/mp_p2p/`）

---

## 工具库

| 库名 | 作者 | 许可证 | 用途 |
|------|------|--------|------|
| rayon | Niko Matsakis, Josh Stone | MIT 或 Apache-2.0 | CPU 蒙皮并行计算 |
| thiserror | David Tolnay | MIT 或 Apache-2.0 | 错误类型派生宏 |
| bitflags | The Rust Project Developers | MIT 或 Apache-2.0 | 位标志宏 |
| byteorder | Andrew Gallant | Unlicense 或 MIT | 字节序读写 |
| encoding_rs | Henri Sivonen | MIT 或 Apache-2.0 | 字符编码转换 |
| log | The Rust Project Developers | MIT 或 Apache-2.0 | 日志门面 |
| once_cell | Aleksey Kladov | MIT 或 Apache-2.0 | 惰性静态初始化 |
### 图像处理

#### image (Rust)
- **仓库**: https://github.com/image-rs/image
- **许可证**: MIT 或 Apache-2.0
- **说明**: 用于加载和处理模型纹理（PNG/JPEG/BMP/TGA/DDS）
- **参考内容**: 纹理加载流程参考了 C++ `stb_image` 的垂直翻转处理逻辑，以确保与 MMD 渲染规范一致。

---

## 格式规范

### MikuMikuDance 格式

- **使用的格式**:
  - PMX 2.0/2.1（扩展多边形模型）
  - VMD（Vocaloid 动作数据）
  - VPD（Vocaloid 姿势数据）