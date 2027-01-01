/* 文件职责：采集联机同步性能、实时带宽、包率、连接数与 P2P/中转/防抖状态供调试 HUD 展示。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 联机同步实时指标采集器（供 {@code PerformanceHud} 每 500ms 读取一次快照）。
 */
public final class MpSyncMetrics {
    private static final MpSyncMetrics INSTANCE = new MpSyncMetrics();

    private final AtomicLong txBytesWindow = new AtomicLong();
    private final AtomicLong rxBytesWindow = new AtomicLong();
    private final AtomicInteger txPacketsWindow = new AtomicInteger();
    private final AtomicInteger rxPacketsWindow = new AtomicInteger();
    private final AtomicLong droppedPackets = new AtomicLong();
    private final AtomicLong lastCodecNanos = new AtomicLong();

    private volatile boolean serverSupported;
    private volatile boolean p2pPreferred = true;
    private volatile int totalPeers;
    private volatile int p2pDirectPeers;
    private volatile int relayPeers;
    private volatile int probingPeers;
    private volatile int gracePeers;
    private volatile int maxP2pPeers = 12;
    private volatile int avgRttMs = -1;
    private volatile int effectiveChunks = 12;
    private volatile int detectedServerChunks = 12;

    private volatile long lastRollMs = System.currentTimeMillis();
    private volatile long txBytesPerSec;
    private volatile long rxBytesPerSec;
    private volatile int txPacketsPerSec;
    private volatile int rxPacketsPerSec;

    public record Snapshot(
            boolean serverSupported,
            boolean p2pPreferred,
            int totalPeers,
            int p2pDirectPeers,
            int relayPeers,
            int probingPeers,
            int gracePeers,
            int maxP2pPeers,
            long txBytesPerSec,
            long rxBytesPerSec,
            int txPacketsPerSec,
            int rxPacketsPerSec,
            double lastCodecMs,
            long droppedPackets,
            int avgRttMs,
            int effectiveChunks,
            int detectedServerChunks) {
    }

    private MpSyncMetrics() {
    }

    public static MpSyncMetrics getInstance() {
        return INSTANCE;
    }

    public void recordSent(int bytes) {
        if (bytes > 0) {
            txBytesWindow.addAndGet(bytes);
            txPacketsWindow.incrementAndGet();
        }
    }

    public void recordReceived(int bytes) {
        if (bytes > 0) {
            rxBytesWindow.addAndGet(bytes);
            rxPacketsWindow.incrementAndGet();
        }
    }

    public void recordDropped() {
        droppedPackets.incrementAndGet();
    }

    public void recordCodecDurationNanos(long nanos) {
        if (nanos >= 0L) {
            lastCodecNanos.set(nanos);
        }
    }

    public void setServerSupported(boolean supported) {
        this.serverSupported = supported;
    }

    public void updatePeerCounts(boolean p2pPreferred, int total, int p2pDirect, int relay,
                                 int probing, int grace, int maxP2pPeers, int avgRttMs) {
        updatePeerCounts(p2pPreferred, total, p2pDirect, relay, probing, grace, maxP2pPeers, avgRttMs,
                effectiveChunks, detectedServerChunks);
    }

    public void updatePeerCounts(boolean p2pPreferred, int total, int p2pDirect, int relay,
                                 int probing, int grace, int maxP2pPeers, int avgRttMs,
                                 int effectiveChunks, int detectedServerChunks) {
        this.p2pPreferred = p2pPreferred;
        this.totalPeers = Math.max(0, total);
        this.p2pDirectPeers = Math.max(0, p2pDirect);
        this.relayPeers = Math.max(0, relay);
        this.probingPeers = Math.max(0, probing);
        this.gracePeers = Math.max(0, grace);
        this.maxP2pPeers = Math.clamp(maxP2pPeers, 5, 50);
        this.avgRttMs = avgRttMs;
        this.effectiveChunks = Math.clamp(effectiveChunks, 2, 32);
        this.detectedServerChunks = Math.max(2, detectedServerChunks);
    }

    public void reset() {
        txBytesWindow.set(0L);
        rxBytesWindow.set(0L);
        txPacketsWindow.set(0);
        rxPacketsWindow.set(0);
        droppedPackets.set(0L);
        lastCodecNanos.set(0L);
        txBytesPerSec = 0L;
        rxBytesPerSec = 0L;
        txPacketsPerSec = 0;
        rxPacketsPerSec = 0;
        serverSupported = false;
        totalPeers = 0;
        p2pDirectPeers = 0;
        relayPeers = 0;
        probingPeers = 0;
        gracePeers = 0;
        avgRttMs = -1;
        lastRollMs = System.currentTimeMillis();
    }

    public Snapshot snapshot() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastRollMs;
        // 与 1.5s 关键帧周期对齐，避免静止等待时带宽读数在 0 与峰值之间频繁闪烁
        if (elapsed >= 1_500L) {
            double scale = 1000.0 / elapsed;
            txBytesPerSec = Math.round(txBytesWindow.getAndSet(0L) * scale);
            rxBytesPerSec = Math.round(rxBytesWindow.getAndSet(0L) * scale);
            txPacketsPerSec = (int) Math.round(txPacketsWindow.getAndSet(0) * scale);
            rxPacketsPerSec = (int) Math.round(rxPacketsWindow.getAndSet(0) * scale);
            lastRollMs = now;
        }
        return new Snapshot(
                serverSupported,
                p2pPreferred,
                totalPeers,
                p2pDirectPeers,
                relayPeers,
                probingPeers,
                gracePeers,
                maxP2pPeers,
                txBytesPerSec,
                rxBytesPerSec,
                txPacketsPerSec,
                rxPacketsPerSec,
                lastCodecNanos.get() / 1_000_000.0,
                droppedPackets.get(),
                avgRttMs,
                effectiveChunks,
                detectedServerChunks);
    }
}
