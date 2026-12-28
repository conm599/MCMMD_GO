/* 文件职责：管理布娃娃尸体模型的加载距离闸门、租约获取/回收、死亡前置动画对齐与帧间隙销毁队列。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.client.model.ModelLease;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.player.runtime.EntityAnimState;
import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayDeque;

final class CorpseModelLifecycle {
    private static final Logger LOGGER = LogManager.getLogger();

    private final ArrayDeque<String> pendingModelDisposals = new ArrayDeque<>();

    void enqueueDisposal(String ownerId) {
        pendingModelDisposals.add(ownerId);
    }

    /**
     * 尸体加载距离闸门。
     *
     * <p>{@code modelLoadMaxDistance} &lt;= 0 表示不限制（闸门关闭，等价于旧行为）。
     * 距离按玩家位置算（相机就在玩家眼睛上，与实体路径的口径一致）。
     */
    static boolean exceedsModelLoadDistance(CorpseRecord corpse) {
        Minecraft minecraft = Minecraft.getInstance();
        boolean hasPlayer = minecraft != null && minecraft.player != null;
        return RagdollEvictionPolicy.exceedsDistance(
                ConfigManager.getModelLoadMaxDistance(),
                hasPlayer,
                corpse.centerX, corpse.centerY, corpse.centerZ,
                hasPlayer ? minecraft.player.getX() : 0.0,
                hasPlayer ? minecraft.player.getY() : 0.0,
                hasPlayer ? minecraft.player.getZ() : 0.0);
    }

    /** 获取尸体模型；实例被外部销毁时干净复位，等新实例加载后完整重来。 */
    void touchCache(CorpseRecord corpse) {
        try {
            MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
            if (runtime == null) {
                return;
            }
            if (corpse.lease != null) {
                MmdModelInstance held = corpse.model;
                if (held == null || held.handle() == 0L) {
                    // 外部销毁恢复：设置保存(reloadAll)/模型池清理会销毁所有实例，
                    // 尸体手里可能还攥着已销毁的旧实例——干净复位，等新实例加载后完整重来。
                    LOGGER.info("[Ragdoll] 尸体模型实例被外部销毁，等待重载: id={}", corpse.id);
                    boolean wasRagdollReady = corpse.ragdollReady;
                    closeLease(corpse);
                    corpse.resetAfterExternalModelDisposal(wasRagdollReady);
                }
                return;
            }
            // 加载前距离闸门：离玩家太远的尸体不加载模型。
            // 尸体比实体更贵（一具尸体 = 1 个 native 模型 + 1 个 Bullet 世界），
            // 而渲染剔除本来就在 64 格之外，太远的尸体加载了也看不见，纯浪费。
            // 这里只挡"加载"，尸体记录本身保留，玩家走近时再加载。
            if (exceedsModelLoadDistance(corpse)) {
                return;
            }
            ModelLease acquired = runtime.acquire(corpse.corpseKey).orElse(null);
            if (acquired == null) {
                // 模型还在异步加载
                return;
            }
            MmdModelInstance acquiredInstance = acquired.instance();
            if (acquiredInstance.handle() == 0L) {
                // 仓库里残留了已销毁的实例，等仓库重建后再取
                acquired.close();
                return;
            }
            corpse.lease = acquired;
            corpse.model = acquiredInstance;
            corpse.renderReady = true;
            corpse.readyMs = System.currentTimeMillis();
            startCorpseDeathAnim(corpse);
            LOGGER.info("[Ragdoll] 尸体模型就绪: id={} ({} ms)",
                    corpse.id, corpse.readyMs - corpse.deathTimeMs);
        } catch (Exception e) {
            LOGGER.warn("[Ragdoll] 尸体模型获取失败: id={}", corpse.id, e);
        }
    }

    /** 播放死亡前置动画并按已流逝时间对齐进度（30fps）；播放期间不关闭 MMD 衣服/头发物理。 */
    private static void startCorpseDeathAnim(CorpseRecord corpse) {
        if (corpse.deathAnimStarted || corpse.model == null) {
            return;
        }
        corpse.deathAnimStarted = true;
        MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime == null) {
            return;
        }
        long dieAnim;
        float skipFrames;
        if (ConfigManager.isRagdollRandomPoseEnabled()) {
            var choiceOpt = new RagdollDeathAnimSelector().select(
                    com.shiroha.mmdskin.config.anim.AnimationSelectionConfig.current(),
                    runtime.animations().catalog());
            if (choiceOpt.isPresent()) {
                var choice = choiceOpt.get();
                dieAnim = runtime.animations().animationForFile(corpse.model, choice.file());
                skipFrames = choice.skipFrames();
            } else {
                dieAnim = runtime.animations().animationFor(corpse.model, EntityAnimState.State.Die.propertyName);
                skipFrames = RagdollManager.DEATH_ANIM_SKIP_FRAMES;
            }
        } else {
            // 关闭随机姿势时保持原有全局物理起手：固定走旧版 die.vmd
            dieAnim = runtime.animations().animationFor(corpse.model, EntityAnimState.State.Die.propertyName);
            skipFrames = RagdollManager.DEATH_ANIM_SKIP_FRAMES;
        }
        if (dieAnim == 0L) {
            return;
        }
        corpse.model.changeAnimation(dieAnim, 0);
        corpse.model.setLayerLoop(0, false);
        float elapsedSeconds = (System.currentTimeMillis() - corpse.deathTimeMs) / 1000.0f;
        corpse.model.seekLayer(0, elapsedSeconds * 30.0f + skipFrames);
    }

    /** 在帧间隙执行待销毁队列（tick 开头调用；绝不在渲染过程中调）。 */
    void drainPendingModelDisposals() {
        if (pendingModelDisposals.isEmpty()) {
            return;
        }
        MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        while (!pendingModelDisposals.isEmpty()) {
            String ownerId = pendingModelDisposals.poll();
            try {
                if (runtime != null) {
                    runtime.models().invalidateOwner(ownerId);
                }
            } catch (Exception e) {
                LOGGER.warn("[Ragdoll] 尸体模型销毁异常: {}", ownerId, e);
            }
        }
    }

    static void closeLease(CorpseRecord corpse) {
        ModelLease lease = corpse.lease;
        corpse.lease = null;
        if (lease == null) {
            return;
        }
        try {
            lease.close();
        } catch (Exception e) {
            LOGGER.debug("[Ragdoll] 尸体模型租约释放异常: id={}", corpse.id, e);
        }
    }
}
