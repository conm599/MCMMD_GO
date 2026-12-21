package com.shiroha.mmdskin.player.ragdoll;

/**
 * 尸体保留策略与距离闸门的纯判定逻辑（无 Minecraft 运行时依赖，便于单元测试）。
 */
final class RagdollEvictionPolicy {
    enum Reason {
        KEEP,
        EXPIRED,
        OUT_OF_RANGE
    }

    private RagdollEvictionPolicy() {
    }

    static Reason evaluateEviction(
            String keepMode,
            long deathTimeMs,
            long nowMs,
            long keepSeconds,
            boolean hasPlayer,
            double corpseX,
            double corpseY,
            double corpseZ,
            double playerX,
            double playerY,
            double playerZ,
            double keepRadius) {
        if ("SECONDS".equals(keepMode)) {
            return nowMs - deathTimeMs > keepSeconds * 1000L ? Reason.EXPIRED : Reason.KEEP;
        }
        if ("FOREVER".equals(keepMode)) {
            return Reason.KEEP;
        }
        // NEARBY（默认）
        if (!hasPlayer || !Double.isFinite(keepRadius)) {
            return Reason.KEEP;
        }
        double dx = corpseX - playerX;
        double dy = corpseY - playerY;
        double dz = corpseZ - playerZ;
        return dx * dx + dy * dy + dz * dz > keepRadius * keepRadius
                ? Reason.OUT_OF_RANGE
                : Reason.KEEP;
    }

    static boolean exceedsDistance(
            float maxDistance,
            boolean hasPlayer,
            double corpseX,
            double corpseY,
            double corpseZ,
            double playerX,
            double playerY,
            double playerZ) {
        if (!Float.isFinite(maxDistance) || maxDistance <= 0.0f || !hasPlayer) {
            return false;
        }
        double dx = corpseX - playerX;
        double dy = corpseY - playerY;
        double dz = corpseZ - playerZ;
        return dx * dx + dy * dy + dz * dz > (double) maxDistance * maxDistance;
    }
}
