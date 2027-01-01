# 第三方库与上游原作版权声明

本项目基于 **GNU General Public License v3.0（GPL v3）** 分发（见 [LICENSE](LICENSE)）。上游原作的 MIT 原始版权及许可声明保留于 [UPSTREAM_MIT_LICENSE](UPSTREAM_MIT_LICENSE)，编译并分发二进制文件的用户亦应包含本文件中列出的开源许可证声明。

---

## 上游原作与直接前身

| 项目 | 作者 | 原始许可证 | 仓库地址 | 说明 |
|------|------|------------|----------|------|
| MC-MMD-rust | shiroha233 | MIT | https://github.com/shiroha-233/MC-MMD-rust | 本项目直接上游原作（最高至 MC 1.21.5；`Copyright (c) 2026 shiroha`，见 [UPSTREAM_MIT_LICENSE](UPSTREAM_MIT_LICENSE)）。Minecraft 26.2 / 26.3 / 26.4 移植与后续核心架构由本仓库独立完成 |
| KAIMyEntity-C | Gengorou-C | MIT | https://github.com/Gengorou-C/KAIMyEntity-C | Java 层架构直接前身 |
| KAIMyEntity | kjkjkAIStudio, tarsin | MIT | https://github.com/kjkjkAIStudio/KAIMyEntity | 原始 Minecraft MMD 模组 |

---

## 直接依赖

### Java 模组依赖（含打包分发）

| 库名 | 坐标 / 版本 | 许可证 | 仓库地址 | 打包与用途 |
|------|-------------|--------|----------|------------|
| JLayer | `javazoom:jlayer:1.0.1` | LGPL-2.1 | https://github.com/umjammer/jlayer | Fabric `include` / NeoForge `jarJar` 内嵌分发；舞台模式 MP3 音频解码 |
| Cloth Config | `me.shedaniel.cloth:cloth-config`（26.2: `26.2.155` / 26.3: `26.3.159` / 26.4: `26.4.173`） | LGPL-3.0 | https://github.com/shedaniel/cloth-config | NeoForge `jarJar` 内嵌分发 / Fabric 依赖；配置界面兼容框架 |

### Rust / C++ 引擎 (rust_engine)

| 库名 | 版本 / 来源 | 许可证 | 仓库地址 | 说明 |
|------|-------------|--------|----------|------|
| Bullet3 | vendored (`deps/bullet3`) | zlib | https://github.com/bulletphysics/bullet3 | 刚体物理与布娃娃求解后端 |
| libjuice | vendored (`deps/libjuice`) | MPL-2.0 | https://github.com/paullouisageneau/libjuice | P2P / ICE / STUN 联机打洞（已移除服务端/示例/测试并以 `NO_SERVER` 编译；完整源码与 MPL-2.0 许可文本位于本仓库 `rust_engine/deps/libjuice/` 及分发 JAR 的 `META-INF/licenses/libjuice_MPL-2.0_LICENSE`，按 MPL-2.0 §3.3 与 GPL-3.0-only 兼容组合） |
| glam | 0.29 | MIT 或 Apache-2.0 | https://github.com/bitshifter/glam-rs | 3D 向量/矩阵/四元数数学库 |
| mmd (mmd-rs) | vendored (`deps/mmd-rs`) | BSD-2-Clause | https://github.com/aankor/mmd-rs | PMX/PMD 格式解析 |
| jni | 0.21 | MIT 或 Apache-2.0 | https://github.com/jni-rs/jni-rs | Rust-Java JNI 桥接 |
| rayon | 1.11.0 | MIT 或 Apache-2.0 | https://github.com/rayon-rs/rayon | 多线程并行蒙皮与 Iris 顶点展开 |
| thiserror | 2.0 | MIT 或 Apache-2.0 | https://github.com/dtolnay/thiserror | 错误类型派生宏 |
| bitflags | 2.6 | MIT 或 Apache-2.0 | https://github.com/bitflags/bitflags | 位标志宏 |
| byteorder | 1.5 | Unlicense 或 MIT | https://github.com/BurntSushi/byteorder | 字节序读写 |
| encoding_rs | 0.8 | MIT 或 Apache-2.0 | https://github.com/hsivonen/encoding_rs | 字符编码转换 |
| flate2 | 1.0 | MIT 或 Apache-2.0 | https://github.com/rust-lang/flate2-rs | 压缩解压 |
| log | 0.4 | MIT 或 Apache-2.0 | https://github.com/rust-lang/log | 日志门面 |
| once_cell | 1.19 | MIT 或 Apache-2.0 | https://github.com/matklad/once_cell | 惰性静态初始化 |
| image | 0.25 | MIT 或 Apache-2.0 | https://github.com/image-rs/image | 纹理加载（PNG/JPEG/BMP/TGA/DDS） |
| vek | 0.17 | MIT | https://github.com/yoanlecoq/vek | 数学辅助库 |
| gltf | 1.4 | MIT 或 Apache-2.0 | https://github.com/gltf-rs/gltf | VRM/glTF 解析 |
| serde_json | 1.0 | MIT 或 Apache-2.0 | https://github.com/serde-rs/json | JSON 解析与序列化 |

---

## 设计参考与算法移植来源

以下项目作为架构设计与算法实现参考（如物理/关节构建逻辑移植），不包含其原始发行二进制：

| 项目 | 许可证 | 仓库地址 | 参考内容 |
|------|--------|----------|----------|
| babylon-mmd | MIT | https://github.com/noname0310/babylon-mmd | MMD 物理系统与 6DOF 关节构建逻辑（`mmd_physics.rs` / `mmd_joint.rs`） |
| Saba | MIT | https://github.com/benikabocha/saba | 物理系统架构与坐标系约定 |
| nphysics | Apache-2.0 | https://github.com/dimforge/nphysics | 骨骼层次结构设计 |
| mdanceio | MIT | https://github.com/ReaNAiveD/mdanceio | 动画系统架构 |
