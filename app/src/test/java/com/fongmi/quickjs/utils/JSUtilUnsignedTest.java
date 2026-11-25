package com.fongmi.quickjs.utils;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

/**
 * buffer=3 的二进制响应必须把 Java 有符号字节转成 0..255 的无符号整数数组，
 * JS 侧 {@code new Uint8Array(content)} 才能还原出原始 ArrayBuffer。
 * 这里只测纯转换语义，不依赖 QuickJSContext/JNI。
 */
public class JSUtilUnsignedTest {

    @Test
    public void unsignedPreservesBytesIncludingHighBits() {
        byte[] raw = new byte[]{0, 91, 127, (byte) 128, (byte) 255};
        assertArrayEquals(new int[]{0, 91, 127, 128, 255}, JSUtil.unsigned(raw));
    }

    @Test
    public void unsignedTreatsNullAndEmptyAsEmpty() {
        assertArrayEquals(new int[0], JSUtil.unsigned(null));
        assertArrayEquals(new int[0], JSUtil.unsigned(new byte[0]));
    }

}
