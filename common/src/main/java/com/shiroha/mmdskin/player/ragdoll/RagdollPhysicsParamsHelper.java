package com.shiroha.mmdskin.player.ragdoll;

import java.util.Random;

/**
 * 布娃娃启动物理参数的纯计算辅助类（无 Minecraft 运行时依赖，便于单元测试与复用）。
 */
final class RagdollPhysicsParamsHelper {
    private static final int MAX_EXACT_FLOAT_SEED = 0x0080_0000;
    static final float DEFAULT_RANDOM_PHYSICS_MIN = 0.20f;
    static final float DEFAULT_RANDOM_PHYSICS_MAX = 1.70f;
    static final float DEFAULT_FRICTION = 0.70f;
    static final float DEFAULT_RESTITUTION = 0.04f;
    static final float DEFAULT_LINEAR_DAMPING = 0.22f;
    static final float DEFAULT_ANGULAR_DAMPING = 0.55f;
    static final float DEFAULT_GRAVITY_MULTIPLIER = 1.00f;
    static final float MIN_FRICTION = 0.0f;
    static final float MAX_FRICTION = 2.0f;
    static final float MIN_RESTITUTION = 0.0f;
    static final float MAX_RESTITUTION = 1.0f;
    static final float MIN_DAMPING = 0.0f;
    static final float MAX_DAMPING = 0.99f;
    static final float MIN_GRAVITY_MULTIPLIER = 0.0f;
    static final float MAX_GRAVITY_MULTIPLIER = 3.0f;
    private static final float MIN_ALLOWED_RANDOM_VALUE = 0.0f;
    private static final float MAX_ALLOWED_RANDOM_VALUE = 5.0f;
    private static final float MIN_EFFECTIVE_JOINT_STRENGTH = 0.05f;

    private RagdollPhysicsParamsHelper() {
    }

    /** 生成 24-bit 精确浮点安全非零随机种子；关闭随机开关时返回 0。 */
    static float nextRandomSeed(boolean randomPoseEnabled, Random rng) {
        if (!randomPoseEnabled || rng == null) {
            return 0.0f;
        }
        return (float) (1 + rng.nextInt(MAX_EXACT_FLOAT_SEED - 1));
    }

    /** 将 {@code params[10]} 幂等重置为未乘倍率的基准重力（模型单位/s²）。 */
    static void resetBaseGravity(float[] params, float gravityMetersPerSec2, float fallbackUnitToMeter) {
        if (params == null || params.length <= 10) {
            return;
        }
        float unitToMeter = params.length > 14 && Float.isFinite(params[14]) && params[14] > 0.0f
                ? params[14]
                : fallbackUnitToMeter;
        if (Float.isFinite(unitToMeter) && unitToMeter > 0.0f) {
            params[10] = gravityMetersPerSec2 / unitToMeter;
        }
    }

    /**
     * 使用默认区间（0.20 ~ 1.70）随机化单次死亡的布娃娃物理参数。
     */
    static void applyRandomPhysicsParams(float[] params, Random rng) {
        applyRandomPhysicsParams(params, rng, DEFAULT_RANDOM_PHYSICS_MIN, DEFAULT_RANDOM_PHYSICS_MAX);
    }

    /**
     * 在玩家指定区间内随机化单次死亡的布娃娃物理参数（直接原地写入 {@code params[6..11]}）：
     * <ul>
     *   <li>[6] 摩擦：0.50 ~ 0.90（引擎默认 0.70）</li>
     *   <li>[7] 恢复/弹性：0.01 ~ 0.10（引擎默认 0.04）</li>
     *   <li>[8] 线性阻尼：0.12 ~ 0.34（引擎默认 0.22）</li>
     *   <li>[9] 角阻尼：0.38 ~ 0.72（引擎默认 0.55）</li>
     *   <li>[10] 重力 Y：基准值 × 0.90 ~ 1.12</li>
     *   <li>[11] 关节强度：在 {@code [minStrength, maxStrength]}（钳制到 [0.00, 5.00]，反序自动交换）内均匀抽取，
     *       实际下限保底 0.05 避免 0.0 被原生侧当成“未指定”回退到 1.40</li>
     * </ul>
     */
    static void applyRandomPhysicsParams(float[] params, Random rng, float minStrength, float maxStrength) {
        if (params == null || params.length < 12 || rng == null) {
            return;
        }
        params[6] = randomRange(rng, 0.50f, 0.90f);
        params[7] = randomRange(rng, 0.01f, 0.10f);
        params[8] = randomRange(rng, 0.12f, 0.34f);
        params[9] = randomRange(rng, 0.38f, 0.72f);
        if (Float.isFinite(params[10]) && params[10] != 0.0f) {
            params[10] *= randomRange(rng, 0.90f, 1.12f);
        }
        float safeMin = Float.isFinite(minStrength)
                ? Math.max(MIN_ALLOWED_RANDOM_VALUE, Math.min(MAX_ALLOWED_RANDOM_VALUE, minStrength))
                : DEFAULT_RANDOM_PHYSICS_MIN;
        float safeMax = Float.isFinite(maxStrength)
                ? Math.max(MIN_ALLOWED_RANDOM_VALUE, Math.min(MAX_ALLOWED_RANDOM_VALUE, maxStrength))
                : DEFAULT_RANDOM_PHYSICS_MAX;
        if (safeMin > safeMax) {
            float tmp = safeMin;
            safeMin = safeMax;
            safeMax = tmp;
        }
        float drawn = (safeMax - safeMin) <= 1e-6f ? safeMin : randomRange(rng, safeMin, safeMax);
        params[11] = Math.max(MIN_EFFECTIVE_JOINT_STRENGTH, drawn);
    }

    /**
     * 将玩家配置的 5 个布娃娃底层物理参数（摩擦/弹性/线性阻尼/角阻尼/重力倍率）
     * 安全钳制后直接写入 {@code params[6..10]}。
     */
    static void applyPhysicsBaseParams(
            float[] params,
            float friction,
            float restitution,
            float linearDamping,
            float angularDamping,
            float gravityMultiplier) {
        if (params == null || params.length < 11) {
            return;
        }
        params[6] = clampFinite(friction, MIN_FRICTION, MAX_FRICTION, DEFAULT_FRICTION);
        params[7] = clampFinite(restitution, MIN_RESTITUTION, MAX_RESTITUTION, DEFAULT_RESTITUTION);
        params[8] = clampFinite(linearDamping, MIN_DAMPING, MAX_DAMPING, DEFAULT_LINEAR_DAMPING);
        params[9] = clampFinite(angularDamping, MIN_DAMPING, MAX_DAMPING, DEFAULT_ANGULAR_DAMPING);
        if (Float.isFinite(params[10]) && params[10] != 0.0f) {
            float safeGravityMult = clampFinite(
                    gravityMultiplier, MIN_GRAVITY_MULTIPLIER, MAX_GRAVITY_MULTIPLIER, DEFAULT_GRAVITY_MULTIPLIER);
            params[10] *= safeGravityMult;
        }
    }

    /**
     * 在玩家指定关节强度区间与 5 个底层物理基准值的基础上，围绕基准值施加小幅自然随机扰动。
     * 当 5 个基准值保持默认值时，随机范围与默认行为完全一致。
     */
    static void applyRandomPhysicsParams(
            float[] params,
            Random rng,
            float minStrength,
            float maxStrength,
            float baseFriction,
            float baseRestitution,
            float baseLinearDamping,
            float baseAngularDamping,
            float baseGravityMultiplier) {
        if (params == null || params.length < 12 || rng == null) {
            return;
        }
        float safeFriction = clampFinite(baseFriction, MIN_FRICTION, MAX_FRICTION, DEFAULT_FRICTION);
        float safeRestitution = clampFinite(baseRestitution, MIN_RESTITUTION, MAX_RESTITUTION, DEFAULT_RESTITUTION);
        float safeLinear = clampFinite(baseLinearDamping, MIN_DAMPING, MAX_DAMPING, DEFAULT_LINEAR_DAMPING);
        float safeAngular = clampFinite(baseAngularDamping, MIN_DAMPING, MAX_DAMPING, DEFAULT_ANGULAR_DAMPING);
        float safeGravityMult = clampFinite(
                baseGravityMultiplier, MIN_GRAVITY_MULTIPLIER, MAX_GRAVITY_MULTIPLIER, DEFAULT_GRAVITY_MULTIPLIER);

        params[6] = clampFinite(safeFriction + randomRange(rng, -0.20f, 0.20f), MIN_FRICTION, MAX_FRICTION, DEFAULT_FRICTION);
        params[7] = clampFinite(safeRestitution + randomRange(rng, -0.03f, 0.06f), MIN_RESTITUTION, MAX_RESTITUTION, DEFAULT_RESTITUTION);
        params[8] = clampFinite(safeLinear + randomRange(rng, -0.10f, 0.12f), MIN_DAMPING, MAX_DAMPING, DEFAULT_LINEAR_DAMPING);
        params[9] = clampFinite(safeAngular + randomRange(rng, -0.17f, 0.17f), MIN_DAMPING, MAX_DAMPING, DEFAULT_ANGULAR_DAMPING);
        if (Float.isFinite(params[10]) && params[10] != 0.0f) {
            params[10] *= safeGravityMult * randomRange(rng, 0.90f, 1.12f);
        }
        float safeMin = Float.isFinite(minStrength)
                ? Math.max(MIN_ALLOWED_RANDOM_VALUE, Math.min(MAX_ALLOWED_RANDOM_VALUE, minStrength))
                : DEFAULT_RANDOM_PHYSICS_MIN;
        float safeMax = Float.isFinite(maxStrength)
                ? Math.max(MIN_ALLOWED_RANDOM_VALUE, Math.min(MAX_ALLOWED_RANDOM_VALUE, maxStrength))
                : DEFAULT_RANDOM_PHYSICS_MAX;
        if (safeMin > safeMax) {
            float tmp = safeMin;
            safeMin = safeMax;
            safeMax = tmp;
        }
        float drawn = (safeMax - safeMin) <= 1e-6f ? safeMin : randomRange(rng, safeMin, safeMax);
        params[11] = Math.max(MIN_EFFECTIVE_JOINT_STRENGTH, drawn);
    }

    private static float clampFinite(float value, float min, float max, float fallback) {
        if (!Float.isFinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 过滤 MC 原版受击死亡的固定轻击退/上跳脉冲：
     * - 普通水平速度/轻击退（≤9 m/s）只保留温和惯性，让尸体顺势原地倒下而非满场飞；
     * - 仅强击退/爆炸（>9 m/s）或高空下坠保留较明显初速度，并设安全上限。
     */
    static float[] sanitizeHandoffVelocity(double vx, double vy, double vz) {
        double safeVx = Double.isFinite(vx) ? vx : 0.0;
        double safeVy = Double.isFinite(vy) ? vy : 0.0;
        double safeVz = Double.isFinite(vz) ? vz : 0.0;

        double horiz = Math.hypot(safeVx, safeVz);
        double outVx = 0.0;
        double outVz = 0.0;
        if (horiz > 1e-4) {
            double targetHoriz;
            if (horiz <= 2.4) {
                targetHoriz = horiz * 0.25;
            } else if (horiz <= 9.0) {
                targetHoriz = 0.6 + (horiz - 2.4) * 0.30;
            } else {
                // 强击退/TNT 爆炸：保留大部分真实水平速度，让尸体能和视角一起被炸飞
                targetHoriz = Math.min(2.58 + (horiz - 9.0) * 0.80, 18.0);
            }
            double scale = targetHoriz / horiz;
            outVx = safeVx * scale;
            outVz = safeVz * scale;
        }

        double outVy;
        if (safeVy >= 0.0) {
            // 原版普通攻击死亡默认自带 ~0.4 格/tick（8 m/s）向上小跳，常规致死大幅压低避免浮空抛飞
            if (safeVy <= 8.5) {
                outVy = Math.max(0.0, (safeVy - 2.5) * 0.14);
            } else {
                // 强爆炸抛飞（>8.5 m/s）：放开向上速度保留与上限，避免视角飞高而尸体只弹起 1 格
                outVy = Math.min(0.84 + (safeVy - 8.5) * 0.85, 22.0);
            }
        } else {
            // 坠落死亡保留向下重力惯性
            outVy = Math.max(safeVy * 0.85, -14.0);
        }
        return new float[]{(float) outVx, (float) outVy, (float) outVz};
    }

    /**
     * 合并死亡瞬间速度快照（{@code snapshotParams[1..3]}）与等待模型就绪期间的位置差分 EMA 速度。
     *
     * <p>MC 客户端在实体死亡后会迅速清零水平位移，只剩竖直重力下落；
     * 若无条件用 EMA 覆盖快照，会把 TNT 爆炸/强击退的真实水平初速度抹成 ~0（只剩上下无左右）。
     * 因此水平分量取幅值更大者；垂直分量保留更大的向上爆炸冲量，或保留更快的向下坠落速度。
     */
    static float[] mergeHandoffVelocity(float snapshotVx, float snapshotVy, float snapshotVz,
                                        double emaVx, double emaVy, double emaVz) {
        float[] ema = sanitizeHandoffVelocity(emaVx, emaVy, emaVz);
        double snapHorizSq = (double) snapshotVx * snapshotVx + (double) snapshotVz * snapshotVz;
        double emaHorizSq = (double) ema[0] * ema[0] + (double) ema[2] * ema[2];

        float outVx = emaHorizSq >= snapHorizSq ? ema[0] : snapshotVx;
        float outVz = emaHorizSq >= snapHorizSq ? ema[2] : snapshotVz;

        float outVy;
        if (snapshotVy > 0.0f && ema[1] < snapshotVy) {
            outVy = snapshotVy;
        } else if (ema[1] < 0.0f && snapshotVy <= 0.0f) {
            outVy = Math.min(snapshotVy, ema[1]);
        } else {
            outVy = ema[1];
        }
        return new float[]{outVx, outVy, outVz};
    }

    private static float randomRange(Random rng, float min, float max) {
        return min + rng.nextFloat() * (max - min);
    }
}
