package com.local.ktv;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/** 软件麦克风回馈的 PCM 增益缩放（16bit 小端）回归测试。 */
public final class MicActivatorGainTest {

    private static byte[] pcm(short... samples) {
        ByteBuffer buffer = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) buffer.putShort(s);
        return buffer.array();
    }

    @Test
    public void halvesPositiveAndNegativeSamples() {
        byte[] data = pcm((short) 10000, (short) -10000, (short) 0, (short) 32767);
        MicActivator.scalePcm16InPlace(data, data.length, 0.5f);
        assertArrayEquals(pcm((short) 5000, (short) -5000, (short) 0, (short) 16383), data);
    }

    @Test
    public void zeroGainSilencesEverything() {
        byte[] data = pcm((short) 12345, (short) -32768, (short) 32767);
        MicActivator.scalePcm16InPlace(data, data.length, 0f);
        assertArrayEquals(pcm((short) 0, (short) 0, (short) 0), data);
    }

    @Test
    public void gainAboveOneIsClampedAndFullGainLeavesDataUntouched() {
        byte[] data = pcm((short) 1000, (short) -2000);
        MicActivator.scalePcm16InPlace(data, data.length, 1f);
        assertArrayEquals(pcm((short) 1000, (short) -2000), data);

        byte[] other = pcm((short) 1000, (short) -2000);
        MicActivator.scalePcm16InPlace(other, other.length, 3f);
        assertArrayEquals("增益应钳制到 1.0", pcm((short) 1000, (short) -2000), other);
    }

    @Test
    public void oddTailByteIsIgnored() {
        byte[] data = pcm((short) 8000);
        byte[] withTail = new byte[] { data[0], data[1], (byte) 0x5A };
        MicActivator.scalePcm16InPlace(withTail, withTail.length, 0.5f);
        assertEquals(4000, (short) ((withTail[0] & 0xff) | (withTail[1] << 8)));
        assertEquals("末尾单字节应原样保留", (byte) 0x5A, withTail[2]);
    }
}
