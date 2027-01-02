/* 文件职责：并发探测独立服内置 STUN 与国内实测公共 STUN 池，缓存最快可用节点并支持失效轮换。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 国内 STUN 健康探测与自动轮询器（默认池已实测全通，剔除 Google / Cloudflare / 失效的 stun.qq.com）。
 */
public final class MpStunProber {
    private static final int STUN_MAGIC_COOKIE = 0x2112A442;
    private static final int STUN_BINDING_REQUEST = 0x0001;
    private static final int STUN_BINDING_RESPONSE = 0x0101;
    private static final int PROBE_TIMEOUT_MS = 800;
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final SecureRandom RNG = new SecureRandom();

    public record StunEndpoint(String host, int port, long rttMs, boolean fromGameServer) {
    }

    private static final ExecutorService PROBE_EXECUTOR = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "mmdskin-stun-probe");
        t.setDaemon(true);
        return t;
    });

    private volatile StunEndpoint cachedEndpoint;
    private volatile long cacheExpiresAtMs;
    private CompletableFuture<StunEndpoint> inflightProbe;

    public static List<StunEndpoint> parseServerList(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<StunEndpoint> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            int colon = trimmed.lastIndexOf(':');
            if (colon <= 0 || colon == trimmed.length() - 1) {
                list.add(new StunEndpoint(trimmed, 3478, Long.MAX_VALUE, false));
                continue;
            }
            String host = trimmed.substring(0, colon).trim();
            try {
                int port = Integer.parseInt(trimmed.substring(colon + 1).trim());
                if (!host.isEmpty() && port > 0 && port <= 65535) {
                    list.add(new StunEndpoint(host, port, Long.MAX_VALUE, false));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return list;
    }

    public StunEndpoint getCachedBest(long nowMs) {
        return nowMs < cacheExpiresAtMs ? cachedEndpoint : null;
    }

    public void invalidate() {
        cachedEndpoint = null;
        cacheExpiresAtMs = 0L;
    }

    /** 异步并发探活：优先尝试独立 MC 服自带 STUN，不可用时自动轮询自定义/国内默认池。 */
    public CompletableFuture<StunEndpoint> probeBestAsync(
            String gameServerHost, int gameServerStunPort, String customCsv, String defaultCsv) {
        long now = System.currentTimeMillis();
        StunEndpoint cached = getCachedBest(now);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        synchronized (this) {
            cached = getCachedBest(System.currentTimeMillis());
            if (cached != null) {
                return CompletableFuture.completedFuture(cached);
            }
            if (inflightProbe != null) {
                return inflightProbe;
            }
            CompletableFuture<StunEndpoint> future = CompletableFuture.supplyAsync(() -> {
                try {
                    // 优先级 1：如果独立 MC 服务端声明了自带 STUN 端口，最优先探测（零外部依赖）
                    if (gameServerHost != null && !gameServerHost.isBlank() && gameServerStunPort > 0) {
                        long rtt = probeOnce(gameServerHost, gameServerStunPort, PROBE_TIMEOUT_MS);
                        if (rtt >= 0L) {
                            StunEndpoint ep = new StunEndpoint(gameServerHost, gameServerStunPort, rtt, true);
                            cache(ep);
                            return ep;
                        }
                    }

                    // 优先级 2：自定义 STUN + 国内默认实测池并发探活；拿到首个可用响应后最多再等 180ms 择优即返回，避免被超时节点拖慢
                    List<StunEndpoint> candidates = new ArrayList<>();
                    candidates.addAll(parseServerList(customCsv));
                    candidates.addAll(parseServerList(defaultCsv));
                    if (candidates.isEmpty()) {
                        return null;
                    }
                    java.util.concurrent.CountDownLatch firstHit = new java.util.concurrent.CountDownLatch(1);
                    List<CompletableFuture<StunEndpoint>> futures = new ArrayList<>(candidates.size());
                    for (StunEndpoint c : candidates) {
                        futures.add(CompletableFuture.supplyAsync(() -> {
                            long rtt = probeOnce(c.host(), c.port(), PROBE_TIMEOUT_MS);
                            if (rtt >= 0L) {
                                firstHit.countDown();
                                return new StunEndpoint(c.host(), c.port(), rtt, false);
                            }
                            return null;
                        }, PROBE_EXECUTOR));
                    }
                    try {
                        if (firstHit.await(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                            Thread.sleep(180L);
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    StunEndpoint best = futures.stream()
                            .filter(CompletableFuture::isDone)
                            .map(f -> f.getNow(null))
                            .filter(e -> e != null)
                            .min(Comparator.comparingLong(StunEndpoint::rttMs))
                            .orElse(null);
                    if (best != null) {
                        cache(best);
                    }
                    return best;
                } finally {
                    synchronized (MpStunProber.this) {
                        inflightProbe = null;
                    }
                }
            }, PROBE_EXECUTOR);
            inflightProbe = future;
            return future;
        }
    }

    private void cache(StunEndpoint endpoint) {
        this.cachedEndpoint = endpoint;
        this.cacheExpiresAtMs = System.currentTimeMillis() + CACHE_TTL_MS;
    }

    /** 发送真实 RFC 5389 UDP Binding Request，成功返回 RTT（毫秒），失败返回 -1。 */
    public static long probeOnce(String host, int port, int timeoutMs) {
        byte[] txId = new byte[12];
        RNG.nextBytes(txId);
        ByteBuffer req = ByteBuffer.allocate(20);
        req.putShort((short) STUN_BINDING_REQUEST);
        req.putShort((short) 0);
        req.putInt(STUN_MAGIC_COOKIE);
        req.put(txId);

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(Math.max(100, timeoutMs));
            InetAddress addr = InetAddress.getByName(host);
            byte[] reqBytes = req.array();
            long t0 = System.nanoTime();
            socket.send(new DatagramPacket(reqBytes, reqBytes.length, addr, port));

            byte[] respBuf = new byte[512];
            DatagramPacket resp = new DatagramPacket(respBuf, respBuf.length);
            socket.receive(resp);
            long rttMs = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);

            if (resp.getLength() < 20) {
                return -1L;
            }
            ByteBuffer in = ByteBuffer.wrap(respBuf, 0, resp.getLength());
            int msgType = in.getShort() & 0xFFFF;
            in.getShort(); // length
            int magic = in.getInt();
            if (msgType != STUN_BINDING_RESPONSE || magic != STUN_MAGIC_COOKIE) {
                return -1L;
            }
            for (int i = 0; i < 12; i++) {
                if (in.get() != txId[i]) {
                    return -1L;
                }
            }
            return rttMs;
        } catch (Exception ignored) {
            return -1L;
        }
    }
}
