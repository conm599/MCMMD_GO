# MMD GO 1.2.51-02（Minecraft 26.3）

> 文档与默认值对齐版本：统一布娃娃死亡物理随机的兜底默认值与注释，并在 `README.md` 补充双关随机开关下的已知行为说明（内部 Mod ID 仍保持 `mmdskin`，完全兼容既有配置与存档）。

## 本次更新内容
- 对齐 `ConfigManager.java` 与 `IRagdollConfig.java` 中死亡物理随机的兜底默认值与注释至 `默认开启 / 0.20 ~ 1.70`，与 `ConfigData`、`SettingsSchema`、`RagdollPhysicsParamsHelper` 保持一致。
- 在 `README.md`「死亡布娃娃与灵魂出窍」章节补充已知现象说明：同时关闭「倒地随机姿势」与「死亡物理随机」后，受实时帧率步长（`dt`）、限位 `STOP_ERP` 回弹与按帧防微抖阻尼/清零影响，少数死亡仍可能略显发硬，并标注引擎侧 `erp` 有效变化区间（约 `0.40 ~ 2.40`）。

## 构建产物
- `MMD-GO-fabric-1.2.51-02-26.3.jar` / `MMD-GO-fabric-1.2.51-02-26.3-universal.jar`
- `MMD-GO-neoforge-1.2.51-02-26.3.jar` / `MMD-GO-neoforge-1.2.51-02-26.3-universal.jar`
