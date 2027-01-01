// 负责把 Render Metrics 与只读显存样本绘制为客户端调试 HUD。
package com.shiroha.mmdskin.debug.client;

import com.shiroha.mmdskin.bridge.graphics.OpenGlMemoryProbe;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.metrics.RenderMetrics;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.player.sync.mp.MpSyncMetrics;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.List;

public final class PerformanceHud {
    private static final int BG_COLOR = 0xB0000000;
    private static final int TITLE_COLOR = 0xFF55FF55;
    private static final int LABEL_COLOR = 0xFFAAAAAA;
    private static final int VALUE_COLOR = 0xFFFFFFFF;
    private static final int LINE_HEIGHT = 11;
    private static final int PADDING = 5;
    private static final int INNER_PAD = 3;
    private static final long REFRESH_INTERVAL_MILLIS = 500L;

    private static final List<HudLine> cachedLines = new ArrayList<>();
    private static long lastRefreshTime;
    private static int cachedMaxWidth;
    private static boolean reportedFailure;

    private static final org.apache.logging.log4j.Logger LOGGER =
            org.apache.logging.log4j.LogManager.getLogger(PerformanceHud.class);

    private PerformanceHud() {
    }

    public static void render(GuiGraphicsExtractor graphics) {
        if (!ConfigManager.isDebugHudEnabled() || reportedFailure) {
            return;
        }
        try {
            renderInternal(graphics);
        } catch (Throwable exception) {
            // 调试面板绝对不能把整帧带崩（它只是给开发者看的）。
            cachedLines.clear();
            if (!reportedFailure) {
                reportedFailure = true;
                LOGGER.warn("性能调试 HUD 采集失败，已停用本帧绘制", exception);
            }
        }
    }

    private static void renderInternal(GuiGraphicsExtractor graphics) {
        Minecraft minecraft = Minecraft.getInstance();
        // 26.3 把 F1「隐藏界面」的状态从 Options.hideGui 挪到了 Hud.isHidden()
        if (minecraft.gui.hud.isHidden() || minecraft.getDebugOverlay().showDebugScreen()) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastRefreshTime >= REFRESH_INTERVAL_MILLIS) {
            rebuildLines(minecraft.font);
            lastRefreshTime = now;
        }
        if (cachedLines.isEmpty()) {
            return;
        }

        int height = cachedLines.size() * LINE_HEIGHT + INNER_PAD * 2;
        int width = cachedMaxWidth + INNER_PAD * 2;
        graphics.fill(PADDING, PADDING, PADDING + width, PADDING + height, BG_COLOR);
        int y = PADDING + INNER_PAD;
        for (HudLine line : cachedLines) {
            graphics.text(minecraft.font, line.text(), PADDING + INNER_PAD, y, line.color(), true);
            y += LINE_HEIGHT;
        }
    }

    private static void rebuildLines(Font font) {
        cachedLines.clear();
        addLine("MMD Render", TITLE_COLOR);

        Runtime runtime = Runtime.getRuntime();
        addLine("JVM  " + formatBytes(runtime.totalMemory() - runtime.freeMemory())
                + " / " + formatBytes(runtime.maxMemory()), VALUE_COLOR);

        OpenGlMemoryProbe.MemorySample gpuMemory = OpenGlMemoryProbe.sample();
        if (gpuMemory.totalBytes() > 0L) {
            addLine("GPU  " + formatBytes(gpuMemory.totalBytes() - gpuMemory.availableBytes())
                    + " / " + formatBytes(gpuMemory.totalBytes()), VALUE_COLOR);
        } else if (gpuMemory.availableBytes() > 0L) {
            addLine("GPU available " + formatBytes(gpuMemory.availableBytes()), VALUE_COLOR);
        } else {
            addLine("GPU memory N/A", LABEL_COLOR);
        }

        try {
            RenderMetrics.Snapshot metrics = MmdClientRenderRuntime.current().metrics().snapshot();
            addLine("Models " + metrics.loadedModels() + "  loading " + metrics.pendingModels(), VALUE_COLOR);
            int gpuDraws = metrics.gpuSkinningDraws();
            int cpuDraws = metrics.cpuSkinningDraws();
            boolean irisForcedCpu = com.shiroha.mmdskin.compat.iris.IrisCompatibility.isShaderPackActive()
                    && ConfigManager.isIrisShaderEntityCompatEnabled();
            String skinMode;
            int skinColor;
            if (gpuDraws > 0 && cpuDraws == 0) {
                skinMode = "GPU (" + gpuDraws + ")";
                skinColor = 0xFF55FF55;
            } else if (cpuDraws > 0 && gpuDraws == 0) {
                if (irisForcedCpu) {
                    skinMode = "CPU [Iris] (" + cpuDraws + ")";
                } else if (!ConfigManager.isGpuSkinningEnabled()) {
                    skinMode = "CPU [Config] (" + cpuDraws + ")";
                } else {
                    skinMode = "CPU [Fallback] (" + cpuDraws + ")";
                }
                skinColor = 0xFFFFB638;
            } else if (gpuDraws > 0 && cpuDraws > 0) {
                skinMode = "GPU:" + gpuDraws + " / CPU:" + cpuDraws;
                skinColor = 0xFFE5FF80;
            } else {
                skinMode = ConfigManager.isGpuSkinningEnabled()
                        ? (irisForcedCpu ? "CPU [Iris] (idle)" : "GPU (idle)")
                        : "CPU [Config] (idle)";
                skinColor = LABEL_COLOR;
            }
            addLine("Skinning " + skinMode, skinColor);
            if (metrics.irisRustDraws() > 0 || metrics.irisJavaDraws() > 0) {
                addLine("IrisQuads Rust:" + metrics.irisRustDraws() + "  Java:" + metrics.irisJavaDraws(),
                        metrics.irisRustDraws() > 0 ? 0xFF7AD7F0 : 0xFFFFB638);
            }
            addLine("Queue " + metrics.queuedDraws() + "  uploads " + metrics.uploadCount(), VALUE_COLOR);
            addLine("Vertex uploaded " + formatBytes(metrics.uploadedVertexBytes()), LABEL_COLOR);
            addLine("GPU tracked " + formatBytes(metrics.modelGpuBytes() + metrics.textureBytes())
                    + "  textures " + metrics.textureCount(), LABEL_COLOR);
        } catch (IllegalStateException ignored) {
            addLine("Runtime not installed", LABEL_COLOR);
        }

        appendMpSyncLines();

        cachedMaxWidth = cachedLines.stream().mapToInt(line -> font.width(line.text())).max().orElse(0);
    }

    private static void appendMpSyncLines() {
        MpSyncMetrics.Snapshot net = MpSyncMetrics.getInstance().snapshot();
        addLine("MMD Net", TITLE_COLOR);
        if (!ConfigManager.isMpSyncEnabled()) {
            addLine("Sync disabled", LABEL_COLOR);
            return;
        }
        String mode = net.p2pPreferred() ? "P2P-Pref" : "Relay-Only";
        String serverTag = net.serverSupported() ? "Srv:OK" : "Srv:NoMod";
        int modeColor = net.serverSupported() ? VALUE_COLOR : 0xFFFFB638;
        addLine("Mode " + mode + "  " + serverTag + "  R:" + net.effectiveChunks() + "/" + net.detectedServerChunks() + "c", modeColor);
        addLine("Peers " + net.totalPeers()
                + "  P2P:" + net.p2pDirectPeers() + "/" + net.maxP2pPeers()
                + "  Relay:" + net.relayPeers()
                + "  Probe:" + net.probingPeers()
                + "  Grace:" + net.gracePeers(),
                net.p2pDirectPeers() > 0 ? 0xFF55FF55 : (net.relayPeers() > 0 ? 0xFF7AD7F0 : LABEL_COLOR));
        addLine(String.format("BW   Tx:%s/s(%dp)  Rx:%s/s(%dp)",
                formatBytes(net.txBytesPerSec()), net.txPacketsPerSec(),
                formatBytes(net.rxBytesPerSec()), net.rxPacketsPerSec()),
                VALUE_COLOR);
        String rtt = net.avgRttMs() >= 0 ? (net.avgRttMs() + "ms") : "N/A";
        addLine(String.format("Codec %.2fms  Drop:%d  RTT:%s",
                net.lastCodecMs(), net.droppedPackets(), rtt),
                net.droppedPackets() > 0 ? 0xFFFFB638 : LABEL_COLOR);
    }

    private static void addLine(String text, int color) {
        cachedLines.add(new HudLine(text, color));
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format("%.1f KB", bytes / 1024.0D);
        if (bytes < 1024L * 1024L * 1024L) return String.format("%.1f MB", bytes / (1024.0D * 1024.0D));
        return String.format("%.2f GB", bytes / (1024.0D * 1024.0D * 1024.0D));
    }

    private record HudLine(String text, int color) {
    }
}
