/* 文件职责：客户端多人联机远端骨骼姿态的渲染帧平滑插值纯数学工具（零每帧堆分配）。 */
package com.shiroha.mmdskin.player.sync.mp;

/**
 * 渲染帧最短路径四元数 nlerp 与根骨平移 lerp 平滑插值辅助类。
 */
final class MpPoseSmoother {
    // 渲染帧指数平滑响应系数（18/s → ~90% 收敛耗时 ~125ms，60/120/144 FPS 下消除 15Hz 阶梯卡顿）
    private static final float SMOOTH_RESPONSE_PER_SEC = 18.0f;
    // 单帧大角度跳变阈值（|dot| < 0.20 即 > ~157°）直接瞬切，防止瞬移/切模型拉扯穿模
    private static final float SNAP_QUAT_ABS_DOT = 0.20f;

    private MpPoseSmoother() {
    }

    static float computeAlpha(float deltaSeconds) {
        float clampedDt = Float.isFinite(deltaSeconds) ? Math.clamp(deltaSeconds, 0.0f, 0.1f) : 0.0f;
        return clampedDt <= 0.0f ? 1.0f : (float) (1.0 - Math.exp(-SMOOTH_RESPONSE_PER_SEC * clampedDt));
    }

    static void smoothPose8InPlace(float[] current, float[] target, float alpha) {
        if (alpha >= 0.999f) {
            System.arraycopy(target, 0, current, 0, 8);
            return;
        }
        // 根骨平移线性插值
        if (target[3] > 0.5f && current[3] > 0.5f) {
            current[0] += (target[0] - current[0]) * alpha;
            current[1] += (target[1] - current[1]) * alpha;
            current[2] += (target[2] - current[2]) * alpha;
        } else {
            current[0] = target[0];
            current[1] = target[1];
            current[2] = target[2];
        }
        current[3] = target[3];

        // 最短路径四元数 nlerp（点积为负时翻转符号避免绕远路旋转）
        float qx = target[4], qy = target[5], qz = target[6], qw = target[7];
        float dot = current[4] * qx + current[5] * qy + current[6] * qz + current[7] * qw;
        if (Math.abs(dot) < SNAP_QUAT_ABS_DOT) {
            current[4] = qx;
            current[5] = qy;
            current[6] = qz;
            current[7] = qw;
            return;
        }
        if (dot < 0.0f) {
            qx = -qx;
            qy = -qy;
            qz = -qz;
            qw = -qw;
        }
        float rx = current[4] + (qx - current[4]) * alpha;
        float ry = current[5] + (qy - current[5]) * alpha;
        float rz = current[6] + (qz - current[6]) * alpha;
        float rw = current[7] + (qw - current[7]) * alpha;
        float lenSq = rx * rx + ry * ry + rz * rz + rw * rw;
        if (lenSq > 1e-8f && Float.isFinite(lenSq)) {
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            current[4] = rx * invLen;
            current[5] = ry * invLen;
            current[6] = rz * invLen;
            current[7] = rw * invLen;
        } else {
            current[4] = qx;
            current[5] = qy;
            current[6] = qz;
            current[7] = qw;
        }
    }
}
