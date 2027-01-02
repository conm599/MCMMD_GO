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

    private volatile List<StunEndpoint> cachedEndpoints = List.of();
    private volatile long cacheExpiresAtMs;
    private final java.util.concurrent.atomic.AtomicLong cacheGeneration = new java.util.concurrent.atomic.AtomicLong();
    private CompletableFuture<List<StunEndpoint>> inflightProbe;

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
        List<StunEndpoint> top = getCachedTop(nowMs, 1);
        return top.isEmpty() ? null : top.get(0);
    }

    public List<StunEndpoint> getCachedTop(long nowMs, int maxCount) {
        if (nowMs >= cacheExpiresAtMs || maxCount <= 0) {
            return List.of();
        }
        List<StunEndpoint> current = cachedEndpoints;
        if (current.isEmpty()) {
            return List.of();
        }
        return current.size() <= maxCount ? current : List.copyOf(current.subList(0, maxCount));
    }

    public void invalidate() {
        synchronized (this) {
            cacheGeneration.incrementAndGet();
            cachedEndpoints = List.of();
            cacheExpiresAtMs = 0L;
            inflightProbe = null;
        }
    }

    /** 异步并发探活：优先尝试独立 MC 服自带 STUN，不可用时自动轮询自定义/国内默认池。 */
    public CompletableFuture<StunEndpoint> probeBestAsync(
            String gameServerHost, int gameServerStunPort, String customCsv, String defaultCsv) {
        return probeTopAsync(gameServerHost, gameServerStunPort, customCsv, defaultCsv, 2)
                .thenApply(list -> list.isEmpty() ? null : list.get(0));
    }

    /**
     * 异步并发探活并返回最多 {@code maxCount} 个最快且优先不同主机的 STUN 节点，
     * 供原生引擎单 socket 多 STUN 精确区分 Cone / Symmetric NAT。
     */
    public CompletableFuture<List<StunEndpoint>> probeTopAsync(
            String gameServerHost, int gameServerStunPort, String customCsv, String defaultCsv, int maxCount) {
        int wanted = Math.max(1, Math.min(maxCount, 4));
        long now = System.currentTimeMillis();
        List<StunEndpoint> cached = getCachedTop(now, wanted);
        if (!cached.isEmpty() && cached.size() >= Math.min(wanted, 2)) {
            return CompletableFuture.completedFuture(cached);
        }
        if (wanted == 1 && !cached.isEmpty()) {
            return CompletableFuture.completedFuture(cached);
        }
        synchronized (this) {
            cached = getCachedTop(System.currentTimeMillis(), wanted);
            if (!cached.isEmpty() && (wanted == 1 || cached.size() >= Math.min(wanted, 2))) {
                return CompletableFuture.completedFuture(cached);
            }
            if (inflightProbe != null) {
                return inflightProbe.thenApply(list ->
                        list.size() <= wanted ? list : List.copyOf(list.subList(0, wanted)));
            }
            final long probeGen = cacheGeneration.get();
            CompletableFuture<List<StunEndpoint>> future = CompletableFuture.supplyAsync(() -> {
                try {
                    List<StunEndpoint> hits = new ArrayList<>();
                    // 优先级 1：如果独立 MC 服务端声明了自带同端口 UDP STUN，最优先探测
                    if (gameServerHost != null && !gameServerHost.isBlank() && gameServerStunPort > 0) {
                        long rtt = probeOnce(gameServerHost, gameServerStunPort, PROBE_TIMEOUT_MS);
                        if (rtt >= 0L) {
                            hits.add(new StunEndpoint(gameServerHost.trim(), gameServerStunPort, rtt, true));
                            if (wanted == 1) {
                                List<StunEndpoint> single = List.copyOf(hits);
                                cache(single);
                                return single;
                            }
                        } else {
                            org.apache.logging.log4j.LogManager.getLogger().info(
                                    "[联机P2P] 服务器 UDP STUN ({}:{}) 无响应，回退探测公共 STUN 池",
                                    gameServerHost.trim(), gameServerStunPort);
                        }
                    }

                    // 优先级 2：自定义 STUN + 国内默认实测池并发探活；拿到首个响应后短暂择优以凑足不同主机
                    List<StunEndpoint> candidates = new ArrayList<>();
                    candidates.addAll(parseServerList(customCsv));
                    candidates.addAll(parseServerList(defaultCsv));
                    if (!candidates.isEmpty()) {
                        java.util.concurrent.CountDownLatch targetHits =
                                new java.util.concurrent.CountDownLatch(Math.max(1, wanted - hits.size()));
                        java.util.concurrent.CountDownLatch firstHit =
                                new java.util.concurrent.CountDownLatch(1);
                        List<CompletableFuture<StunEndpoint>> futures = new ArrayList<>(candidates.size());
                        for (StunEndpoint c : candidates) {
                            futures.add(CompletableFuture.supplyAsync(() -> {
                                long rtt = probeOnce(c.host(), c.port(), PROBE_TIMEOUT_MS);
                                if (rtt >= 0L) {
                                    firstHit.countDown();
                                    targetHits.countDown();
                                    return new StunEndpoint(c.host(), c.port(), rtt, false);
                                }
                                return null;
                            }, PROBE_EXECUTOR));
                        }
                        try {
                            if (hits.isEmpty()) {
                                if (firstHit.await(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                    long graceMs = wanted >= 2 ? 260L : 180L;
                                    targetHits.await(graceMs, TimeUnit.MILLISECONDS);
                                    if (wanted == 1) {
                                        Thread.sleep(60L);
                                    }
                                }
                            } else {
                                targetHits.await(350L, TimeUnit.MILLISECONDS);
                            }
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        List<StunEndpoint> poolHits = new ArrayList<>();
                        for (CompletableFuture<StunEndpoint> f : futures) {
                            if (f.isDone()) {
                                StunEndpoint ep = f.getNow(null);
                                if (ep != null) {
                                    poolHits.add(ep);
                                }
                            }
                        }
                        poolHits.sort(Comparator.comparingLong(StunEndpoint::rttMs));
                        hits.addAll(poolHits);
                    }

                    List<StunEndpoint> selected = selectDistinctEndpoints(hits, wanted);
                    if (!selected.isEmpty() && cacheGeneration.get() == probeGen) {
                        cache(selected);
                    }
                    return selected;
                } finally {
                    synchronized (MpStunProber.this) {
                        if (cacheGeneration.get() == probeGen) {
                            inflightProbe = null;
                        }
                    }
                }
            }, PROBE_EXECUTOR);
            inflightProbe = future;
            return future.thenApply(list ->
                    list.size() <= wanted ? list : List.copyOf(list.subList(0, wanted)));
        }
    }

    /** 判断目标主机是否为本地回环或内网地址（空值视为单人/局域网，允许无 STUN 的局域网直连）。 */
    public static boolean isPrivateOrLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String trimmed = host.trim();
        if (trimmed.equalsIgnoreCase("localhost")
                || trimmed.startsWith("127.")
                || trimmed.equals("::1")) {
            return true;
        }
        try {
            if (!trimmed.matches("^[0-9.]+$") && !trimmed.contains(":")) {
                return false;
            }
            InetAddress addr = InetAddress.getByName(trimmed);
            if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()) {
                return true;
            }
            byte[] raw = addr.getAddress();
            // IPv6 ULA (fc00::/7)
            return raw.length == 16 && (raw[0] & 0xFE) == 0xFC;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 优先挑选不同 host 的最快节点；不足时再允许同 host 不同 port 补足。 */
    static List<StunEndpoint> selectDistinctEndpoints(List<StunEndpoint> ordered, int maxCount) {
        if (ordered == null || ordered.isEmpty() || maxCount <= 0) {
            return List.of();
        }
        List<StunEndpoint> result = new ArrayList<>(Math.min(ordered.size(), maxCount));
        java.util.Set<String> seenHostPort = new java.util.HashSet<>();
        java.util.Set<String> seenHosts = new java.util.HashSet<>();
        for (StunEndpoint ep : ordered) {
            if (ep == null || ep.host() == null || ep.host().isBlank() || ep.port() <= 0) {
                continue;
            }
            String hostKey = ep.host().trim().toLowerCase(java.util.Locale.ROOT);
            String hpKey = hostKey + ":" + ep.port();
            if (seenHosts.add(hostKey)) {
                seenHostPort.add(hpKey);
                result.add(ep);
                if (result.size() >= maxCount) {
                    return List.copyOf(result);
                }
            }
        }
        for (StunEndpoint ep : ordered) {
            if (ep == null || ep.host() == null || ep.host().isBlank() || ep.port() <= 0) {
                continue;
            }
            String hpKey = ep.host().trim().toLowerCase(java.util.Locale.ROOT) + ":" + ep.port();
            if (seenHostPort.add(hpKey)) {
                result.add(ep);
                if (result.size() >= maxCount) {
                    break;
                }
            }
        }
        return List.copyOf(result);
    }

    private void cache(List<StunEndpoint> endpoints) {
        this.cachedEndpoints = List.copyOf(endpoints);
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
