package com.local.ktv;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** KtvStore.stableId 的优先级：id > path > title|singer。 */
public final class KtvStoreStableIdTest {

    @Test
    public void prefersIdThenPathThenTitleSinger() {
        Song s = new Song();
        s.title = "后来";
        s.singer = "刘若英";
        // 无 id、无 path → "title|singer"
        assertEquals("后来|刘若英", KtvStore.stableId(s));

        // 有 path、无 id → path 优先于 title|singer
        s.path = "/storage/a.mp4";
        assertEquals("/storage/a.mp4", KtvStore.stableId(s));

        // 空 id 仍继续回退 path
        s.id = "";
        assertEquals("/storage/a.mp4", KtvStore.stableId(s));

        // id 非空 → id 优先
        s.id = "uuid-1";
        assertEquals("uuid-1", KtvStore.stableId(s));

        // 全空兜底
        Song empty = new Song();
        empty.id = "";
        empty.path = "";
        empty.title = null;
        empty.singer = null;
        assertEquals("null|null", KtvStore.stableId(empty));
    }
}
