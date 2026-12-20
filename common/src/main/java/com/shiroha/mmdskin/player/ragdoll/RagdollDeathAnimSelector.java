package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.animation.AnimationAssetCatalog;
import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/**
 * 负责从 {@code 3d-skin/Ragdoll/}、旧 {@code die.vmd} 与用户自定义目录中随机抽取死亡前置动作。
 *
 * <p>本类为纯逻辑小模块，不持有 native 句柄或 MC 实体引用，避免继续膨胀 {@link RagdollManager}。
 * 新死亡前置动作（{@code 04}–{@code 11}）均不写入头发/裙摆/耳饰物理骨骼，播放期间无需撤销物理效果。
 */
public final class RagdollDeathAnimSelector {
    public static final float LEGACY_DIE_SKIP_FRAMES = 3.0F;
    public static final float NEW_DEATH_SKIP_FRAMES = 0.0F;
    public static final float NEW_DEATH_HANDOFF_FRAME = 22.0F;

    private final Random random;

    public RagdollDeathAnimSelector() {
        this(new Random());
    }

    public RagdollDeathAnimSelector(Random random) {
        this.random = random == null ? new Random() : random;
    }

    public Optional<DeathAnimChoice> select(AnimationSelectionConfig config, AnimationAssetCatalog catalog) {
        if (config == null || catalog == null) {
            return Optional.empty();
        }
        if (config.mode() == AnimationPackMode.BUILTIN_OLD) {
            File legacyDie = catalog.resolveToken(AnimationAssetCatalog.PREFIX_OLD + "die.vmd");
            if (legacyDie == null) {
                return Optional.empty();
            }
            return Optional.of(new DeathAnimChoice(
                    legacyDie,
                    AnimationAssetCatalog.PREFIX_OLD + "die.vmd",
                    LEGACY_DIE_SKIP_FRAMES,
                    0.0F,
                    false));
        }

        List<String> poolTokens = config.ragdollDeathPool();
        if (poolTokens == null || poolTokens.isEmpty()) {
            return Optional.empty();
        }
        List<DeathAnimChoice> available = new ArrayList<>(poolTokens.size());
        for (String token : poolTokens) {
            File resolved = catalog.resolveToken(token);
            if (resolved == null || !resolved.isFile()) {
                continue;
            }
            boolean legacy = token.equals(AnimationAssetCatalog.PREFIX_OLD + "die.vmd");
            float skip = legacy ? LEGACY_DIE_SKIP_FRAMES : NEW_DEATH_SKIP_FRAMES;
            float handoff = legacy ? 0.0F : NEW_DEATH_HANDOFF_FRAME;
            available.add(new DeathAnimChoice(resolved, token, skip, handoff, !legacy));
        }
        if (available.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(available.get(random.nextInt(available.size())));
    }

    /**
     * 选中的死亡前置动作及播放元数据。
     *
     * @param file               实际存在的安全文件
     * @param token              来源标识（如 {@code ragdoll:death_01_supine_spread.vmd}）
     * @param skipFrames         起始跳过帧数（旧 die.vmd 跳过绑定帧，新前置动作从 0 帧开始）
     * @param handoffFrame       静止定格交接参考帧（新前置动作第 22 帧起完全定格）
     * @param directionalPreAnim 是否为新定向前置动画（物理全程保持开启）
     */
    public record DeathAnimChoice(
            File file,
            String token,
            float skipFrames,
            float handoffFrame,
            boolean directionalPreAnim) {
    }
}
