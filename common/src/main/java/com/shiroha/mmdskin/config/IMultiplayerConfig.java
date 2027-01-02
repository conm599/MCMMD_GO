/* 文件职责：定义多人联机骨骼/表情/布娃娃同步与 P2P 策略的全局配置读取入口。 */
package com.shiroha.mmdskin.config;

/**
 * 多人联机同步配置子接口。
 *
 * <p>隐私与版权红线：联机协议仅传输压缩骨骼姿态、表情权重与 16 段布娃娃位姿，永不上传任何 PMX/贴图文件。
 */
public interface IMultiplayerConfig {
    /** 已实测可用的国内公共 STUN 默认池（不含已失效的 stun.qq.com 与 Google/Cloudflare）。 */
    String DEFAULT_DOMESTIC_STUN_SERVERS =
            "stun.biliapi.net:3478,stun.douyucdn.cn:18000,stun.chat.bilibili.com:3478,stun.hitv.com:3478,stun.miwifi.com:3478";

    /** 联机同步总开关：必须双方都开启才互通自定义骨骼、实时动作与布娃娃。 */
    default boolean isMpSyncEnabled() {
        return false;
    }

    /** 优先尝试 P2P 直连（每次进范围仍先走中转保证零等待）；关闭即强制仅服务端中转，隐藏真实 IP。 */
    default boolean isMpP2pEnabled() {
        return true;
    }

    /** 是否同步自定义骨骼与实时动作姿态。 */
    default boolean isMpSyncCustomBones() {
        return true;
    }

    /** 是否同步死亡布娃娃 16 段姿态（默认关闭：关闭时死亡布娃娃纯本地计算与渲染，不走网络传输）。 */
    default boolean isMpSyncRagdoll() {
        return false;
    }

    /** 是否同步实时表情 Morph 权重。 */
    default boolean isMpSyncMorphs() {
        return true;
    }

    /** Mesh P2P 直连人数上限（5 ~ 50，默认 12）。 */
    default int getMpMaxP2pPeers() {
        return 12;
    }

    /** 离开加载范围后的 P2P 保活防抖冗余时长（秒，30 ~ 1200，默认 120）。 */
    default int getMpP2pGraceSeconds() {
        return 120;
    }

    /** 姿态发送频率上限（10 / 15 / 20 Hz，默认 15）。 */
    default int getMpSyncRateHz() {
        return 15;
    }

    /** 是否启用远端玩家渲染帧平滑插值补帧（默认开启；关闭后直接应用最新原始姿态帧）。 */
    default boolean isMpSmoothingEnabled() {
        return true;
    }

    /** 联机同步最大区块半径（2 ~ 32 区块，默认 12；实际会与服务端有效视距取最小值）。 */
    default int getMpSyncMaxChunks() {
        return 12;
    }

    /** 联机同步最大距离（格，自动由区块上限换算，兼容旧调用方）。 */
    default float getMpSyncMaxDistance() {
        return getMpSyncMaxChunks() * 16.0f;
    }

    /** 自定义 STUN 地址（逗号分隔；留空使用国内默认实测节点池）。 */
    default String getMpCustomStunServers() {
        return "";
    }
}
