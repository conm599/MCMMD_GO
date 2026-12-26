# MMD GO 1.2.0_fix1（Minecraft 26.4）

> 针对 `1.2.0` 二次元 3渲2 背光脸部色差的快速修复版本（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次修复内容

### 1. 修复二次元（赛璐珞）3渲2 背光/侧光下脸部与身体色差断层
- 调整 [mmd_entity.fsh](common/src/main/resources/assets/mmdskin/shaders/core/mmd_entity.fsh)：
  - **脸部暗部与身体同色相**：去掉原先混白 65% + `0.80` 硬托底的写法，改为 `mix(shadowTint, vec3(1.0), 0.14)`，正背光下脸部只比脖子柔和提亮约 **4%**，消除“白脸贴在暗身体上”的拼贴感。
  - **去除暗部紫偏**：`warmShift` 由 `(0.76, 0.62, 0.68)` 调整为柔和暖肤 `(0.82, 0.70, 0.66)`，`coolShift` 微提为 `(0.68, 0.72, 0.84)`。
  - **侧光过渡更同步**：脸部 `shadowBand` 从 `0.38..0.62` 收敛到 `0.43..0.57`（仍比身体 `0.47..0.53` 柔和），交界带脸部系数微调为 `0.26`。

### 2. 包含 `1.2.0` 全部更新与跨平台修复
- 保留 `1.2.0` 全部功能、3 个新增动作选择槽位（铁剑挥砍 / 拉弓 / 饮用）与 `bw_api.cpp` 的 `-fno-exceptions` 跨平台兼容修复。

## 构建产物
- `MMD-GO-fabric-1.2.0_fix1-26.4.jar` / `MMD-GO-fabric-1.2.0_fix1-26.4-universal.jar`
- `MMD-GO-neoforge-1.2.0_fix1-26.4.jar` / `MMD-GO-neoforge-1.2.0_fix1-26.4-universal.jar`
