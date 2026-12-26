package com.local.ktv;

import org.junit.Test;

import java.util.HashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * index.txt 解析测试：过滤空行、注释与非歌曲行（如 zz_test.txt），只保留 .ts/.ls。
 */
public final class NetdiskCatalogParseTest {

    @Test
    public void keepsOnlySongFilesAndTrimsLines() {
        String text = "7409059.ts\r\n"
                + " 8762954.TS \n"
                + "8300000.ls\n"
                + "# comment.ts\n"
                + "zz_test.txt\n"
                + "\n"
                + "  \n"
                + "m3u8\n"
                + "abc.mp4\n";
        HashSet<String> set = NetdiskCatalog.parseIndexLines(text);
        assertEquals(3, set.size());
        assertTrue(set.contains("7409059.ts"));
        assertTrue(set.contains("8762954.TS"));
        assertTrue(set.contains("8300000.ls"));
        assertFalse(set.contains("zz_test.txt"));
        assertFalse(set.contains("# comment.ts"));
    }

    @Test
    public void emptyOrGarbageInputYieldsEmptySet() {
        assertTrue(NetdiskCatalog.parseIndexLines("").isEmpty());
        assertTrue(NetdiskCatalog.parseIndexLines("\n\n# only comment\nzz_test.txt").isEmpty());
    }

    @Test
    public void duplicateLinesCollapse() {
        String text = "123.ts\n123.ts\n456.ts\n";
        assertEquals(2, NetdiskCatalog.parseIndexLines(text).size());
    }
}
