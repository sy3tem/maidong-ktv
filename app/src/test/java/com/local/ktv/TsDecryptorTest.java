package com.local.ktv;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * TS 解密器回归测试：验证 THUNDERCRYP3 头的密钥索引、分片解密规则与解密后 TS 校验。
 * 纯 JVM 可运行（不依赖 Android framework）。
 */
public final class TsDecryptorTest {

    private static final int HEADER_SIZE = 512;
    private static final int PACKET = 188;

    /** THUNDER_KEYS[0]（与 TsDecryptor 内表一致）。 */
    private static final String KEY_HEX =
            "c6d3cdd0f1ebf5ded4d7d3cebbd3dad2cecdd0b8deaccbead2c5cac3c2dba6ac";

    @Test
    public void decryptsAllEncryptedSegments() throws Exception {
        byte[] plain = buildTransportStream(256 * 1024);
        File input = encryptedFile(plain, 1024, 0, 0);
        File output = new File(input.getParentFile(), "out-all.ts");
        try {
            assertTrue("isEncrypted", TsDecryptor.isEncrypted(input));
            assertTrue("decryptFile", TsDecryptor.decryptFile(input, output));
            assertArrayEquals(plain, Files.readAllBytes(output.toPath()));
            assertFalse("isEncrypted after decrypt", TsDecryptor.isEncrypted(output));
        } finally {
            input.delete();
            output.delete();
        }
    }

    @Test
    public void respectsIntervalAndFirstSegmentRules() throws Exception {
        // interval=4: 加密第 0 段，以及满足 index > 0 && index % 4 == 1 的段(1,5,9,...)
        byte[] plain = buildTransportStream(64 * 1024);
        File input = encryptedFile(plain, 1024, 4, 0);
        File output = new File(input.getParentFile(), "out-interval.ts");
        try {
            assertTrue(TsDecryptor.decryptFile(input, output));
            assertArrayEquals(plain, Files.readAllBytes(output.toPath()));
        } finally {
            input.delete();
            output.delete();
        }
    }

    @Test
    public void rejectsCorruptedCiphertext() throws Exception {
        byte[] plain = buildTransportStream(32 * 1024);
        File input = encryptedFile(plain, 1024, 0, 0);
        File output = new File(input.getParentFile(), "out-bad.ts");
        try {
            // 翻转密文中的一个字节 → 解密后 TS 同步字节被破坏 → 校验失败并删除输出
            byte[] raw = Files.readAllBytes(input.toPath());
            raw[HEADER_SIZE + 3] ^= 0x7f;
            Files.write(input.toPath(), raw);
            assertFalse(TsDecryptor.decryptFile(input, output));
            assertFalse(output.exists());
        } finally {
            input.delete();
            output.delete();
        }
    }

    private static byte[] buildTransportStream(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (i % PACKET == 0) ? (byte) 0x47 : (byte) (i & 0x3f);
        }
        return data;
    }

    private static File encryptedFile(byte[] plain, int segmentSize, int interval,
                                      int firstEncryptedSegment) throws Exception {
        byte[] header = new byte[HEADER_SIZE];
        header[53] = 0; // 密钥索引 0
        header[452] = (byte) (segmentSize / 1024);
        header[453] = 0; // 仅支持 mode 0
        header[454] = (byte) interval;
        header[457] = (byte) firstEncryptedSegment;
        byte[] signature = "THUNDERCRYP3".getBytes("US-ASCII");
        System.arraycopy(signature, 0, header, 500, signature.length);

        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(hex(KEY_HEX), "AES"));
        byte[] payload = plain.clone();
        int segments = (payload.length + segmentSize - 1) / segmentSize;
        for (int index = 0; index < segments; index++) {
            boolean encrypt = interval == 0 || index == firstEncryptedSegment
                    || (index > firstEncryptedSegment && index % interval == 1);
            if (!encrypt) continue;
            int offset = index * segmentSize;
            int count = Math.min(segmentSize, payload.length - offset);
            int encryptedLength = count - count % 16;
            if (encryptedLength <= 0) continue;
            byte[] block = cipher.doFinal(payload, offset, encryptedLength);
            System.arraycopy(block, 0, payload, offset, block.length);
        }

        File file = File.createTempFile("ts-decrypt-", ".ts");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header);
            out.write(payload);
        }
        return file;
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
