/* 文件职责：为纯独立服务端（Dedicated Server）提供极轻量的无状态 RFC 5389 STUN UDP 应答服务。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 独立服务端内置微型 STUN 应答器（仅响应 Binding Request，零中转流量，零第三方依赖）。
 *
 * <p>仅在纯服务端（非客户端房主）启动；若端口被占用或防火墙拦截，安静跳过并自动退回国内公共 STUN 轮询。
 */
public final class MpStunResponder implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final int STUN_MAGIC_COOKIE = 0x2112A442;
    private static final int STUN_BINDING_REQUEST = 0x0001;
    private static final int STUN_BINDING_RESPONSE = 0x0101;
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile DatagramSocket socket;
    private volatile Thread thread;
    private volatile int boundPort = -1;

    public int boundPort() {
        return running.get() ? boundPort : -1;
    }

    public synchronized boolean start(int requestedPort) {
        if (!running.compareAndSet(false, true)) {
            return true;
        }
        try {
            DatagramSocket bound = new DatagramSocket(requestedPort);
            socket = bound;
            boundPort = bound.getLocalPort();
            Thread t = new Thread(this::serveLoop, "mmdskin-stun-responder");
            t.setDaemon(true);
            thread = t;
            t.start();
            LOGGER.info("[联机同步] 独立服内置微型 STUN 已启动，监听 UDP 端口 {}", boundPort);
            return true;
        } catch (SocketException e) {
            LOGGER.info("[联机同步] 独立服同端口 UDP STUN ({}) 绑定跳过，客户端将回退公共 STUN 或 TCP 中转: {}",
                    requestedPort, e.getMessage());
            close();
            return false;
        }
    }

    private void serveLoop() {
        byte[] recvBuf = new byte[512];
        byte[] magicBytes = ByteBuffer.allocate(4).putInt(STUN_MAGIC_COOKIE).array();
        while (running.get()) {
            DatagramSocket s = socket;
            if (s == null || s.isClosed()) {
                break;
            }
            try {
                DatagramPacket packet = new DatagramPacket(recvBuf, recvBuf.length);
                s.receive(packet);
                if (packet.getLength() < 20) {
                    continue;
                }
                ByteBuffer in = ByteBuffer.wrap(recvBuf, 0, packet.getLength());
                int msgType = in.getShort() & 0xFFFF;
                in.getShort(); // length
                int magic = in.getInt();
                if (msgType != STUN_BINDING_REQUEST || magic != STUN_MAGIC_COOKIE) {
                    continue;
                }
                byte[] txId = new byte[12];
                in.get(txId);

                InetAddress clientAddr = packet.getAddress();
                byte[] addrBytes = clientAddr.getAddress();
                boolean isV6 = addrBytes.length == 16;
                int attrValLen = 4 + addrBytes.length;
                ByteBuffer out = ByteBuffer.allocate(20 + 4 + attrValLen);
                out.putShort((short) STUN_BINDING_RESPONSE);
                out.putShort((short) (4 + attrValLen));
                out.putInt(STUN_MAGIC_COOKIE);
                out.put(txId);

                out.putShort((short) ATTR_XOR_MAPPED_ADDRESS);
                out.putShort((short) attrValLen);
                out.put((byte) 0);
                out.put((byte) (isV6 ? 0x02 : 0x01));
                out.putShort((short) (packet.getPort() ^ (STUN_MAGIC_COOKIE >>> 16)));
                for (int i = 0; i < addrBytes.length; i++) {
                    byte xorKey = i < 4 ? magicBytes[i] : txId[i - 4];
                    out.put((byte) (addrBytes[i] ^ xorKey));
                }

                byte[] respBytes = out.array();
                s.send(new DatagramPacket(respBytes, respBytes.length, clientAddr, packet.getPort()));
            } catch (Exception e) {
                if (running.get()) {
                    LOGGER.debug("[联机同步] STUN 应答循环异常: {}", e.getMessage());
                }
            }
        }
    }

    @Override
    public synchronized void close() {
        running.set(false);
        boundPort = -1;
        DatagramSocket s = socket;
        socket = null;
        thread = null;
        if (s != null) {
            s.close();
        }
    }
}
