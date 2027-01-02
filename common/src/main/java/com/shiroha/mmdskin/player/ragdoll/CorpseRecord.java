/* 文件职责：持有单具死亡布娃娃尸体的运行状态、模型租约、冻结标记与跟踪复位辅助方法。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.client.model.ModelKey;
import com.shiroha.mmdskin.client.model.ModelLease;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.LivingEntity;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 单具死亡布娃娃尸体的状态记录。 */
final class CorpseRecord {
    final long id;
    final UUID subjectId;
    /** 尸体专用渲染标识（避免与实体自身的快照撞 id）。 */
    final UUID renderId;
    /** 精确绑定到死亡时的实体对象；复活后是新的实体对象，即使 UUID 相同也不互相抑制。 */
    final LivingEntity sourceEntity;
    /** 尸体专用缓存键（与活人模型分离，每次死亡独立）。 */
    final ModelKey corpseKey;
    final long deathTimeMs;
    /** 布娃娃启动参数快照（[0] 随地面复检/位置跟踪动态刷新）。 */
    final float[] pendingParams;
    /**
     * 一个模型单位对应多少米（含用户模型缩放）。
     * 地面高度随位置/地面复检动态刷新时必须用同一个值换算，否则缩放不为 1 时地面高度会漂。
     */
    final float unitToMeter;
    /** 尸体世界坐标（死亡动画窗口内跟踪实体，布娃娃启用后冻结为模型原点）。 */
    double x;
    double y;
    double z;
    /** 尸体身体中心世界坐标（布娃娃启用后随骨盆/躯干实时更新，代替静态死亡坐标）。 */
    double centerX;
    double centerY;
    double centerZ;
    float yawDegrees;
    /** 当前地面世界高度（射线检测）。 */
    double groundWorldY;
    long lastGroundCheckMs;
    long lastCacheTouchMs;
    boolean renderReady;
    boolean ragdollReady;
    boolean hasRagdolledBefore;
    boolean deathAnimStarted;
    // ===== 死亡实体跟踪（登记即开始，直到启物理交接） =====
    /** 上一 tick 的实体位置（计算交接速度用）。 */
    double lastTickX;
    double lastTickY;
    double lastTickZ;
    boolean hasLastTickPos;
    /** 实体速度 EMA（格/tick）——位置差分比 getDeltaMovement 更能代表"玩家当前真实运动"。 */
    double emaVelX;
    double emaVelY;
    double emaVelZ;
    int velocitySamples;
    /** 尸体模型就绪（首次渲染前）的时刻；用于等动画真正应用到骨骼。 */
    long readyMs;
    /** 尸体模型实际渲染过的帧数（动画真正作用到骨骼的次数）。 */
    int renderedFrames;
    /** 上一次推进骨骼/物理的 frameId（防止 CameraMixin 与 contribute 同帧重复计数/记预算）。 */
    long lastAdvancedFrameId = Long.MIN_VALUE;
    /** 启物理成功的时刻（物理保持时长计时起点）。 */
    long ragdollReadyMs;
    /** 物理已冻结（静置提前休眠或保持期到点）：姿势保持、跳过布娃娃步进与 MMD 物理。 */
    boolean physicsFrozen;
    /** 因倒地静置提前自动休眠（地面塌陷时可自动解冻续落）。 */
    boolean autoFrozen;
    /** 达到 ragdollPhysicsKeepSeconds 后的永久冻结。 */
    boolean permanentFrozen;
    long lastSettleCheckMs;
    /** 缓存的打包光照（tick 里刷新，避免每帧重复查光照引擎）。 */
    int packedLight = LightCoordsUtil.FULL_BRIGHT;
    /** 共享世界模式下记录上一 tick 部位坐标，供水流推力与浮力阻尼计算。 */
    final float[] prevWorldPartPos = new float[48];
    boolean hasPrevWorldPartPos;
    /** 联机同步状态：本机布娃娃序号/节流/冻结已发标记；远端权威接管标记。 */
    int mpSyncSeq;
    long mpLastPoseSentMs;
    boolean mpSentFrozen;
    boolean mpPublishedStart;
    boolean mpRemoteAuthoritative;
    int mpLastRemoteSeq = -1;
    int mpAppliedStartId = -1;
    boolean mpPendingPoseFlush;
    com.shiroha.mmdskin.player.sync.mp.MpSyncCodec.RagdollStart mpRemoteStart;
    /** 尸体模型实例（异步加载完成后填充）。 */
    MmdModelInstance model;
    /** 尸体模型租约（常驻持有，防止被模型池回收）。 */
    ModelLease lease;

    CorpseRecord(long id, UUID subjectId, LivingEntity sourceEntity, ModelKey corpseKey,
                 long deathTimeMs, float[] pendingParams, float unitToMeter,
                 double x, double y, double z, float yawDegrees, double groundWorldY) {
        this.id = id;
        this.subjectId = subjectId;
        this.renderId = UUID.nameUUIDFromBytes(
                ("mmdskin:corpse:" + id).getBytes(StandardCharsets.UTF_8));
        this.sourceEntity = sourceEntity;
        this.corpseKey = corpseKey;
        this.deathTimeMs = deathTimeMs;
        this.pendingParams = pendingParams;
        this.unitToMeter = unitToMeter;
        this.x = x;
        this.y = y;
        this.z = z;
        this.centerX = x;
        this.centerY = y;
        this.centerZ = z;
        this.yawDegrees = yawDegrees;
        this.groundWorldY = groundWorldY;
        this.lastGroundCheckMs = deathTimeMs;
        this.lastCacheTouchMs = 0L;
    }

    long handle() {
        MmdModelInstance instance = this.model;
        return instance == null ? 0L : instance.handle();
    }

    /**
     * 登记即跟踪死亡实体（击退/下落还在飞）：尸体模型出现的位置、启物理的交接速度都来自这里；
     * 一旦进入过布娃娃，后续重载绝不能再把坐标强行拽回原实体当前坐标。
     */
    void trackSourceEntity(LivingEntity tracked) {
        this.x = tracked.getX();
        this.y = tracked.getY();
        this.z = tracked.getZ();
        this.centerX = this.x;
        this.centerY = this.y;
        this.centerZ = this.z;
        this.yawDegrees = tracked.yBodyRot;
        this.pendingParams[0] = (float) ((this.groundWorldY - this.y) / this.unitToMeter);

        if (this.hasLastTickPos) {
            double dvx = this.x - this.lastTickX;
            double dvy = this.y - this.lastTickY;
            double dvz = this.z - this.lastTickZ;
            this.emaVelX = this.emaVelX * 0.5 + dvx * 0.5;
            this.emaVelY = this.emaVelY * 0.5 + dvy * 0.5;
            this.emaVelZ = this.emaVelZ * 0.5 + dvz * 0.5;
            this.velocitySamples++;
        }
        this.lastTickX = this.x;
        this.lastTickY = this.y;
        this.lastTickZ = this.z;
        this.hasLastTickPos = true;
    }

    /**
     * 外部销毁恢复：设置保存(reloadAll)/模型池清理会销毁所有实例，
     * 尸体手里可能还攥着已销毁的旧实例——干净复位，等新实例加载后完整重来。
     */
    void resetAfterExternalModelDisposal(boolean wasRagdollReady) {
        this.model = null;
        this.renderReady = false;
        this.ragdollReady = false;
        this.deathAnimStarted = false;
        this.renderedFrames = 0;
        this.readyMs = 0L;
        this.ragdollReadyMs = 0L;
        this.lastSettleCheckMs = 0L;
        this.lastAdvancedFrameId = Long.MIN_VALUE;
        this.physicsFrozen = false;
        this.autoFrozen = false;
        this.permanentFrozen = false;
        this.hasPrevWorldPartPos = false;
        this.mpPendingPoseFlush = false;
        this.mpAppliedStartId = -1;
        this.mpRemoteStart = null;
        if (wasRagdollReady) {
            double driftX = this.centerX - this.x;
            double driftZ = this.centerZ - this.z;
            if (Double.isFinite(driftX) && Double.isFinite(driftZ)
                    && (driftX * driftX + driftZ * driftZ) > 1.25D * 1.25D) {
                this.x = this.centerX;
                this.z = this.centerZ;
            }
            if (Double.isFinite(this.groundWorldY)) {
                this.y = this.groundWorldY;
            }
            this.centerX = this.x;
            this.centerY = this.y;
            this.centerZ = this.z;
            this.pendingParams[0] = 0.0F;
            this.pendingParams[1] = 0.0F;
            this.pendingParams[2] = 0.0F;
            this.pendingParams[3] = 0.0F;
            this.velocitySamples = 0;
        }
    }

    /**
     * 尸体是否还需要每帧推进模型。
     *
     * <p>冻结（{@code physicsFrozen}）后姿势已经定型，引擎侧也不再步进布娃娃，
     * 继续推进动画只是白烧 CPU（动画求值 + 骨骼矩阵 + 蒙皮）。
     *
     * <p>停止的前提是"布娃娃已就绪 || 已冻结"：布娃娃还没就绪时绝不能停推，
     * 否则远离视线的尸体骨骼永远停在 T-pose，2 秒兜底启物理就会按 T-pose 摊开
     *（26.3 移植期踩过的坑）。
     */
    boolean shouldAdvance() {
        if (mpPendingPoseFlush) {
            // 远端权威冻结帧刚下发：必须再推进 1 帧把最终姿态写进骨骼和网格，再停止推进
            return true;
        }
        if (!ragdollReady && !physicsFrozen) {
            // 布娃娃还没就绪：必须继续推进，骨骼要从绑定姿势（T-pose）走出来。
            return true;
        }
        // 已就绪：只有冻结之后才停（冻结 = 姿势定型）。
        return !physicsFrozen;
    }
}
