/* 文件职责：验证尸体冻结时同步关闭 MMD 软体物理，解冻或唤醒后恢复。 */
package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollFreezePhysicsTest {
    @Test
    void frozenCorpseDisablesSoftPhysicsEvenWithinBudget() {
        assertTrue(RagdollManager.shouldEnableCorpseSoftPhysics(false, true, true));
        assertFalse(RagdollManager.shouldEnableCorpseSoftPhysics(true, true, true));
        assertFalse(RagdollManager.shouldEnableCorpseSoftPhysics(false, false, true));
        assertFalse(RagdollManager.shouldEnableCorpseSoftPhysics(false, true, false));
        // 解冻后恢复
        assertTrue(RagdollManager.shouldEnableCorpseSoftPhysics(false, true, true));
    }
}
