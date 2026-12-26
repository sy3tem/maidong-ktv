package com.local.ktv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * 网盘（OpenList /麦动/songs/<文件名后两位>/<filename>）路径约定测试。
 *
 * 同步脚本 `sync_openlist.py` 与 App 必须用完全相同的分桶规则，否则 App 找不到
 * 已同步到网盘的歌曲，只能回退源站下载。
 */
public final class OpenListPathTest {

    private static Song song(String filename, String id) {
        Song s = new Song();
        s.filename = filename;
        s.id = id;
        return s;
    }

    @Test
    public void usesLastTwoDigitsAsBucket() {
        assertEquals("/麦动/songs/54/8762954.ts", OpenListClient.songPath(song("8762954.ts", "x")));
        assertEquals("/麦动/songs/00/8762900.ts", OpenListClient.songPath(song("8762900.ts", "x")));
        assertEquals("/麦动/songs/87/8762987.ts", OpenListClient.songPath(song("8762987.ts", "x")));
    }

    @Test
    public void fallsBackToIdWithTsSuffix() {
        assertEquals("/麦动/songs/78/12345678.ts", OpenListClient.songPath(song(null, "12345678")));
    }

    @Test
    public void shortOrNonNumericBaseFallsInto00Bucket() {
        assertEquals("/麦动/songs/00/7.ts", OpenListClient.songPath(song("7.ts", "7")));
        assertEquals("/麦动/songs/00/abc.ts", OpenListClient.songPath(song("abc.ts", "abc")));
    }

    @Test
    public void returnsNullWhenNoFileNameAvailable() {
        assertNull(OpenListClient.songPath(song(null, null)));
        assertNull(OpenListClient.songPath(song("   ", "  ")));
    }
}
