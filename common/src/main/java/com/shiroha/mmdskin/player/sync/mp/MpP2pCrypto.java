/* 文件职责：使用 JDK 内置 AES-256-GCM 为裁剪掉 DTLS 的 libjuice UDP 数据包提供零体积加密与防伪造校验。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 零外部依赖 UDP 帧加密器（AES-256-GCM，12 字节单调+随机 nonce，16 字节认证标签）。
 *
 * <p>配合 MC 服务端 TCP 牵线下发的临时会话密钥，替代重型 DTLS/OpenSSL，额外二进制体积 = 0 KB。
 */
public final class MpP2pCrypto {
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BITS = 128;
    public static final int OVERHEAD_BYTES = NONCE_BYTES + (TAG_BITS / 8);

    private static final SecureRandom RNG = new SecureRandom();

    private final SecretKey key;
    private final byte[] noncePrefix = new byte[4];
    private final AtomicLong txCounter = new AtomicLong(1L);

    public MpP2pCrypto(byte[] rawKey32) {
        if (rawKey32 == null || rawKey32.length != KEY_BYTES) {
            throw new IllegalArgumentException("AES-256 key must be 32 bytes");
        }
        this.key = new SecretKeySpec(rawKey32.clone(), "AES");
        RNG.nextBytes(this.noncePrefix);
    }

    public static byte[] generateSessionKey() {
        byte[] key = new byte[KEY_BYTES];
        RNG.nextBytes(key);
        return key;
    }

    public byte[] encrypt(byte[] plaintext) {
        if (plaintext == null || plaintext.length == 0) {
            return null;
        }
        byte[] nonce = new byte[NONCE_BYTES];
        System.arraycopy(noncePrefix, 0, nonce, 0, 4);
        ByteBuffer.wrap(nonce, 4, 8).putLong(txCounter.getAndIncrement());
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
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
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, frame, 0, NONCE_BYTES));
            return cipher.doFinal(frame, NONCE_BYTES, frame.length - NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }
}
