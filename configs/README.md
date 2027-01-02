# 单仓多版本配置说明（Minecraft 26.2 / 26.3 / 26.4）

- **共享代码**（全版本一致，只改这一处）：
  - `rust_engine/`
  - `common/src/`、`fabric/src/`、`neoforge/src/`（共有部分，含联机同步、设置 Schema、说明书、三语语言文件）
- **版本覆盖目录**（仅存放与其它版本存在差异或该版本独有的文件）：
  - `versions/26.2/{common,fabric}/src/...`（26.2 无 NeoForge）
  - `versions/26.3/{common,fabric,neoforge}/src/...`
  - `versions/26.4/{common,fabric,neoforge}/src/...`
- **构建命令**：
  - `.\gradlew.bat :fabric:build -Pmc_version=26.2`（PowerShell 建议加引号 `'-Pmc_version=26.2'`）
  - `.\gradlew.bat :fabric:build :neoforge:build -Pmc_version=26.3`（默认版本）
  - `.\gradlew.bat :fabric:build :neoforge:build -Pmc_version=26.4`
- **产物目录**：
  - `fabric/build/<mc_version>/libs/MMD-GO-fabric-<mod_version>-<mc_version>.jar`
  - `neoforge/build/<mc_version>/libs/MMD-GO-neoforge-<mod_version>-<mc_version>.jar`
- **新增 MC 版本步骤**：
  1. 在 `configs/` 新增 `<ver>.json`（填写 `platforms`、Fabric/NeoForge 依赖版本）；
  2. 在 `versions/<ver>/` 仅放入与共享基线有差异的文件；
  3. 在 `.github/workflows/build-mod.yml` 的 `matrix.mc_version` 中加入 `<ver>`。
