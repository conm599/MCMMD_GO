// 负责记录载有 MMD 乘客的船渲染状态，避免原版隐形 water_patch 深度遮罩（y=0.5625）横切坐姿角色身体。
package com.shiroha.mmdskin.client.draw;

import com.shiroha.mmdskin.client.entity.EntityModelSelection;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

public final class BoatWaterPatchSuppressor {
    private static final Set<BoatRenderState> SUPPRESSED_STATES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private BoatWaterPatchSuppressor() {
    }

    public static void update(AbstractBoat boat, BoatRenderState state) {
        if (boat == null || state == null) {
            return;
        }
        if (hasMmdPassenger(boat)) {
            SUPPRESSED_STATES.add(state);
        } else {
            SUPPRESSED_STATES.remove(state);
        }
    }

    public static boolean shouldSuppress(BoatRenderState state) {
        return state != null && SUPPRESSED_STATES.contains(state);
    }

    private static boolean hasMmdPassenger(AbstractBoat boat) {
        for (Entity passenger : boat.getPassengers()) {
            if (passenger instanceof LivingEntity living
                    && EntityModelSelection.resolveModelName(living) != null) {
                return true;
            }
        }
        return false;
    }
}
