/* 文件职责：管理死亡布娃娃尸体的登记、模型接管、物理启停、保留策略与新管线提交。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.mojang.blaze3d.systems.RenderSystem;
import com.shiroha.mmdskin.bridge.NativePortAdapters;
import com.shiroha.mmdskin.bridge.runtime.NativeRagdollPort;
import com.shiroha.mmdskin.client.entity.EntityModelSelection;
import com.shiroha.mmdskin.client.firstperson.FirstPersonCamera;
import com.shiroha.mmdskin.client.model.ModelKey;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.config.ModelConfigData;
import com.shiroha.mmdskin.config.ModelConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 死亡布娃娃管理器（客户端，从零实现）。
 *
 * <p>核心设计约定：
 * <ul>
 *   <li><b>每次死亡一条独立记录</b>：{@code corpses} 用自增 corpseId 做 key，不用实体 UUID
 *       （玩家复活后 UUID 不变，按 UUID 去重会导致同一玩家第二次死亡不创建尸体）。
 *       同时维护 entity 对象身份 → corpseId 索引，渲染抑制查询 O(1)。</li>
 *   <li><b>地面用方块射线检测</b>：从尸体位置向下 {@link ClipContext} 打射线取真实承重面，
 *       不用 Heightmap——高度图只认"该列最高方块"，悬洞/隧道/树叶/水面都会误判。</li>
 *   <li><b>实体引用弱持有</b>：失败冷却表用 {@link WeakHashMap}，实体被回收后条目自动消失。</li>
 *   <li><b>26.3 新管线</b>：尸体不再走 {@code RenderType}/{@code MultiBufferSource}，
 *       改为与其它 MMD 模型同一条链——{@code MmdFrameUpdater.updateOnce} 推进骨骼，
 *       再把 {@link MmdDrawRequest} 塞进 {@code FrameRenderQueue}，由
 *       {@code MmdGpuDrawDevice} 统一开 Render Pass 提交。</li>
 * </ul>
 */
public final class RagdollManager {
    private static final Logger LOGGER = LogManager.getLogger();

    private static final RagdollManager INSTANCE = new RagdollManager();

    /** 世界坐标 ↔ 模型局部单位换算（与引擎 UNIT_TO_M 一致）。 */
    private static final float MODEL_SCALE = 0.09f;

    /** 世界重力（米/s²，负值向下）。 */
    private static final float GRAVITY_METERS_PER_SEC2 = -9.81f;

    /**
     * 一个"模型单位"实际对应多少米。
     *
     * <p>渲染侧把整个模型根矩阵按 {@code renderScale = 0.09 × 用户模型缩放} 缩放
     * （见 {@code MmdModelInstance#applyModelConfig} 与 {@code MmdGpuDrawDevice} 的 modelMatrix.scale），
     * 所以骨骼位移进入世界坐标时一定会被乘上这个系数。物理换算必须用同一个值，
     * 否则用户把模型缩放调离 1.0 时，布娃娃的初速度 / 重力 / 地面高度会整体偏掉一个缩放因子。
     *
     * <p>模型缩放为 1.0 时返回 0.09，与引擎 {@code UNIT_TO_M} 完全一致，
     * 重力也算成 -9.81 / 0.09 = -109（正是引擎默认值）→ 行为与旧版逐位相同。
     */
    private static float unitToMeter(String modelName) {
        float scale = 1.0f;
        try {
            ModelConfigData config = ModelConfigManager.getLiveConfig(modelName);
            if (config != null && Float.isFinite(config.modelScale) && config.modelScale > 0.0f) {
                scale = config.modelScale;
            }
        } catch (RuntimeException e) {
            // 配置读取失败时退回 1.0（等价于旧的固定 0.09 行为）。
            LOGGER.warn("[Ragdoll] 读取模型缩放失败，退回默认单位换算: {}", modelName, e);
        }
        return MODEL_SCALE * scale;
    }

    /**
     * 死亡动画要跳过的开头帧数（30fps）。
     *
     * <p>MMD 死亡动画的第 0 帧通常是**绑定姿势**（站直、手臂微张）。死亡时若从第 0 帧
     * 渐变过去，交叉淡入会让手臂从"垂着"慢慢"张开到两侧"——看起来就是角色先僵一下。
     */
    public static final float DEATH_ANIM_SKIP_FRAMES = 3.0f;
    static final float DEGREES_TO_RADIANS = (float) Math.PI / 180.0F;

    /** 模型缓存续命 / 重载检测间隔（毫秒）。 */
    private static final long CACHE_TOUCH_INTERVAL_MS = 5000;
    /** 布娃娃启动失败后的重试冷却（毫秒）。 */
    private static final long FAILED_RETRY_COOLDOWN_MS = 5000;
    /** 模型就绪后至少渲染这么多帧才允许启物理（骨骼必须先离开绑定姿势）。 */
    static final int MIN_RENDERED_FRAMES = 3;
    /** 模型就绪后最多等这么久就无条件启物理（防止尸体在视野外永不启物理）。 */
    private static final long RENDER_READY_FALLBACK_MS = 2000L;
    /** 双方均开启布娃娃同步时，接收端等待对端单包初态的最长宽限期（一旦到达立刻本地开算，避免先开算再歪掉）。 */
    private static final long REMOTE_RAGDOLL_WAIT_MS = 1000L;
    /** 接收端允许对端初态起点偏离本地尸体坐标的最大距离（格），防止陈旧包跨图拉扯尸体。 */
    private static final double MAX_REMOTE_RAGDOLL_START_DISTANCE = 16.0;
    /** 进服即死亡时保留的本地物理塌倒窗口（毫秒），到点后冻结，避免半空定格或沉入空区块。 */
    private static final long JOIN_DEAD_FREEZE_DELAY_MS = 1000L;
    /** 与协议兼容的基准身高（模型单位，modelScale=1.0 时保持 17.5f）。 */
    private static final float BASE_MP_MODEL_HEIGHT_UNITS = 17.5f;
    /** 尸体模型的 ownerId 前缀（每条尸体记录一个独立模型实例）。 */
    private static final String CORPSE_OWNER_PREFIX = "corpse:";

    /** 每次死亡一个独立记录；key = 自增 corpseId。 */
    private final Map<Long, CorpseRecord> corpses = new LinkedHashMap<>();
    private long nextCorpseId = 1L;

    /** entity 对象身份 → corpseId 索引（渲染抑制查询 O(1)；仅客户端线程访问）。 */
    private final IdentityHashMap<LivingEntity, Long> corpseIdByEntity = new IdentityHashMap<>();
    /**
     * 实体 UUID → 尸体 id。渲染路由手里只有快照里的实体 UUID（拿不到实体对象），
     * 用这张表做 O(1) 查找，避免每帧遍历全部尸体。
     */
    private final Map<UUID, Long> corpseIdByEntityId = new HashMap<>();

    /** 布娃娃启动失败的实体（5 秒内不重试；WeakHashMap 随实体回收自动清理）。 */
    private final WeakHashMap<LivingEntity, Long> failedAttempts = new WeakHashMap<>();

    /**
     * 待销毁的尸体模型 ownerId 队列。
     *
     * <p>尸体登记发生在渲染过程中（渲染栈里的死亡解析点），伴随的"上限逐出 → 销毁模型"
     * 如果同步执行，会在画面绘制到一半时删除 GL 对象——紧接着新尸体的工厂创建新对象时
     * 拿到被 GL 复用的 id，加上 Mojang 状态缓存失同步，新尸体就会出现空贴图/闪一下/连锁消失。
     * 销毁一律入队，延迟到 tick（帧间隙）执行。
     */
    private final CorpseModelLifecycle modelLifecycle = new CorpseModelLifecycle();
    private final CorpseRenderSubmitter renderSubmitter = new CorpseRenderSubmitter();

    private final NativeRagdollPort ragdollPort = NativePortAdapters.ragdoll();
    private final RagdollNativeGateway nativeGateway = new RagdollNativeGateway(ragdollPort);

    // ======== 死亡界面劫持与灵魂出窍相机 ========
    private final RagdollDeathCamController deathCamController = new RagdollDeathCamController();
    /** 当前世界（换世界 / 断线时清空尸体）。 */
    private Level trackedLevel;
    /** 标记当前世界内是否见过本地玩家存活；若进服即处于死亡状态则冻结其布娃娃物理，避免未收到地形区块时无限坠落重建。 */
    private boolean localAliveObserved;
    private boolean localJoinedDead;
    private final RagdollSharedWorldSync sharedWorldSync = new RagdollSharedWorldSync(ragdollPort);
    private final CorpseFreezeController freezeController =
            new CorpseFreezeController(nativeGateway, sharedWorldSync);
    private boolean lastWorldInteractionEnabled;
    private boolean lastCloseEyesOnDeath;

    private RagdollManager() {
    }

    public static RagdollManager getInstance() {
        return INSTANCE;
    }

    // ========================================================================
    // 死亡触发
    // ========================================================================

    /**
     * 尝试为死亡实体登记尸体（渲染层死亡解析点调用，每帧可重复调用，内部幂等）。
     *
     * @param entity    死亡中的实体
     * @param modelName 该实体当前使用的 MMD 模型名（没有 MMD 模型则不登记）
     * @return true = 该实体的尸体管线已登记
     */
    public boolean tryEnterRagdoll(LivingEntity entity, String modelName) {
        if (!ConfigManager.isRagdollEnabled()) {
            return false;
        }
        if (entity == null || modelName == null || modelName.isBlank()) {
            return false;
        }
        if (!entity.isDeadOrDying()) {
            // 复活后的新实体对象：UUID 相同，但已经不是那具尸体对应的死亡实体。
            // 必须把旧尸体从 UUID 索引里摘掉，否则渲染路由会连复活后的本体一起抑制掉
            //（玩家复活后整个人凭空消失，直到尸体被逐出为止）。
            // 若该实体对象刚刚由死亡包提前登记且血量状态延迟 1 帧同步，则不误摘索引。
            if (!corpseIdByEntity.containsKey(entity)) {
                dropSuppressionIndex(entity.getUUID());
            }
            return false;
        }
        return enterRagdollInternal(entity, modelName);
    }

    /**
     * 在客户端死亡事件 / 死亡包到达瞬间登记尸体（用于开启「死亡一定创建尸体」时覆盖立即重生与未渲染死亡帧场景）。
     */
    public boolean tryEnterRagdollFromDeathEvent(LivingEntity entity) {
        if (!ConfigManager.isRagdollEnabled() || !ConfigManager.isRagdollForceCreateOnDeath()) {
            return false;
        }
        if (entity == null || entity.isRemoved()) {
            return false;
        }
        if (corpseIdByEntity.containsKey(entity)) {
            return true;
        }
        String modelName = EntityModelSelection.resolveModelName(entity);
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        return enterRagdollInternal(entity, modelName);
    }

    /**
     * 立即重生后新的 {@code LocalPlayer} 落地时，立刻解除同 UUID 的渲染抑制索引（尸体本身保持存在）。
     */
    public void onLocalPlayerRespawn(LivingEntity newPlayer) {
        if (newPlayer == null || corpseIdByEntity.containsKey(newPlayer)) {
            return;
        }
        dropSuppressionIndex(newPlayer.getUUID());
    }

    private boolean enterRagdollInternal(LivingEntity entity, String modelName) {
        if (corpseIdByEntity.containsKey(entity)) {
            return true;
        }
        Long lastFail = failedAttempts.get(entity);
        if (lastFail != null && System.currentTimeMillis() - lastFail < FAILED_RETRY_COOLDOWN_MS) {
            return false;
        }
        Minecraft mcJoinCheck = Minecraft.getInstance();
        if (mcJoinCheck != null && entity == mcJoinCheck.player && !localAliveObserved && entity.isDeadOrDying()) {
            localJoinedDead = true;
        }

        UUID subjectId = entity.getUUID();
        double groundWorldY = freezeController.sampleGroundY(
                entity.level(), entity.getX(), entity.getY(), entity.getZ(), entity.getY());
        // 单位换算随该模型的实际渲染缩放走（渲染缩放 = 0.09 × 用户模型缩放）。
        float unitToMeter = unitToMeter(modelName);
        float[] params = buildRagdollParams(entity, groundWorldY, unitToMeter);

        // 尸体专用缓存键：每次死亡独立（带 corpseId）——每具尸体的实例、动画、物理完全独立，
        // 同玩家的多具尸体可以共存且互不联动。
        long corpseId = nextCorpseId++;
        ModelKey corpseKey = new ModelKey(modelName,
                CORPSE_OWNER_PREFIX + subjectId + "|" + corpseId, ModelKey.Usage.ENTITY);

        CorpseRecord corpse = new CorpseRecord(
                corpseId, subjectId, entity, corpseKey,
                System.currentTimeMillis(), params, unitToMeter,
                entity.getX(), entity.getY(), entity.getZ(),
                entity.yBodyRot,
                groundWorldY);
        corpses.put(corpseId, corpse);
        corpseIdByEntity.put(entity, corpseId);
        corpseIdByEntityId.put(subjectId, corpseId);
        evictOverflow();

        LOGGER.info("[Ragdoll] 尸体登记: id={} {} (model={}, 当前 {} 具)",
                corpseId, subjectId, modelName, corpses.size());
        return true;
    }

    /**
     * 布娃娃启动参数快照。契约见 {@link com.shiroha.mmdskin.bridge.runtime.NativeRagdollPort}。
     *
     * @param unitToMeter 一个模型单位对应多少米（已含用户模型缩放）
     */
    private float[] buildRagdollParams(LivingEntity entity, double groundWorldY, float unitToMeter) {
        float[] params = new float[20];
        // [0] 模型局部地面高度（实体脚底相对模型原点）
        params[0] = (float) ((groundWorldY - entity.getY()) / unitToMeter);
        // [1-3] 死亡初速度（世界 m/s；引擎按 yaw 旋转换算到模型局部空间）。
        // 对普通攻击自带的原版击退/死亡小跳做衰减过滤，防止随便挨一下就飞出几米；强击退/高空坠落仍保留惯性。
        Vec3 delta = entity.getDeltaMovement();
        float[] handoffVel = sanitizeHandoffVelocity(delta.x * 20.0, delta.y * 20.0, delta.z * 20.0);
        params[1] = handoffVel[0];
        params[2] = handoffVel[1];
        params[3] = handoffVel[2];
        // [4] yaw（弧度，速度换算用）
        params[4] = entity.yBodyRot * DEGREES_TO_RADIANS;
        // [5] 厚度 / [6] 摩擦 / [7] 恢复 / [8] 线阻尼 / [9] 角阻尼：启动时按实时配置写入基准值或随机扰动
        params[6] = ConfigManager.getRagdollFriction();
        params[7] = ConfigManager.getRagdollRestitution();
        params[8] = ConfigManager.getRagdollLinearDamping();
        params[9] = ConfigManager.getRagdollAngularDamping();
        // [10] 重力 Y（模型单位/s²）。必须显式给，不能留 0 走引擎默认：
        //      引擎默认是 -9.81 / 0.09，只在模型缩放 = 1.0 时才与真实重力一致。
        //      此处保持未乘 ragdollGravityMultiplier 的基准重力，启用物理时统一乘一次避免双重相乘。
        params[10] = GRAVITY_METERS_PER_SEC2 / unitToMeter;
        // [11] 关节强度（用户配置；引擎侧默认 1.40）
        params[11] = ConfigManager.getRagdollJointStrength();
        // [12] 总质量 / [13] 手臂限位：0 = 引擎默认
        // [14] 世界米 → 模型单位换算（含用户模型缩放；速度换算用）
        params[14] = unitToMeter;
        // [15] 随机倒地种子（0 = 关闭；>0 = 开启随机并作为种子）
        params[15] = nextRagdollRandomSeed();
        // [16-19] 世界物理交互标志与相对锚点偏移（启物理当刻在 enableRagdollOn 最终填写）
        return params;
    }

    // ========================================================================
    // 每 tick：模型就绪检测 + 保留策略 + 相机劫持
    // ========================================================================

    public void tick(Minecraft minecraft) {
        drainPendingModelDisposals();
        if (trackedLevel != minecraft.level) {
            // 换世界 / 断线：尸体全部失效
            trackedLevel = minecraft.level;
            localAliveObserved = false;
            localJoinedDead = false;
            clearAll();
        }
        if (minecraft.player != null) {
            if (!minecraft.player.isDeadOrDying()) {
                localAliveObserved = true;
                localJoinedDead = false;
            } else if (!localAliveObserved) {
                localJoinedDead = true;
            }
        }
        boolean worldInteractionEnabled = ConfigManager.isRagdollWorldInteractionEnabled();
        if (worldInteractionEnabled != lastWorldInteractionEnabled) {
            lastWorldInteractionEnabled = worldInteractionEnabled;
            if (!corpses.isEmpty()) {
                LOGGER.info("[Ragdoll] 世界物理交互开关切换（{}），重建现有尸体环境: {} 具",
                        worldInteractionEnabled ? "开启" : "关闭", corpses.size());
                clearAll();
            } else {
                sharedWorldSync.safeConfigure(worldInteractionEnabled, ConfigManager.getRagdollWorldInteractionTierIndex(), -64.0f);
            }
        }
        boolean closeEyesOnDeath = ConfigManager.isRagdollCloseEyesOnDeath();
        if (closeEyesOnDeath != lastCloseEyesOnDeath) {
            lastCloseEyesOnDeath = closeEyesOnDeath;
            nativeGateway.safeSetCloseEyesOnDeath(closeEyesOnDeath);
        }
        if (!ConfigManager.isRagdollEnabled()) {
            // 布娃娃开关被关掉：已存在的尸体要立刻清掉，否则它们还会继续被推进、
            // 继续占用 Bullet 物理，直到保留策略或保持期到期。
            if (!corpses.isEmpty()) {
                LOGGER.info("[Ragdoll] 布娃娃已关闭，清除现有尸体 {} 具", corpses.size());
                clearAll();
            }
            tickCameraHijack(minecraft);
            return;
        }
        if (corpses.isEmpty()) {
            sharedWorldSync.clearIfAnchored();
            // 尸体被逐空后仍要继续维护相机劫持，否则玩家会永久停在第三人称
            tickCameraHijack(minecraft);
            return;
        }
        if (minecraft.player == null || minecraft.level == null) {
            clearAll();
            return;
        }
        long now = System.currentTimeMillis();

        Iterator<CorpseRecord> it = corpses.values().iterator();
        while (it.hasNext()) {
            CorpseRecord corpse = it.next();

            // 保留策略逐出
            if (shouldEvictCorpse(minecraft, corpse, now)) {
                releaseCorpse(corpse);
                it.remove();
                continue;
            }

            // 模型就绪检测（异步加载完成 → 接管渲染并播死亡动画）；
            // 若模型实例已被外部销毁且未开启测试版重载保留，则立刻无差别清除尸体记录。
            if (corpse.lease != null
                    && (corpse.model == null || corpse.model.handle() == 0L)
                    && !ConfigManager.isRagdollBetaReloadPreserveEnabled()) {
                releaseCorpse(corpse);
                it.remove();
                continue;
            }
            if (corpse.model == null
                    || (corpse.lease != null && corpse.model.handle() == 0L)
                    || now - corpse.lastCacheTouchMs > CACHE_TOUCH_INTERVAL_MS) {
                corpse.lastCacheTouchMs = now;
                touchCache(corpse);
            }

            // 登记即跟踪死亡实体（击退/下落还在飞）：尸体模型出现的位置、启物理的交接速度都来自这里；
            // 一旦进入过布娃娃，后续重载绝不能再把坐标强行拽回原实体当前坐标。
            if (!corpse.ragdollReady
                    && !corpse.hasRagdolledBefore
                    && corpse.mpRemoteStart == null
                    && corpse.sourceEntity != null && !corpse.sourceEntity.isRemoved()
                    && !(corpse.sourceEntity instanceof net.minecraft.client.player.LocalPlayer
                            && minecraft.player != corpse.sourceEntity)) {
                corpse.trackSourceEntity(corpse.sourceEntity);
            }

            freezeController.updateCenterAndSharedWake(corpse, worldInteractionEnabled, now);
            freezeController.updateGroundAndAutoUnfreeze(minecraft.level, corpse, now);

            // 刷新尸体所在位置的原版打包光照（tick 频率即可；26.3 没有 LevelRenderer.getLightColor）
            refreshPackedLight(minecraft.level, corpse);

            freezeController.updateFreezeState(corpse, now);
            if (corpse.joinDeadFreezePending
                    && corpse.ragdollReady
                    && !corpse.permanentFrozen
                    && now - corpse.ragdollReadyMs >= JOIN_DEAD_FREEZE_DELAY_MS) {
                corpse.joinDeadFreezePending = false;
                corpse.physicsFrozen = true;
                corpse.autoFrozen = false;
                corpse.permanentFrozen = true;
                nativeGateway.safeFreezeRagdoll(corpse.handle());
                LOGGER.info("[Ragdoll] 进服即死亡物理窗口到点({} ms)，已冻结尸体: id={}",
                        JOIN_DEAD_FREEZE_DELAY_MS, corpse.id);
            }

            // 联机布娃娃单包初态同步：倒地瞬间发送方向向量/关节强度/随机物理参数；接收端收到后直接用该参数本地演算
            syncCorpseMultiplayer(minecraft, corpse, now);

            // 死亡动画窗口结束 → 从当前姿势启物理。
            // 前置：模型至少实际渲染过 3 帧（动画已应用到骨骼，离开 T-pose）；
            // 兜底：2 秒后无条件启用，防止尸体在视野外永不启物理。
            // 若双方都开启了布娃娃同步，宽限期内优先等对端单包初态（收到 mpRemoteStart 立刻放行开算，不干等）。
            boolean awaitingRemoteStart = corpse.sourceEntity != minecraft.player
                    && corpse.sourceEntity instanceof net.minecraft.world.entity.player.Player
                    && corpse.mpRemoteStart == null
                    && com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager.getInstance()
                            .shouldExpectRemoteRagdoll(corpse.subjectId)
                    && (now - corpse.readyMs < REMOTE_RAGDOLL_WAIT_MS);
            if (!awaitingRemoteStart
                    && corpse.renderReady && !corpse.ragdollReady
                    && corpse.readyMs > 0L
                    && (corpse.renderedFrames >= MIN_RENDERED_FRAMES
                        || now - corpse.readyMs >= RENDER_READY_FALLBACK_MS)) {
                long deathAnimMs = (long) (ConfigManager.getRagdollDeathAnimSeconds() * 1000.0f);
                if (now - corpse.deathTimeMs >= deathAnimMs) {
                    if (!enableRagdollOn(corpse)) {
                        releaseCorpse(corpse);
                        it.remove();
                    }
                }
            }
        }

        evictOverflow();
        syncWorldInteractionTick(minecraft, now, worldInteractionEnabled);
        tickCameraHijack(minecraft);
    }

    private boolean shouldEvictCorpse(Minecraft minecraft, CorpseRecord corpse, long now) {
        boolean hasPlayer = minecraft.player != null;
        double px = hasPlayer ? minecraft.player.getX() : 0.0;
        double py = hasPlayer ? minecraft.player.getY() : 0.0;
        double pz = hasPlayer ? minecraft.player.getZ() : 0.0;
        long keepSeconds = ConfigManager.getCorpseKeepSeconds();
        double keepRadius = ConfigManager.getCorpseKeepRadius();
        RagdollEvictionPolicy.Reason reason = RagdollEvictionPolicy.evaluateEviction(
                ConfigManager.getCorpseKeepMode(),
                corpse.deathTimeMs,
                now,
                keepSeconds,
                hasPlayer,
                corpse.centerX, corpse.centerY, corpse.centerZ,
                px, py, pz,
                keepRadius);
        if (reason == RagdollEvictionPolicy.Reason.EXPIRED) {
            LOGGER.info("[Ragdoll] 保留期到点逐出: id={} ({} s)", corpse.id, keepSeconds);
            return true;
        }
        if (reason == RagdollEvictionPolicy.Reason.OUT_OF_RANGE) {
            LOGGER.info("[Ragdoll] 超出附近保留半径({} 格)逐出: id={}", (int) keepRadius, corpse.id);
            return true;
        }
        return false;
    }

    /** 获取尸体模型；实例被外部销毁时干净复位，等新实例加载后完整重来。 */
    private void touchCache(CorpseRecord corpse) {
        modelLifecycle.touchCache(corpse);
    }

    /** 启物理；false = 启动失败（记冷却并逐出该尸体）。 */
    private boolean enableRagdollOn(CorpseRecord corpse) {
        long handle = corpse.handle();
        if (handle == 0L) {
            return false;
        }
        float[] params = corpse.pendingParams.clone();
        // 交接速度：优先用位置差分 EMA——它是玩家死亡后仍在飞行的"当前真实速度"，
        // 尸体全程跟踪实体，启物理瞬间以此接管轨迹，不分离、不丢失惯性。
        // （×20：EMA 是格/tick，FFI 契约要米/秒）
        // 实体已消失（mob 死亡 20 tick 后被移除）时退回登记时的速度快照。
        if (corpse.velocitySamples >= 2) {
            float[] handoffVel = RagdollPhysicsParamsHelper.mergeHandoffVelocity(
                    params[1], params[2], params[3],
                    corpse.emaVelX * 20.0, corpse.emaVelY * 20.0, corpse.emaVelZ * 20.0);
            params[1] = handoffVel[0];
            params[2] = handoffVel[1];
            params[3] = handoffVel[2];
        }
        LivingEntity source = corpse.sourceEntity;
        if (source != null && !source.isRemoved()) {
            params[4] = source.yBodyRot * DEGREES_TO_RADIANS;
        }
        // 无论本地还是远端初态分支，均同步“死亡闭眼”全局配置到 native 层
        boolean closeEyesOnDeath = ConfigManager.isRagdollCloseEyesOnDeath();
        lastCloseEyesOnDeath = closeEyesOnDeath;
        nativeGateway.safeSetCloseEyesOnDeath(closeEyesOnDeath);

        var remoteStart = corpse.mpRemoteStart;
        float baseGravityY = GRAVITY_METERS_PER_SEC2 / corpse.unitToMeter;
        float resolvedGravityMult;
        if (remoteStart != null) {
            // 对齐远端初态起点、朝向与地面高度（兼顾新版 77 字节完整包与旧版 37 字节包）
            corpse.x = remoteStart.worldX();
            corpse.y = remoteStart.worldY();
            corpse.z = remoteStart.worldZ();
            corpse.yawDegrees = (float) Math.toDegrees(remoteStart.yawRadians());
            corpse.centerX = corpse.x;
            corpse.centerY = corpse.y;
            corpse.centerZ = corpse.z;
            params[4] = remoteStart.yawRadians();
            Minecraft mcGround = Minecraft.getInstance();
            if (mcGround != null && mcGround.level != null) {
                corpse.groundWorldY = freezeController.sampleGroundY(
                        mcGround.level, corpse.x, corpse.y, corpse.z, corpse.groundWorldY);
                params[0] = (float) ((corpse.groundWorldY - corpse.y) / corpse.unitToMeter);
            }
        }
        if (remoteStart != null && remoteStart.hasPhysicsParams()) {
            // 远端玩家倒地：直接沿用对端单包发来的速度向量、关节强度、已解析物理参数（含随机结果）与随机姿势种子，
            // 纯本地 Bullet 顺滑演算，中途 0 网络传输。
            params[1] = remoteStart.velX();
            params[2] = remoteStart.velY();
            params[3] = remoteStart.velZ();
            params[6] = remoteStart.friction();
            params[7] = remoteStart.restitution();
            params[8] = remoteStart.linearDamping();
            params[9] = remoteStart.angularDamping();
            resolvedGravityMult = remoteStart.gravityMultiplier();
            params[10] = baseGravityY * resolvedGravityMult;
            params[11] = remoteStart.jointStrength();
            params[15] = remoteStart.randomSeed();
        } else {
            // 重置基准重力与关节强度，保证同一具 Corpse 二次启物理或重算时完全幂等（避免 params[10] 累乘或被 0 锁死）
            RagdollPhysicsParamsHelper.resetBaseGravity(params, GRAVITY_METERS_PER_SEC2, MODEL_SCALE);
            params[11] = ConfigManager.getRagdollJointStrength();
            float baseFriction = ConfigManager.getRagdollFriction();
            float baseRestitution = ConfigManager.getRagdollRestitution();
            float baseLinearDamping = ConfigManager.getRagdollLinearDamping();
            float baseAngularDamping = ConfigManager.getRagdollAngularDamping();
            float baseGravityMultiplier = ConfigManager.getRagdollGravityMultiplier();
            if (ConfigManager.isRagdollRandomPhysicsEnabled()) {
                RagdollPhysicsParamsHelper.applyRandomPhysicsParams(
                        params,
                        java.util.concurrent.ThreadLocalRandom.current(),
                        ConfigManager.getRagdollRandomPhysicsMin(),
                        ConfigManager.getRagdollRandomPhysicsMax(),
                        baseFriction,
                        baseRestitution,
                        baseLinearDamping,
                        baseAngularDamping,
                        baseGravityMultiplier);
            } else {
                RagdollPhysicsParamsHelper.applyPhysicsBaseParams(
                        params,
                        baseFriction,
                        baseRestitution,
                        baseLinearDamping,
                        baseAngularDamping,
                        baseGravityMultiplier);
            }
            params[15] = nextRagdollRandomSeed();
            resolvedGravityMult = Math.abs(baseGravityY) > 1e-4f
                    ? params[10] / baseGravityY
                    : 1.0f;
        }
        boolean worldInteraction = ConfigManager.isRagdollWorldInteractionEnabled();
        lastWorldInteractionEnabled = worldInteraction;
        if (worldInteraction) {
            Minecraft mc = Minecraft.getInstance();
            Level level = mc != null ? mc.level : null;
            sharedWorldSync.ensureAnchor(corpse.x, corpse.y, corpse.z);
            int tierIndex = ConfigManager.getRagdollWorldInteractionTierIndex();
            float minRelY = level != null ? (float) (level.getMinY() - sharedWorldSync.anchorY()) : -64.0f;
            sharedWorldSync.safeConfigure(true, tierIndex, minRelY);
            if (level != null) {
                RagdollWorldInteraction.TierSpec spec = RagdollWorldInteraction.specForTier(tierIndex);
                sharedWorldSync.beginCenterCollection();
                for (CorpseRecord existing : corpses.values()) {
                    if (existing.ragdollReady && !existing.permanentFrozen) {
                        sharedWorldSync.appendCenter(existing.centerX, existing.centerY, existing.centerZ);
                    }
                }
                sharedWorldSync.appendCenter(corpse.x, corpse.y, corpse.z);
                sharedWorldSync.syncTerrainNow(level, tierIndex, spec, System.currentTimeMillis());
            }
            params[16] = 1.0f;
            params[17] = (float) (corpse.x - sharedWorldSync.anchorX());
            params[18] = (float) (corpse.y - sharedWorldSync.anchorY());
            params[19] = (float) (corpse.z - sharedWorldSync.anchorZ());
        } else {
            params[16] = 0.0f;
            params[17] = 0.0f;
            params[18] = 0.0f;
            params[19] = 0.0f;
        }
        corpse.hasPrevWorldPartPos = false;
        Minecraft mc = Minecraft.getInstance();
        boolean freezeOnJoinDead = mc != null && corpse.sourceEntity == mc.player && localJoinedDead;
        if (freezeOnJoinDead) {
            // 刚进世界就已经处于死亡状态时服务端可能尚未下发地形区块：
            // 改走本地脚底地面平面（params[16]=0, params[0]=0）并清零初速度，保留 1 秒自然塌倒物理后再冻结。
            params[0] = 0.0f;
            params[1] = 0.0f;
            params[2] = 0.0f;
            params[3] = 0.0f;
            params[16] = 0.0f;
            params[17] = 0.0f;
            params[18] = 0.0f;
            params[19] = 0.0f;
        }
        boolean ok = nativeGateway.enterRagdoll(handle, params, corpse.id);
        if (!ok) {
            LOGGER.info("[Ragdoll] 布娃娃启动失败（冷却 {} ms）: id={}", FAILED_RETRY_COOLDOWN_MS, corpse.id);
            failedAttempts.put(corpse.sourceEntity, System.currentTimeMillis());
            return false;
        }
        corpse.ragdollReady = true;
        corpse.hasRagdolledBefore = true;
        corpse.ragdollReadyMs = System.currentTimeMillis();
        if (freezeOnJoinDead) {
            corpse.joinDeadFreezePending = true;
            LOGGER.info("[Ragdoll] 进服即死亡，改用本地脚底地面运行 {} ms 物理后冻结: id={}",
                    JOIN_DEAD_FREEZE_DELAY_MS, corpse.id);
            return true;
        }
        if (mc != null && corpse.sourceEntity == mc.player
                && com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager.getInstance().hasAnyEligibleRagdollPeer()) {
            int syncId = (int) (corpse.id & 0x7FFFFFFFL);
            corpse.mpPublishedStart = true;
            com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager.getInstance()
                    .publishLocalRagdollStart(
                            syncId, corpse.x, corpse.y, corpse.z,
                            params[4], mpModelHeightUnits(corpse),
                            params[1], params[2], params[3],
                            params[11], params[6], params[7], params[8], params[9],
                            resolvedGravityMult, params[15]);
        }
        LOGGER.info("[Ragdoll] 布娃娃启用: id={} 交接速度=({}, {}, {}) m/s",
                corpse.id, params[1], params[2], params[3]);
        return true;
    }

    /** 生成 24-bit 精确浮点安全非零随机种子；关闭随机开关时返回 0。 */
    private static float nextRagdollRandomSeed() {
        return RagdollPhysicsParamsHelper.nextRandomSeed(
                ConfigManager.isRagdollRandomPoseEnabled(),
                java.util.concurrent.ThreadLocalRandom.current());
    }

    static void applyRandomPhysicsParams(float[] params, java.util.Random rng) {
        RagdollPhysicsParamsHelper.applyRandomPhysicsParams(params, rng);
    }

    static void applyRandomPhysicsParams(float[] params, java.util.Random rng, float minStrength, float maxStrength) {
        RagdollPhysicsParamsHelper.applyRandomPhysicsParams(params, rng, minStrength, maxStrength);
    }

    private static float[] sanitizeHandoffVelocity(double vx, double vy, double vz) {
        return RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(vx, vy, vz);
    }

    // ========================================================================
    // 尸体渲染（26.3 新管线：Frame Queue → MmdGpuDrawDevice）
    // ========================================================================

    /**
     * 把已就绪的尸体转换为世界 Frame Queue 请求。
     *
     * <p>与 {@code SceneRenderContributor} 同款：先 {@code updateOnce} 推进骨骼（引擎在
     * {@code UpdateModel} 内部做动画更新 + 布娃娃步进），再把绘制请求塞进队列，
     * 由 {@code MmdGpuDrawDevice} 在统一的 Render Pass 里提交。
     *
     * @param cameraX/cameraY/cameraZ 相机世界坐标（26.3 的模型矩阵是相机相对的）
     */
    public void contribute(double cameraX, double cameraY, double cameraZ,
                           long frameId, float deltaSeconds) {
        renderSubmitter.contribute(
                corpses.values(), cameraX, cameraY, cameraZ, frameId, deltaSeconds,
                deathCamController::isObserving, this::stepSharedWorldOnce);
    }

    static boolean shouldEnableCorpseSoftPhysics(boolean frozen, boolean withinRange, boolean budgetAllowed) {
        return CorpseRenderSubmitter.shouldEnableCorpseSoftPhysics(frozen, withinRange, budgetAllowed);
    }

    /**
     * 当本地玩家死亡且处于「第一人称模型显示 + 完全跟随头部运动」时，
     * 在 Camera.update 之前推进尸体模型物理与动作，并输出与头骨完全一致的第一人称相机位姿。
     */
    public Optional<FirstPersonCamera.CameraPose> resolveFirstPersonCorpseCameraPose(
            Entity entity, long frameId, float deltaSeconds) {
        return renderSubmitter.resolveFirstPersonCorpseCameraPose(
                entity, frameId, deltaSeconds,
                deathCamController::isObserving, this::findCorpseForEntity, this::stepSharedWorldOnce);
    }

    private static void refreshPackedLight(Level level, CorpseRecord corpse) {
        CorpseRenderSubmitter.refreshPackedLight(level, corpse);
    }

    // ========================================================================
    // 实体渲染抑制 / 死亡白烟
    // ========================================================================

    /**
     * 死亡实体本体的渲染抑制。
     *
     * <p><b>尸体能画了才接管</b>，不是"登记即隐藏"：尸体模型是异步加载的，
     * 登记到就绪之间有几帧的空窗；若登记即隐藏，这几帧里本体已被藏掉、尸体又还没就绪，
     * 角色就会凭空闪一下。所以空窗期让本体继续渲染（死亡动画照播），
     * 尸体模型就绪后再由它接管——接得上是因为尸体模型就绪时会按已流逝时间对齐死亡动画。
     * 只对死亡实体本体生效：复活后的新实体 health&gt;0，不受抑制。
     *
     * <p>26.3 上"接管"这一步需要在实体渲染路由里取消本体绘制（见
     * {@code client/draw/MmdRenderRouter} 与平台 mixin），当前由渲染层负责接线；
     * 本方法只提供判定。
     */
    public boolean shouldSuppressEntityRender(LivingEntity entity) {
        if (entity == null || !entity.isDeadOrDying()) {
            return false;
        }
        CorpseRecord corpse = findCorpseForEntity(entity);
        if (corpse == null) {
            return false;
        }
        // 尸体模型还没就绪 -> 本体继续渲染，避免死亡瞬间出现空窗闪烁
        return corpse.renderReady && corpse.model != null;
    }

    /**
     * 把某个 UUID 从抑制索引里摘掉（复活后的新实体对象出现时调用）。
     *
     * <p>只删索引，<b>不动尸体本身</b>——尸体仍然要保留、继续渲染、继续跑物理。
     *
     * <p>为什么需要：玩家复活后 UUID 不变，但实体对象是新的。抑制索引按 UUID 查，
     * 如果不摘掉，渲染路由会把"复活后的本体"也当成死亡实体本体一起抑制掉，
     * 表现为玩家复活后整个人凭空消失（本体、MMD 模型、名牌、手持物全没了）。
     */
    private void dropSuppressionIndex(UUID subjectId) {
        if (subjectId == null) {
            return;
        }
        corpseIdByEntityId.remove(subjectId);
    }

    /** 是否应隐藏该实体的原版死亡白烟（死亡粒子劫持）。 */
    public boolean shouldHideDeathPoof(Entity entity) {
        if (!ConfigManager.isHideDeathPoof()) {
            return false;
        }
        return entity instanceof LivingEntity living && findCorpseForEntity(living) != null;
    }

    /**
     * 渲染路由用的抑制判定：手里只有快照里的实体 UUID，没有实体对象。
     *
     * <p>语义与 {@link #shouldSuppressEntityRender(LivingEntity)} 相同——
     * 尸体模型就绪后，本体不再绘制（否则死亡瞬间会同时看到本体和尸体两重身影）。
     *
     * <p>注意：索引里只登记"当前正在死亡的那个实体对象"对应的尸体。
     * 玩家复活后会有同 UUID 的新实体对象出现，此时 {@link #tryEnterRagdoll} 会把索引摘掉，
     * 所以这里不会误伤复活后的玩家。
     */
    public boolean shouldSuppressEntityRender(UUID entityId) {
        if (entityId == null) {
            return false;
        }
        Long id = corpseIdByEntityId.get(entityId);
        if (id == null) {
            return false;
        }
        CorpseRecord corpse = corpses.get(id);
        if (corpse == null) {
            return false;
        }
        // 尸体模型还没就绪 -> 本体继续渲染，避免死亡瞬间出现空窗闪烁
        return corpse.renderReady && corpse.model != null;
    }

    /** O(1) 身份查找：entity 对象 → corpse。 */
    private CorpseRecord findCorpseForEntity(LivingEntity entity) {
        Long id = corpseIdByEntity.get(entity);
        return id != null ? corpses.get(id) : null;
    }

    public int corpseCount() {
        return corpses.size();
    }

    // ========================================================================
    // 死亡界面劫持（相机）
    // ========================================================================

    /** 死亡界面劫持是否生效（透明死亡屏 + 自动第三人称 + 观战相机）。 */
    public boolean isDeathScreenHijackActive() {
        return deathCamController.isHijackActive();
    }

    /**
     * 切换灵魂出窍状态（死亡屏点击左按钮进入，右键或 ESC 退出）。
     * 指针捕获由 {@code MouseHandlerMixin} 在不关闭死亡界面的前提下直接控制。
     */
    public void toggleDeathCamObserve() {
        if (deathCamController.isObserving()) {
            exitDeathCamObserve();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        double px = 0.0;
        double py = 64.0;
        double pz = 0.0;
        float startYaw = 0.0f;
        if (minecraft.player != null) {
            CorpseRecord corpse = findCorpseForEntity(minecraft.player);
            if (corpse != null) {
                px = corpse.centerX;
                py = corpse.centerY + (corpse.ragdollReady ? 1.1 : 1.5);
                pz = corpse.centerZ;
            } else {
                px = minecraft.player.getX();
                py = minecraft.player.getY() + 1.5;
                pz = minecraft.player.getZ();
            }
            startYaw = minecraft.player.getYHeadRot();
        }
        deathCamController.toggleObserve(px, py, pz, startYaw);
    }

    /** 退出灵魂出窍，恢复死亡界面的按钮操作。 */
    public void exitDeathCamObserve() {
        deathCamController.exitObserve();
    }

    public boolean isDeathCamObserve() {
        return deathCamController.isObserving();
    }

    public double getDeathCamSpeedMultiplier() {
        return deathCamController.getSpeedMultiplier();
    }

    /** 灵魂出窍鼠标环视（灵敏度与原版一致）。 */
    public void deathCamMouseMove(double dx, double dy) {
        deathCamController.onMouseMove(dx, dy, Minecraft.getInstance());
    }

    /** 灵魂出窍滚轮调节飞行速度。 */
    public void deathCamScroll(double delta) {
        deathCamController.onScroll(delta);
    }

    /**
     * 每帧推进灵魂出窍自由飞行，并将移动范围严格限制在内存中已加载的区块内。
     */
    public void stepDeathCamFlight(
            boolean forward, boolean back, boolean left, boolean right,
            boolean up, boolean down, boolean sprint, boolean escapeDown) {
        deathCamController.stepFlight(
                Minecraft.getInstance(),
                forward, back, left, right, up, down, sprint, escapeDown);
    }

    /**
     * 相机接管目标（{@code CameraMixin} 每帧调用）。
     *
     * @return {x, y, z, yawDegrees, pitchDegrees}；非灵魂出窍状态返回 null（不接管）
     */
    public double[] deathCamTarget() {
        return deathCamController.targetSnapshot(Minecraft.getInstance());
    }

    private void tickCameraHijack(Minecraft minecraft) {
        deathCamController.tickCameraHijack(minecraft);
    }

    private void restoreCamera(Minecraft minecraft) {
        deathCamController.restoreCamera(minecraft);
    }

    // ========================================================================
    // 生命周期
    // ========================================================================

    /** 全局模型池重载时：未启用测试版重载保留则立即无差别清除所有现存布娃娃。 */
    public void onModelsReloaded() {
        if (!ConfigManager.isRagdollBetaReloadPreserveEnabled()
                && (!corpses.isEmpty() || sharedWorldSync.hasAnchor())) {
            LOGGER.info("[Ragdoll] 模型重载且未开启测试版重载保留，无差别清除现有尸体 {} 具", corpses.size());
            clearAll();
        }
    }

    /** 断线 / 换世界清理。 */
    public void clearAll() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null && !RenderSystem.isOnRenderThread()) {
            // 若在网络线程等非渲染线程触发断线清理，切回渲染线程整体清理，防止与 tick()/contribute() 竞态及 RenderSystem 跨线程崩溃
            minecraft.execute(this::clearAll);
            return;
        }
        for (CorpseRecord corpse : corpses.values()) {
            releaseCorpse(corpse);
        }
        corpses.clear();
        corpseIdByEntity.clear();
        corpseIdByEntityId.clear();
        failedAttempts.clear();
        sharedWorldSync.resetAll();
        drainPendingModelDisposals();
        restoreCamera(minecraft);
    }

    private void evictOverflow() {
        int max = ConfigManager.getMaxCorpses();
        if (max <= 0 || corpses.size() <= max) {
            return;
        }
        ArrayList<CorpseRecord> sorted = new ArrayList<>(corpses.values());
        sorted.sort(Comparator.comparingLong(c -> c.deathTimeMs));
        int toEvict = corpses.size() - max;
        for (int i = 0; i < toEvict && i < sorted.size(); i++) {
            CorpseRecord corpse = sorted.get(i);
            corpses.remove(corpse.id);
            releaseCorpse(corpse);
            sharedWorldSync.markTerrainDirty();
            LOGGER.info("[Ragdoll] 数量上限逐出: id={}", corpse.id);
        }
    }

    private static float mpModelHeightUnits(CorpseRecord corpse) {
        return BASE_MP_MODEL_HEIGHT_UNITS * (corpse.unitToMeter / MODEL_SCALE);
    }

    private void syncCorpseMultiplayer(Minecraft minecraft, CorpseRecord corpse, long now) {
        if (corpse.sourceEntity == minecraft.player
                || !(corpse.sourceEntity instanceof net.minecraft.world.entity.player.Player)) {
            return;
        }
        // 只在启物理之前接收一次对端倒地单包初态（位置/朝向/方向向量/关节强度/随机物理值/种子）；
        // 进入本地 Bullet 后完全本地顺滑演算，中途 0 网络同步，也不会强行拽回造成卡顿/瞬移。
        if (corpse.ragdollReady || corpse.mpRemoteStart != null) {
            return;
        }
        var mp = com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager.getInstance();
        var remoteStart = mp.consumeRemoteRagdollStartForPlayer(corpse.subjectId, corpse.deathTimeMs, now);
        if (remoteStart == null) {
            return;
        }
        double dx = remoteStart.worldX() - corpse.x;
        double dy = remoteStart.worldY() - corpse.y;
        double dz = remoteStart.worldZ() - corpse.z;
        double maxDistSq = MAX_REMOTE_RAGDOLL_START_DISTANCE * MAX_REMOTE_RAGDOLL_START_DISTANCE;
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)
                || (dx * dx + dy * dy + dz * dz) > maxDistSq) {
            LOGGER.info("[Ragdoll] 丢弃过远或异常的远端初态包: id={} player={} startId={} dist={}",
                    corpse.id, corpse.subjectId, remoteStart.corpseSyncId(),
                    String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(dx * dx + dy * dy + dz * dz)));
            return;
        }
        corpse.mpRemoteStart = remoteStart;
        corpse.x = remoteStart.worldX();
        corpse.y = remoteStart.worldY();
        corpse.z = remoteStart.worldZ();
        corpse.yawDegrees = (float) Math.toDegrees(remoteStart.yawRadians());
        corpse.centerX = corpse.x;
        corpse.centerY = corpse.y;
        corpse.centerZ = corpse.z;
        LOGGER.info("[Ragdoll] 应用远端布娃娃初态: id={} player={} startId={} hasPhysics={} pos=({}, {}, {})",
                corpse.id, corpse.subjectId, remoteStart.corpseSyncId(), remoteStart.hasPhysicsParams(),
                String.format(java.util.Locale.ROOT, "%.2f", corpse.x),
                String.format(java.util.Locale.ROOT, "%.2f", corpse.y),
                String.format(java.util.Locale.ROOT, "%.2f", corpse.z));
    }

    private void releaseCorpse(CorpseRecord corpse) {
        long handle = corpse.handle();
        if (corpse.mpPublishedStart) {
            com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager.getInstance()
                    .publishLocalRagdollRemove((int) (corpse.id & 0x7FFFFFFFL));
            corpse.mpPublishedStart = false;
        }
        nativeGateway.disableRagdoll(handle, corpse.id);
        Long indexedId = corpseIdByEntity.get(corpse.sourceEntity);
        if (indexedId != null && indexedId == corpse.id) {
            corpseIdByEntity.remove(corpse.sourceEntity);
        }
        Long uuidIndexedId = corpseIdByEntityId.get(corpse.subjectId);
        if (uuidIndexedId != null && uuidIndexedId == corpse.id) {
            corpseIdByEntityId.remove(corpse.subjectId);
        }
        // 立即彻底销毁尸体模型实例（GL 缓冲 + 贴图引用 + native 模型）。
        // 销毁不入队执行处：入队后由 tick 在帧间隙执行（见 pendingModelDisposals），
        // 绝不在渲染过程中删 GL 对象。
        modelLifecycle.enqueueDisposal(corpse.corpseKey.ownerId());
        closeLease(corpse);
        corpse.model = null;
    }

    /** 在帧间隙执行待销毁队列（tick 开头调用；绝不在渲染过程中调）。 */
    private void drainPendingModelDisposals() {
        modelLifecycle.drainPendingModelDisposals();
    }

    private static void closeLease(CorpseRecord corpse) {
        CorpseModelLifecycle.closeLease(corpse);
    }

    /** 收到客户端爆炸包时唤醒附近尸体并施加 TNT 物理冲击波。 */
    public void onWorldExplosion(double cx, double cy, double cz, float radius) {
        freezeController.onWorldExplosion(corpses.values(), cx, cy, cz, radius);
    }

    private void syncWorldInteractionTick(Minecraft minecraft, long now, boolean worldInteractionEnabled) {
        if (!worldInteractionEnabled || !sharedWorldSync.hasAnchor() || minecraft.level == null) {
            return;
        }
        int tierIndex = ConfigManager.getRagdollWorldInteractionTierIndex();
        RagdollWorldInteraction.TierSpec spec = RagdollWorldInteraction.specForTier(tierIndex);
        float minRelY = (float) (minecraft.level.getMinY() - sharedWorldSync.anchorY());
        sharedWorldSync.safeConfigure(true, tierIndex, minRelY);

        sharedWorldSync.beginCenterCollection();
        for (CorpseRecord corpse : corpses.values()) {
            if (corpse.ragdollReady && !corpse.permanentFrozen) {
                sharedWorldSync.appendCenter(corpse.centerX, corpse.centerY, corpse.centerZ);
            }
        }
        if (!sharedWorldSync.hasActiveCenters()) {
            sharedWorldSync.clearEntitiesIfNeeded();
            return;
        }

        sharedWorldSync.syncTerrainIfNeeded(minecraft.level, tierIndex, spec, now);
        sharedWorldSync.syncEntities(minecraft.level, corpseIdByEntity.keySet(), spec);

        if (!sharedWorldSync.hasAnyLiquidNearActiveCorpses(minecraft.level)) {
            for (CorpseRecord corpse : corpses.values()) {
                corpse.hasPrevWorldPartPos = false;
            }
            return;
        }

        RagdollWorldInteraction.FluidSampler sampler = RagdollWorldInteraction.levelFluidSampler(minecraft.level);
        for (CorpseRecord corpse : corpses.values()) {
            if (!corpse.ragdollReady || corpse.permanentFrozen) {
                continue;
            }
            long handle = corpse.handle();
            if (handle == 0L) {
                continue;
            }
            float[] impulses = sharedWorldSync.computeWaterImpulses(
                    handle, corpse.prevWorldPartPos, corpse.hasPrevWorldPartPos, spec, sampler);
            if (impulses == null) {
                continue;
            }
            corpse.hasPrevWorldPartPos = true;
            if (impulses.length >= 4) {
                freezeController.wakeForFluidImpulse(corpse, handle, now);
                sharedWorldSync.safeApplyImpulses(handle, impulses);
            }
        }
    }

    private void stepSharedWorldOnce(long frameId, float deltaSeconds) {
        if (!sharedWorldSync.hasAnchor()) {
            return;
        }
        boolean anyActive = false;
        for (CorpseRecord corpse : corpses.values()) {
            if (corpse.ragdollReady && !corpse.physicsFrozen) {
                anyActive = true;
                break;
            }
        }
        if (!anyActive) {
            return;
        }
        sharedWorldSync.stepOnce(frameId, deltaSeconds);
    }
}
