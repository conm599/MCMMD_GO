/* 文件职责：承载全局客户端配置并负责加载、保存与归一化。 */
package com.shiroha.mmdskin.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class ConfigData {
    public static final int CURRENT_SCHEMA_VERSION = 7;
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public int schemaVersion = CURRENT_SCHEMA_VERSION;
    public boolean lightingEnabled = true;
    public boolean gpuSkinningEnabled = true;
    public boolean irisShaderEntityCompatEnabled = false;
    public boolean irisMotionVectorEnabled = true;
    public boolean irisSuppressVanillaShadow = true;
    public int irisSamplingLod = 2;
    public boolean irisStaticSkipEnabled = false;
    public int modelPoolMaxCount = 20;

    public boolean performanceProfilingEnabled = false;
    public int performanceLogIntervalSeconds = 5;
    public int maxVisibleModelsPerFrame = 20;
    /**
     * 加载前距离闸门（格）。
     *
     * <p>超过这个距离且模型<b>尚未加载</b>时不触发加载（PMX 解析 + 独立 Bullet 世界 +
     * 4 个 GPU buffer 全部省掉）；已加载的模型继续正常渲染，走近时不会闪回原版皮肤。
     * 0 = 不限制（闸门关闭，等价于旧行为）。
     */
    public float modelLoadMaxDistance = 64.0f;
    public float animationLodMediumDistance = 24.0f;
    public float animationLodFarDistance = 48.0f;
    public int animationLodMediumUpdateInterval = 2;
    public int animationLodFarUpdateInterval = 4;
    /** [实验] 同屏高精度模型上限开关（默认开启；超过上限按距离递增降频，不直接消失）。 */
    public boolean highPrecisionModelLimitEnabled = true;
    /** [实验] 同屏高精度模型上限数值（默认 16，范围 1..64）。 */
    public int highPrecisionModelLimit = 16;
    /** [实验] 远距 LOD 预设：OFF / BALANCED（默认）/ AGGRESSIVE / CUSTOM。 */
    public String lodPreset = "BALANCED";
    /** [实验] 视锥体剔除开关（默认开启；跳过视野外非豁免模型的更新）。 */
    public boolean frustumCullingEnabled = true;

    public boolean toonRenderingEnabled = false;
    /** 3渲2 风格：0 = 经典（保留原有算法），1 = 二次元（赛璐珞）。 */
    public int toonStyle = 0;
    /** 模型自发光 / 夜间补光强度（0.0 ~ 1.0），在原版、3渲2 与 Iris 光影路径下同步生效。 */
    public float modelEmission = 0.0f;
    public int toonLevels = 4;
    public float toonRimPower = 5.6f;
    public float toonRimIntensity = 0.02f;
    public float toonShadowR = 0.78f;
    public float toonShadowG = 0.84f;
    public float toonShadowB = 0.94f;
    public float toonSpecularPower = 96.0f;
    public float toonSpecularIntensity = 0.015f;
    public boolean toonOutlineEnabled = false;
    public float toonOutlineWidth = 0.0022f;
    public float toonOutlineR = 0.06f;
    public float toonOutlineG = 0.08f;
    public float toonOutlineB = 0.12f;

    public boolean physicsEnabled = true;
    public float physicsGravityY = -98.0f;
    public float physicsFps = 60.0f;
    /** 物理蓬松度基准偏移（以 60 帧为 0 点，-45 ~ +60；负值偏垂，正值更蓬松）。 */
    public float physicsSpringBaselineOffset = 0.0f;
    public int physicsMaxSubstepCount = 5;
    public float physicsInertiaStrength = 0.5f;
    public float physicsMaxLinearVelocity = 20.0f;
    public float physicsMaxAngularVelocity = 20.0f;
    public boolean physicsJointsEnabled = true;
    public boolean physicsKinematicFilter = true;
    public boolean physicsDebugLog = false;
    /** 手臂自动避让（默认关闭：防止手臂/手掌穿入躯干或裙摆刚体）。 */
    public boolean physicsArmAvoidanceEnabled = false;
    /** 手臂避让额外距离偏移（-0.35 ~ +0.80，默认 0.00）。 */
    public float physicsArmAvoidanceDistance = 0.0f;
    /** 衣物/裙摆防腿穿模（默认关闭：物理步进后由腿部胶囊抵开穿入腿部的动态裙摆刚体）。 */
    public boolean physicsClothLegCollisionEnabled = false;
    /** 静止物理防抖稳定（默认开启：抑制待机/静止时的微小抖动并休眠省电）。 */
    public boolean physicsIdleStabilizeEnabled = true;
    /** 身体组件全局防穿模（默认开启：用躯干/骨盆/胸/头/手臂胶囊抵开穿入身体的衣物、裙摆与长发）。 */
    public boolean physicsGlobalCollisionEnabled = true;
    /** 物理求解器模式（false=标准防穿模求解器[默认]，true=柔顺消抖求解器）。 */
    public boolean physicsSoftSolverEnabled = false;
    public int maxPhysicsModelsPerFrame = 10;
    public float physicsLodMaxDistance = 24.0f;

    public boolean firstPersonModelEnabled = false;
    /** 第一人称下完全跟随角色头部旋转与倾斜（含死亡布娃娃；可能引起眩晕，默认关闭）。 */
    public boolean firstPersonHeadFollowEnabled = false;
    public float firstPersonCameraForwardOffset = 0.0f;
    public float firstPersonCameraVerticalOffset = 0.0f;
    /** 第一人称手动脖子水平切割平面开关（默认关闭，沿用自动骨骼权重隐藏）。 */
    public boolean firstPersonNeckCutEnabled = false;
    /** 手动切割平面相对脖子基准高度的 Y 偏移（模型局部空间，-4.0 ~ +4.0）。 */
    public float firstPersonNeckCutOffset = 0.0f;
    /** 是否根据模型身高/臂长缩放第一人称与服务端交互距离（默认关闭，保持原版史蒂夫触及距离）。 */
    public boolean modelHeightArmReachEnabled = false;

    public boolean ragdollEnabled = true;
    public String corpseKeepMode = "NEARBY";
    public double corpseKeepRadius = 48.0;
    public long corpseKeepSeconds = 60;
    public int maxCorpses = 2;
    public float ragdollJointStrength = 1.20f;
    public boolean hideDeathPoof = true;
    public boolean hijackDeathScreen = true;
    public float ragdollDeathAnimSeconds = 0.0f;
    public int ragdollPhysicsKeepSeconds = 5;
    public boolean ragdollRandomPoseEnabled = false;
    /** 死亡物理随机模式（默认开启）：每次死亡启物理时在自定义区间内随机抽取关节强度，并微调摩擦、弹性、阻尼与重力系数。 */
    public boolean ragdollRandomPhysicsEnabled = true;
    /** 死亡物理随机最小值（默认 0.20，范围 0.00 ~ 5.00）。 */
    public float ragdollRandomPhysicsMin = 0.20f;
    /** 死亡物理随机最大值（默认 1.70，范围 0.00 ~ 5.00）。 */
    public float ragdollRandomPhysicsMax = 1.70f;
    /** 死亡闭眼开关（默认关闭 = 睁眼；开启 = 强制闭眼）。 */
    public boolean ragdollCloseEyesOnDeath = false;
    /** 尸体静止后提前自动冻结物理，并启用布娃娃后的动画降频 LOD（默认关闭：省性能但可能影响细节表现）。 */
    public boolean ragdollAutoFreezeAndLodEnabled = false;
    /** 布娃娃世界物理交互（默认关闭）：允许尸体之间互相堆叠、与方块凹凸、水流、爆炸和玩家/生物产生物理碰撞。 */
    public boolean ragdollWorldInteractionEnabled = false;
    /** 布娃娃世界物理交互性能档位：LOW（低）/ MEDIUM（中，默认）/ HIGH（高）。 */
    public String ragdollWorldInteractionTier = "MEDIUM";
    /** 测试版重载方式（默认关闭）：开启时沿用旧版在重载后保留并重建现存布娃娃；关闭时直接无差别清除布娃娃。 */
    public boolean ragdollBetaReloadPreserve = false;
    /** 死亡一定创建尸体（默认关闭）：开启后在死亡事件/死亡包到达瞬间登记尸体，不依赖渲染帧捕获（解决立即重生不生成尸体的问题）。 */
    public boolean ragdollForceCreateOnDeath = false;
    /** 布娃娃刚体摩擦系数（默认 0.70，范围 0.00 ~ 2.00）。 */
    public float ragdollFriction = 0.70f;
    /** 布娃娃刚体弹性/恢复系数（默认 0.04，范围 0.00 ~ 1.00）。 */
    public float ragdollRestitution = 0.04f;
    /** 布娃娃刚体线性阻尼（默认 0.22，范围 0.00 ~ 0.99）。 */
    public float ragdollLinearDamping = 0.22f;
    /** 布娃娃刚体角阻尼（默认 0.55，范围 0.00 ~ 0.99）。 */
    public float ragdollAngularDamping = 0.55f;
    /** 布娃娃重力倍率（默认 1.00，范围 0.00 ~ 3.00）。 */
    public float ragdollGravityMultiplier = 1.00f;

    public int textureCacheBudgetMB = 256;
    public boolean debugHudEnabled = false;
    /**
     * 临时调试项：保存设置时若 > 0，触发一次连续死亡压测后自动归零。
     * @deprecated 已从新设置界面隐藏，仅保留字段以兼容旧配置 JSON 反序列化。
     */
    @Deprecated
    public int debugRapidDeathCount = 0;

    public boolean vrEnabled = false;
    public float vrArmIKStrength = 1.0f;

    // 多人联机同步（仅传输压缩骨骼/表情/16段布娃娃姿态，绝不上传 PMX/贴图文件）
    public boolean mpSyncEnabled = false;
    public boolean mpP2pEnabled = true;
    public boolean mpSyncCustomBones = true;
    public boolean mpSyncRagdoll = false;
    public boolean mpSyncMorphs = true;
    public int mpMaxP2pPeers = 12;
    public int mpP2pGraceSeconds = 120;
    public int mpSyncRateHz = 15;
    public boolean mpSmoothingEnabled = true;
    public int mpSyncMaxChunks = 12;
    /** @deprecated 已切换为按区块计算的 {@link #mpSyncMaxChunks}，仅保留兼容旧 JSON。 */
    @Deprecated
    public float mpSyncMaxDistance = 192.0f;
    public String mpCustomStunServers = "";

    /** 设置界面是否展开高级选项（false=普通界面，true=高级选项全量页签）。 */
    public boolean settingsAdvancedMode = false;
    /** 设置界面文案风格（true=简易模式，说人话；false=严谨模式，展示技术术语与工程说明）。 */
    public boolean simpleTextMode = true;
    /** 全局质量（性能权衡）预设：ULTRA_LOW / LOW / MEDIUM / HIGH / ULTRA / MAX / CUSTOM。 */
    public String globalQualityPreset = "MEDIUM";

    public Map<String, String> mobModelReplacements = new LinkedHashMap<>();

    public static ConfigData load(Path configPath) {
        Path configFile = configPath.resolve("config.json");
        if (!Files.exists(configFile)) {
            ConfigData defaultConfig = new ConfigData();
            defaultConfig.save(configPath);
            return defaultConfig;
        }

        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) {
                throw new IllegalStateException("配置根节点必须是 JSON object");
            }
            JsonObject root = parsed.getAsJsonObject();
            boolean migrated = migrate(root);
            ConfigData config = GSON.fromJson(root, ConfigData.class);
            if (config == null) {
                LOGGER.warn("配置文件为空，使用默认配置");
                return new ConfigData();
            }
            config.normalize();
            if (migrated) {
                config.save(configPath);
            }
            return config;
        } catch (Exception e) {
            try {
                Path backup = configFile.resolveSibling("config.json.corrupt." + System.currentTimeMillis() + ".bak");
                Files.copy(configFile, backup, StandardCopyOption.REPLACE_EXISTING);
                LOGGER.warn("已备份损坏的配置文件至: {}", backup);
            } catch (IOException backupError) {
                LOGGER.warn("备份损坏的配置文件失败: {}", backupError.getMessage());
            }
            LOGGER.error("配置加载失败，使用默认配置: {}", e.getMessage());
            return new ConfigData();
        }
    }

    public void save(Path configPath) {
        Path temporaryFile = null;
        try {
            if (!Files.exists(configPath)) {
                Files.createDirectories(configPath);
            }

            Path configFile = configPath.resolve("config.json");
            temporaryFile = Files.createTempFile(configPath, "config.json.", ".tmp");
            try (Writer writer = Files.newBufferedWriter(temporaryFile, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            moveAtomically(temporaryFile, configFile);
        } catch (IOException e) {
            LOGGER.error("保存配置失败", e);
        } finally {
            if (temporaryFile != null) {
                try {
                    Files.deleteIfExists(temporaryFile);
                } catch (IOException e) {
                    LOGGER.debug("清理配置临时文件失败: {}", temporaryFile, e);
                }
            }
        }
    }

    public void copyTo(ConfigData other) {
        if (other == null) {
            return;
        }
        this.normalize();
        ConfigData copy = GSON.fromJson(GSON.toJson(this), ConfigData.class);
        try {
            for (var field : ConfigData.class.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.set(other, field.get(copy));
            }
        } catch (IllegalAccessException e) {
            LOGGER.error("配置复制失败", e);
        }
    }

    public void normalize() {
        schemaVersion = CURRENT_SCHEMA_VERSION;
        if (mobModelReplacements == null) {
            mobModelReplacements = new LinkedHashMap<>();
        }

        modelPoolMaxCount = Math.max(1, Math.min(128, modelPoolMaxCount));
        performanceLogIntervalSeconds = Math.max(1, Math.min(60, performanceLogIntervalSeconds));
        maxVisibleModelsPerFrame = Math.max(1, Math.min(128, maxVisibleModelsPerFrame));
        // 0 = 不限制（闸门关闭）；NaN 必须单独挡掉，否则距离比较恒不成立（等于永不加载）。
        modelLoadMaxDistance = Float.isFinite(modelLoadMaxDistance)
                ? clamp(modelLoadMaxDistance, 0.0f, 512.0f)
                : 64.0f;
        animationLodMediumDistance = Float.isFinite(animationLodMediumDistance)
                ? clamp(animationLodMediumDistance, 0.0f, 256.0f)
                : 24.0f;
        animationLodFarDistance = Float.isFinite(animationLodFarDistance)
                ? Math.max(animationLodMediumDistance, Math.min(512.0f, animationLodFarDistance))
                : Math.max(animationLodMediumDistance, 48.0f);
        animationLodMediumUpdateInterval = Math.max(1, Math.min(16, animationLodMediumUpdateInterval));
        animationLodFarUpdateInterval = Math.max(animationLodMediumUpdateInterval, Math.min(32, animationLodFarUpdateInterval));
        highPrecisionModelLimit = Math.max(1, Math.min(64, highPrecisionModelLimit));
        lodPreset = com.shiroha.mmdskin.ui.settings.SettingsPresets.LodPreset.fromId(lodPreset).id();
        toonStyle = toonStyle == 1 ? 1 : 0;
        modelEmission = Float.isFinite(modelEmission) ? clamp(modelEmission, 0.0f, 1.0f) : 0.0f;
        toonLevels = Math.max(2, Math.min(5, toonLevels));
        toonRimPower = Float.isFinite(toonRimPower) ? clamp(toonRimPower, 0.1f, 10.0f) : 5.6f;
        toonRimIntensity = Float.isFinite(toonRimIntensity) ? clamp(toonRimIntensity, 0.0f, 1.0f) : 0.02f;
        toonShadowR = Float.isFinite(toonShadowR) ? clamp(toonShadowR, 0.0f, 1.0f) : 0.78f;
        toonShadowG = Float.isFinite(toonShadowG) ? clamp(toonShadowG, 0.0f, 1.0f) : 0.84f;
        toonShadowB = Float.isFinite(toonShadowB) ? clamp(toonShadowB, 0.0f, 1.0f) : 0.94f;
        toonSpecularPower = Float.isFinite(toonSpecularPower) ? clamp(toonSpecularPower, 1.0f, 128.0f) : 96.0f;
        toonSpecularIntensity = Float.isFinite(toonSpecularIntensity) ? clamp(toonSpecularIntensity, 0.0f, 1.0f) : 0.015f;
        toonOutlineWidth = Float.isFinite(toonOutlineWidth) ? clamp(toonOutlineWidth, 0.001f, 0.02f) : 0.0022f;
        toonOutlineR = Float.isFinite(toonOutlineR) ? clamp(toonOutlineR, 0.0f, 1.0f) : 0.06f;
        toonOutlineG = Float.isFinite(toonOutlineG) ? clamp(toonOutlineG, 0.0f, 1.0f) : 0.08f;
        toonOutlineB = Float.isFinite(toonOutlineB) ? clamp(toonOutlineB, 0.0f, 1.0f) : 0.12f;
        maxPhysicsModelsPerFrame = Math.max(1, Math.min(64, maxPhysicsModelsPerFrame));
        physicsGravityY = Float.isFinite(physicsGravityY) ? clamp(physicsGravityY, -200.0f, 0.0f) : -98.0f;
        physicsFps = Float.isFinite(physicsFps) ? clamp(physicsFps, 30.0f, 120.0f) : 60.0f;
        physicsInertiaStrength = Float.isFinite(physicsInertiaStrength) ? clamp(physicsInertiaStrength, 0.0f, 2.0f) : 0.5f;
        physicsMaxLinearVelocity = Float.isFinite(physicsMaxLinearVelocity) ? clamp(physicsMaxLinearVelocity, 1.0f, 100.0f) : 20.0f;
        physicsMaxAngularVelocity = Float.isFinite(physicsMaxAngularVelocity) ? clamp(physicsMaxAngularVelocity, 1.0f, 100.0f) : 20.0f;
        physicsArmAvoidanceDistance = Float.isFinite(physicsArmAvoidanceDistance) ? clamp(physicsArmAvoidanceDistance, -0.35f, 0.80f) : 0.0f;
        firstPersonCameraForwardOffset = Float.isFinite(firstPersonCameraForwardOffset) ? clamp(firstPersonCameraForwardOffset, -2.0f, 2.0f) : 0.0f;
        firstPersonCameraVerticalOffset = Float.isFinite(firstPersonCameraVerticalOffset) ? clamp(firstPersonCameraVerticalOffset, -2.0f, 2.0f) : 0.0f;
        physicsMaxSubstepCount = Math.max(1, Math.min(15, physicsMaxSubstepCount));
        physicsLodMaxDistance = Float.isFinite(physicsLodMaxDistance)
                ? clamp(physicsLodMaxDistance, 0.0f, 256.0f)
                : 24.0f;
        textureCacheBudgetMB = Math.max(64, Math.min(2048, textureCacheBudgetMB));
        debugRapidDeathCount = Math.max(0, Math.min(50, debugRapidDeathCount));
        physicsSpringBaselineOffset = Float.isFinite(physicsSpringBaselineOffset)
                ? clamp(physicsSpringBaselineOffset, -45.0f, 60.0f)
                : 0.0f;
        corpseKeepMode = normalizeCorpseKeepMode(corpseKeepMode);
        // 上下限与 1.20.1 的 ConfigData 归一化保持一致。26.3 移植时这些上限被放开了：
        // 每具尸体 = 1 个 native 模型实例 + 1 个 Bullet world（16 刚体 + 15 约束）
        // + 持续的渲染与物理步进，没有上限时用户一个手改的配置文件就能吃满内存/CPU。
        //
        // NaN 要单独挡掉：clamp 是 Math.max(min, Math.min(max, v))，Math.min(256, NaN) = NaN，
        // NaN 会原样穿过去 —— corpseKeepRadius = NaN 时距离逐出恒不成立（尸体永不逐出）。
        corpseKeepRadius = Double.isFinite(corpseKeepRadius)
                ? clamp((float) corpseKeepRadius, 8.0f, 256.0f)
                : 48.0;
        corpseKeepSeconds = Math.max(5L, Math.min(3600L, corpseKeepSeconds));
        maxCorpses = Math.max(1, Math.min(64, maxCorpses));
        ragdollJointStrength = Float.isFinite(ragdollJointStrength)
                ? clamp(ragdollJointStrength, 0.3f, 4.0f)
                : 1.20f;
        ragdollRandomPhysicsMin = Float.isFinite(ragdollRandomPhysicsMin)
                ? clamp(ragdollRandomPhysicsMin, 0.0f, 5.0f)
                : 0.20f;
        ragdollRandomPhysicsMax = Float.isFinite(ragdollRandomPhysicsMax)
                ? clamp(ragdollRandomPhysicsMax, 0.0f, 5.0f)
                : 1.70f;
        if (ragdollRandomPhysicsMin > ragdollRandomPhysicsMax) {
            float tmp = ragdollRandomPhysicsMin;
            ragdollRandomPhysicsMin = ragdollRandomPhysicsMax;
            ragdollRandomPhysicsMax = tmp;
        }
        ragdollDeathAnimSeconds = Float.isFinite(ragdollDeathAnimSeconds)
                ? clamp(ragdollDeathAnimSeconds, 0.0f, 5.0f)
                : 0.0f;
        ragdollPhysicsKeepSeconds = Math.max(5, Math.min(3600, ragdollPhysicsKeepSeconds));
        ragdollWorldInteractionTier = normalizeRagdollWorldInteractionTier(ragdollWorldInteractionTier);
        ragdollFriction = Float.isFinite(ragdollFriction) ? clamp(ragdollFriction, 0.0f, 2.0f) : 0.70f;
        ragdollRestitution = Float.isFinite(ragdollRestitution) ? clamp(ragdollRestitution, 0.0f, 1.0f) : 0.04f;
        ragdollLinearDamping = Float.isFinite(ragdollLinearDamping) ? clamp(ragdollLinearDamping, 0.0f, 0.99f) : 0.22f;
        ragdollAngularDamping = Float.isFinite(ragdollAngularDamping) ? clamp(ragdollAngularDamping, 0.0f, 0.99f) : 0.55f;
        ragdollGravityMultiplier = Float.isFinite(ragdollGravityMultiplier) ? clamp(ragdollGravityMultiplier, 0.0f, 3.0f) : 1.00f;
        firstPersonNeckCutOffset = !Float.isFinite(firstPersonNeckCutOffset)
                ? 0.0f
                : clamp(firstPersonNeckCutOffset, -4.0f, 4.0f);
        vrArmIKStrength = !Float.isFinite(vrArmIKStrength) ? 1.0f : clamp(vrArmIKStrength, 0.0f, 1.0f);
        mpMaxP2pPeers = Math.max(5, Math.min(50, mpMaxP2pPeers));
        mpP2pGraceSeconds = Math.max(30, Math.min(1200, mpP2pGraceSeconds));
        mpSyncRateHz = normalizeMpSyncRateHz(mpSyncRateHz);
        mpSyncMaxChunks = Math.max(2, Math.min(32, mpSyncMaxChunks));
        mpSyncMaxDistance = mpSyncMaxChunks * 16.0f;
        mpCustomStunServers = mpCustomStunServers == null ? "" : mpCustomStunServers.trim();
        if (mpCustomStunServers.length() > 512) {
            mpCustomStunServers = mpCustomStunServers.substring(0, 512);
        }
        globalQualityPreset = com.shiroha.mmdskin.ui.settings.SettingsPresets.QualityPreset
                .fromId(globalQualityPreset).id();
    }

    /** 尸体保留模式只接受三种取值，未知值回退到 NEARBY。 */
    private static String normalizeCorpseKeepMode(String mode) {
        if (mode == null) {
            return "NEARBY";
        }
        String normalized = mode.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "NEARBY", "SECONDS", "FOREVER" -> normalized;
            default -> "NEARBY";
        };
    }

    private static int normalizeMpSyncRateHz(int hz) {
        if (hz <= 12) {
            return 10;
        }
        return hz >= 18 ? 20 : 15;
    }

    /** 世界物理交互档位只接受三种取值，未知值回退到 MEDIUM。 */
    public static String normalizeRagdollWorldInteractionTier(String tier) {
        if (tier == null) {
            return "MEDIUM";
        }
        String normalized = tier.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "LOW", "MEDIUM", "HIGH" -> normalized;
            default -> "MEDIUM";
        };
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int readIntOrDefault(JsonObject root, String key, int fallback) {
        if (!root.has(key)) {
            return fallback;
        }
        var el = root.get(key);
        if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            try {
                return el.getAsInt();
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean migrate(JsonObject root) {
        int previousVersion = readIntOrDefault(root, "schemaVersion", 1);
        boolean changed = previousVersion != CURRENT_SCHEMA_VERSION;
        if (!root.has("lightingEnabled") && root.has("openGLEnableLighting")) {
            root.add("lightingEnabled", root.get("openGLEnableLighting"));
            changed = true;
        }
        changed |= root.remove("openGLEnableLighting") != null;
        changed |= root.remove("mmdShaderEnabled") != null;
        if (!root.has("gpuSkinningEnabled")) {
            root.addProperty("gpuSkinningEnabled", true);
            changed = true;
        }
        if (!root.has("irisShaderEntityCompatEnabled")) {
            root.addProperty("irisShaderEntityCompatEnabled", false);
            changed = true;
        }
        if (!root.has("irisMotionVectorEnabled")) {
            root.addProperty("irisMotionVectorEnabled", true);
            changed = true;
        }
        if (!root.has("irisSuppressVanillaShadow")) {
            root.addProperty("irisSuppressVanillaShadow", true);
            changed = true;
        }
        if (!root.has("irisSamplingLod")) {
            root.addProperty("irisSamplingLod", 2);
            changed = true;
        }
        if (!root.has("irisStaticSkipEnabled")) {
            root.addProperty("irisStaticSkipEnabled", false);
            changed = true;
        }
        if (!root.has("modelLoadMaxDistance")) {
            // 26.3 性能优化新增的"加载前距离闸门"。旧配置补一个默认值：
            // 取值与代码里的默认值一致（行为不变），只是让这个开关在配置文件里看得见、可调。
            root.addProperty("modelLoadMaxDistance", 64.0);
            changed = true;
        }
        if (!root.has("modelHeightArmReachEnabled")) {
            root.addProperty("modelHeightArmReachEnabled", false);
            changed = true;
        }
        if (!root.has("ragdollAutoFreezeAndLodEnabled")) {
            root.addProperty("ragdollAutoFreezeAndLodEnabled", false);
            changed = true;
        }
        if (!root.has("highPrecisionModelLimitEnabled")) {
            root.addProperty("highPrecisionModelLimitEnabled", true);
            changed = true;
        }
        if (!root.has("highPrecisionModelLimit")) {
            root.addProperty("highPrecisionModelLimit", 16);
            changed = true;
        }
        if (!root.has("lodPreset")) {
            root.addProperty("lodPreset", "BALANCED");
            changed = true;
        }
        if (!root.has("frustumCullingEnabled")) {
            root.addProperty("frustumCullingEnabled", true);
            changed = true;
        }
        if (!root.has("toonStyle")) {
            root.addProperty("toonStyle", 0);
            changed = true;
        }
        if (!root.has("modelEmission")) {
            root.addProperty("modelEmission", 0.0);
            changed = true;
        }
        if (!root.has("simpleTextMode")) {
            root.addProperty("simpleTextMode", true);
            changed = true;
        }
        if (!root.has("ragdollFriction")) {
            root.addProperty("ragdollFriction", 0.70);
            changed = true;
        }
        if (!root.has("ragdollRestitution")) {
            root.addProperty("ragdollRestitution", 0.04);
            changed = true;
        }
        if (!root.has("ragdollLinearDamping")) {
            root.addProperty("ragdollLinearDamping", 0.22);
            changed = true;
        }
        if (!root.has("ragdollAngularDamping")) {
            root.addProperty("ragdollAngularDamping", 0.55);
            changed = true;
        }
        if (!root.has("ragdollGravityMultiplier")) {
            root.addProperty("ragdollGravityMultiplier", 1.00);
            changed = true;
        }
        if (previousVersion < 4) {
            int keepSeconds = readIntOrDefault(root, "ragdollPhysicsKeepSeconds", -1);
            if (!root.has("ragdollPhysicsKeepSeconds") || keepSeconds == 60 || keepSeconds < 5) {
                root.addProperty("ragdollPhysicsKeepSeconds", 5);
                changed = true;
            }
        }
        if (previousVersion < 5) {
            if (!root.has("mpSyncEnabled")) { root.addProperty("mpSyncEnabled", false); changed = true; }
            if (!root.has("mpP2pEnabled")) { root.addProperty("mpP2pEnabled", true); changed = true; }
            if (!root.has("mpSyncCustomBones")) { root.addProperty("mpSyncCustomBones", true); changed = true; }
            if (!root.has("mpSyncRagdoll")) { root.addProperty("mpSyncRagdoll", false); changed = true; }
            if (!root.has("mpSyncMorphs")) { root.addProperty("mpSyncMorphs", true); changed = true; }
            if (!root.has("mpMaxP2pPeers")) { root.addProperty("mpMaxP2pPeers", 12); changed = true; }
            if (!root.has("mpP2pGraceSeconds")) { root.addProperty("mpP2pGraceSeconds", 120); changed = true; }
            if (!root.has("mpSyncRateHz")) { root.addProperty("mpSyncRateHz", 15); changed = true; }
            if (!root.has("mpSyncMaxDistance")) { root.addProperty("mpSyncMaxDistance", 48.0); changed = true; }
            if (!root.has("mpCustomStunServers")) { root.addProperty("mpCustomStunServers", ""); changed = true; }
        }
        if (previousVersion < 6) {
            if (!root.has("mpSmoothingEnabled")) { root.addProperty("mpSmoothingEnabled", true); changed = true; }
            if (!root.has("mpSyncMaxChunks")) { root.addProperty("mpSyncMaxChunks", 12); changed = true; }
        }
        if (previousVersion < 7) {
            root.addProperty("mpSyncRagdoll", false);
            changed = true;
        }
        changed |= root.remove("autoDownloadNearbyModels") != null;
        changed |= root.remove("autoDownloadRadius") != null;
        changed |= root.remove("gpuMorphEnabled") != null;
        changed |= root.remove("maxBones") != null;
        root.addProperty("schemaVersion", CURRENT_SCHEMA_VERSION);
        return changed;
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicFailure) {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackFailure) {
                fallbackFailure.addSuppressed(atomicFailure);
                throw fallbackFailure;
            }
        }
    }
}
