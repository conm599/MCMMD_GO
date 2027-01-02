/* 文件职责：使用 JDK 内置 AES-256-GCM 与 HMAC-SHA256 双向密钥派生及滑动窗口抗重放保护裁剪掉 DTLS 的 libjuice UDP 数据包。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 零外部依赖 UDP 帧加密器（AES-256-GCM，双向独立派生密钥 + 方向隔离 nonce + 64 位滑动窗口抗重放）。
 *
 * <p>配合 MC 服务端 TCP 牵线下发的临时会话密钥，替代重型 DTLS/OpenSSL，额外二进制体积 = 0 KB。
 */
public final class MpP2pCrypto {
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BITS = 128;
    public static final int OVERHEAD_BYTES = NONCE_BYTES + (TAG_BITS / 8);

    private static final byte DIR_OFFER_TO_ANSWER = 0x01;
    private static final byte DIR_ANSWER_TO_OFFER = 0x02;
    private static final byte[] LABEL_O2A = "mmd-p2p-offer-to-answer".getBytes(StandardCharsets.UTF_8);
    private static final byte[] LABEL_A2O = "mmd-p2p-answer-to-offer".getBytes(StandardCharsets.UTF_8);
    private static final int REPLAY_WINDOW_SIZE = 64;
    private static final SecureRandom RNG = new SecureRandom();

    private final SecretKey txKey;
    private final SecretKey rxKey;
    private final byte txDir;
    private final byte rxDir;
    private final byte[] txNoncePrefix = new byte[4];
    private final AtomicLong txCounter = new AtomicLong(1L);

    private final Object rxLock = new Object();
    private long rxMaxSeq;
    private long rxWindow;

    public MpP2pCrypto(byte[] rawKey32) {
        this(rawKey32, true);
    }

    public MpP2pCrypto(byte[] rawKey32, boolean isOfferer) {
        if (rawKey32 == null || rawKey32.length != KEY_BYTES) {
            throw new IllegalArgumentException("AES-256 key must be 32 bytes");
        }
        byte[] o2a = deriveKey(rawKey32, LABEL_O2A);
        byte[] a2o = deriveKey(rawKey32, LABEL_A2O);
        this.txKey = new SecretKeySpec(isOfferer ? o2a : a2o, "AES");
        this.rxKey = new SecretKeySpec(isOfferer ? a2o : o2a, "AES");
        this.txDir = isOfferer ? DIR_OFFER_TO_ANSWER : DIR_ANSWER_TO_OFFER;
        this.rxDir = isOfferer ? DIR_ANSWER_TO_OFFER : DIR_OFFER_TO_ANSWER;
        RNG.nextBytes(this.txNoncePrefix);
        this.txNoncePrefix[0] = this.txDir;
    }

    public static byte[] generateSessionKey() {
        byte[] key = new byte[KEY_BYTES];
        RNG.nextBytes(key);
        return key;
    }

    private static byte[] deriveKey(byte[] masterKey, byte[] label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(masterKey, "HmacSHA256"));
            return mac.doFinal(label);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    public byte[] encrypt(byte[] plaintext) {
        if (plaintext == null || plaintext.length == 0) {
            return null;
        }
        long seq = txCounter.getAndIncrement();
        if (seq <= 0L) {
            return null;
        }
        byte[] nonce = new byte[NONCE_BYTES];
        System.arraycopy(txNoncePrefix, 0, nonce, 0, 4);
        ByteBuffer.wrap(nonce, 4, 8).putLong(seq);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, txKey, new GCMParameterSpec(TAG_BITS, nonce));
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] frame = new byte[NONCE_BYTES + ciphertext.length];
            System.arraycopy(nonce, 0, frame, 0, NONCE_BYTES);
            System.arraycopy(ciphertext, 0, frame, NONCE_BYTES, ciphertext.length);
            return frame;
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    public byte[] decrypt(byte[] frame) {
        if (frame == null || frame.length <= OVERHEAD_BYTES) {
            return null;
        }
        // 强制方向隔离：拒绝本端发出被反射回来的帧
        if (frame[0] != rxDir) {
            return null;
        }
        long seq = ByteBuffer.wrap(frame, 4, 8).getLong();
        if (seq <= 0L) {
            return null;
        }
        // 先快速预检窗口（不更新状态，防伪造包污染窗口）
        synchronized (rxLock) {
            if (!isSeqAcceptable(seq)) {
                return null;
            }
        }
        byte[] plaintext;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, rxKey, new GCMParameterSpec(TAG_BITS, frame, 0, NONCE_BYTES));
            plaintext = cipher.doFinal(frame, NONCE_BYTES, frame.length - NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            return null;
        }
        // 认证通过后再原子检查并推进滑动窗口
        synchronized (rxLock) {
            if (!isSeqAcceptable(seq)) {
                return null;
            }
            markSeqAccepted(seq);
        }
        return plaintext;
    }

    private boolean isSeqAcceptable(long seq) {
        if (rxMaxSeq == 0L) {
            return true;
        }
        if (seq > rxMaxSeq) {
            return true;
        }
        long delta = rxMaxSeq - seq;
        if (delta >= REPLAY_WINDOW_SIZE) {
            return false;
        }
        return (rxWindow & (1L << delta)) == 0L;
    }

    private void markSeqAccepted(long seq) {
        if (rxMaxSeq == 0L) {
            rxMaxSeq = seq;
            rxWindow = 1L;
            return;
        }
        if (seq > rxMaxSeq) {
            long shift = seq - rxMaxSeq;
            if (shift >= REPLAY_WINDOW_SIZE) {
                rxWindow = 1L;
            } else {
                rxWindow = (rxWindow << (int) shift) | 1L;
            }
            rxMaxSeq = seq;
        } else {
            long delta = rxMaxSeq - seq;
            rxWindow |= (1L << (int) delta);
        }
    }
}
