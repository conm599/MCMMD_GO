/* 文件职责：封装裁剪版 libjuice P2P ICE Agent 的 JNI 调用，提供旧原生库降级与紧凑事件解码。 */
package com.shiroha.mmdskin.bridge;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 裁剪版 {@code libjuice}（-DNO_SERVER, MPL-2.0）安全 Java 封装。
 */
public final class NativeMpP2pBridge {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final AtomicBoolean LINK_FAILED = new AtomicBoolean(false);
    private static final AtomicBoolean MULTI_STUN_LINK_FAILED = new AtomicBoolean(false);

    public static final int STATE_DISCONNECTED = 0;
    public static final int STATE_GATHERING = 1;
    public static final int STATE_CONNECTING = 2;
    public static final int STATE_CONNECTED = 3;
    public static final int STATE_COMPLETED = 4;
    public static final int STATE_FAILED = 5;

    public sealed interface P2pEvent {
        record StateChanged(int state) implements P2pEvent {}
        record Candidate(String sdp) implements P2pEvent {}
        record GatheringDone() implements P2pEvent {}
        record Data(byte[] bytes) implements P2pEvent {}
    }

    private NativeMpP2pBridge() {
    }

    public static boolean isAvailable() {
        return !LINK_FAILED.get();
    }

    public static long createAgent(String stunHost, int stunPort) {
        if (LINK_FAILED.get()) {
            return 0L;
        }
        try {
            return NativeBindings.P2pCreateAgent(stunHost, stunPort);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pCreateAgent", e);
            return 0L;
        }
    }

    /** 使用多个 STUN 服务器创建 P2P Agent；旧版原生库缺少新符号时自动平滑回退到单 STUN。 */
    public static long createAgentWithStuns(String[] stunHosts, int[] stunPorts) {
        if (LINK_FAILED.get()) {
            return 0L;
        }
        if (stunHosts == null || stunPorts == null) {
            return createAgent(null, 0);
        }
        int n = Math.min(Math.min(stunHosts.length, stunPorts.length), 4);
        List<String> validHosts = new ArrayList<>(n);
        List<Integer> validPorts = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String h = stunHosts[i];
            int p = stunPorts[i];
            if (h != null && !h.isBlank() && p > 0 && p <= 65535) {
                validHosts.add(h.trim());
                validPorts.add(p);
            }
        }
        if (validHosts.isEmpty()) {
            return createAgent(null, 0);
        }
        if (validHosts.size() == 1 || MULTI_STUN_LINK_FAILED.get()) {
            return createAgent(validHosts.get(0), validPorts.get(0));
        }
        String[] hostsArr = validHosts.toArray(new String[0]);
        int[] portsArr = new int[validPorts.size()];
        for (int i = 0; i < validPorts.size(); i++) {
            portsArr[i] = validPorts.get(i);
        }
        try {
            return NativeBindings.P2pCreateAgentWithStuns(hostsArr, portsArr);
        } catch (UnsatisfiedLinkError e) {
            if (MULTI_STUN_LINK_FAILED.compareAndSet(false, true)) {
                LOGGER.warn("[联机P2P] 当前原生库缺少 P2pCreateAgentWithStuns，自动回退单 STUN 模式", e);
            }
            return createAgent(hostsArr[0], portsArr[0]);
        }
    }

    public static void destroyAgent(long agentId) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.P2pDestroyAgent(agentId);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pDestroyAgent", e);
        }
    }

    public static String getLocalDescription(long agentId) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return null;
        }
        try {
            return NativeBindings.P2pGetLocalDescription(agentId);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pGetLocalDescription", e);
            return null;
        }
    }

    public static boolean gatherCandidates(long agentId) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return false;
        }
        try {
            return NativeBindings.P2pGatherCandidates(agentId);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pGatherCandidates", e);
            return false;
        }
    }

    public static boolean setRemoteDescription(long agentId, String sdp) {
        if (agentId <= 0L || sdp == null || LINK_FAILED.get()) {
            return false;
        }
        try {
            return NativeBindings.P2pSetRemoteDescription(agentId, sdp);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pSetRemoteDescription", e);
            return false;
        }
    }

    public static boolean addRemoteCandidate(long agentId, String candidate) {
        if (agentId <= 0L || candidate == null || LINK_FAILED.get()) {
            return false;
        }
        try {
            return NativeBindings.P2pAddRemoteCandidate(agentId, candidate);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pAddRemoteCandidate", e);
            return false;
        }
    }

    public static boolean setRemoteGatheringDone(long agentId) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return false;
        }
        try {
            return NativeBindings.P2pSetRemoteGatheringDone(agentId);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pSetRemoteGatheringDone", e);
            return false;
        }
    }

    public static boolean send(long agentId, byte[] data) {
        if (agentId <= 0L || data == null || data.length == 0 || LINK_FAILED.get()) {
            return false;
        }
        try {
            return NativeBindings.P2pSend(agentId, data);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pSend", e);
            return false;
        }
    }

    public static int getState(long agentId) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return STATE_DISCONNECTED;
        }
        try {
            return NativeBindings.P2pGetState(agentId);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pGetState", e);
            return STATE_FAILED;
        }
    }

    public static List<P2pEvent> drainEvents(long agentId, int maxEvents) {
        if (agentId <= 0L || LINK_FAILED.get()) {
            return List.of();
        }
        byte[] raw;
        try {
            raw = NativeBindings.P2pDrainEvents(agentId, maxEvents);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("P2pDrainEvents", e);
            return List.of();
        }
        if (raw == null || raw.length < 3) {
            return List.of();
        }
        List<P2pEvent> out = new ArrayList<>();
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        while (buf.remaining() >= 3) {
            int type = buf.get() & 0xFF;
            int len = buf.getShort() & 0xFFFF;
            if (buf.remaining() < len) {
                break;
            }
            byte[] payload = new byte[len];
            if (len > 0) {
                buf.get(payload);
            }
            switch (type) {
                case 1 -> {
                    if (len >= 1) out.add(new P2pEvent.StateChanged(payload[0] & 0xFF));
                }
                case 2 -> out.add(new P2pEvent.Candidate(new String(payload, StandardCharsets.UTF_8)));
                case 3 -> out.add(new P2pEvent.GatheringDone());
                case 4 -> out.add(new P2pEvent.Data(payload));
                default -> { }
            }
        }
        return out;
    }

    private static void markLinkFailed(String symbol, UnsatisfiedLinkError e) {
        if (LINK_FAILED.compareAndSet(false, true)) {
            LOGGER.warn("[联机P2P] 当前原生库缺少 {}，将保持服务端中转模式", symbol, e);
        }
    }
}
