package com.local.ktv;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 公放随机清单回归测试：保证一轮内不重复、自动吸收新歌、剔除已删歌、清空后重置。
 */
public final class RandomPlayQueueTest {

    @Before
    public void setUp() {
        RandomPlayQueue.INSTANCE.clear();
    }

    @After
    public void tearDown() {
        RandomPlayQueue.INSTANCE.clear();
    }

    private static Song song(String id, String title) {
        Song s = new Song();
        s.id = id;
        s.title = title;
        s.singer = "歌手";
        return s;
    }

    private static List<Song> library(int count) {
        List<Song> list = new ArrayList<>();
        for (int i = 0; i < count; i++) list.add(song("id-" + i, "歌" + i));
        return list;
    }

    @Test
    public void firstCyclePlaysEverySongExactlyOnce() {
        List<Song> lib = library(20);
        Set<String> seen = new HashSet<>();
        String lastId = null;
        for (int i = 0; i < lib.size(); i++) {
            Song next = RandomPlayQueue.INSTANCE.next(lib, lastId);
            assertNotNull("第 " + i + " 首不应为空", next);
            assertTrue("一轮内重复播放: " + next.id, seen.add(next.id));
            RandomPlayQueue.INSTANCE.markStarted(next);
            lastId = next.id;
        }
        assertEquals("一轮已播数", lib.size(), RandomPlayQueue.INSTANCE.getPlayedInCycle());
        assertNotNull(RandomPlayQueue.INSTANCE.next(lib, lastId));
        assertEquals("应进入第 2 轮", 2, RandomPlayQueue.INSTANCE.getCycle());
    }

    @Test
    public void newSongIsAbsorbedIntoCurrentCycle() {
        List<Song> lib = new ArrayList<>(library(5));
        List<String> played = new ArrayList<>();
        Song first = RandomPlayQueue.INSTANCE.next(lib, null);
        played.add(first.id);
        RandomPlayQueue.INSTANCE.markStarted(first);

        Song added = song("new-1", "新歌");
        lib.add(added);
        boolean foundNew = false;
        for (int i = 0; i < 10; i++) {
            Song next = RandomPlayQueue.INSTANCE.next(lib, played.get(played.size() - 1));
            if (next == null) break;
            played.add(next.id);
            RandomPlayQueue.INSTANCE.markStarted(next);
            if ("new-1".equals(next.id)) {
                foundNew = true;
                break;
            }
        }
        assertTrue("新增歌曲应在本轮内出现", foundNew);
    }

    @Test
    public void removedSongIsPrunedFromPending() {
        List<Song> lib = new ArrayList<>(library(5));
        Song first = RandomPlayQueue.INSTANCE.next(lib, null);
        assertNotNull(first);
        RandomPlayQueue.INSTANCE.markStarted(first);
        // 删除除第一首外的某一首（未必还在 pending 里，但下一步绝不返回它）
        Song victim = lib.remove(lib.size() - 1);
        for (int i = 0; i < 10; i++) {
            Song next = RandomPlayQueue.INSTANCE.next(lib, first.id);
            if (next == null) break;
            assertFalse("已删除的歌曲不应再出现", victim.id.equals(next.id));
            RandomPlayQueue.INSTANCE.markStarted(next);
            if (RandomPlayQueue.INSTANCE.getCycle() > 1) break;
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            Song next = RandomPlayQueue.INSTANCE.next(lib, null);
            if (next == null) break;
            ids.add(next.id);
            RandomPlayQueue.INSTANCE.markStarted(next);
        }
        assertFalse("新一抡也应剔除已删除歌曲", ids.contains(victim.id));
    }

    @Test
    public void emptyLibraryReturnsNullAndSingleSongStillPlays() {
        assertNull(RandomPlayQueue.INSTANCE.next(new ArrayList<Song>(), null));
        List<Song> one = new ArrayList<>();
        one.add(song("only", "唯一"));
        Song a = RandomPlayQueue.INSTANCE.next(one, "only");
        assertNotNull("只有一首时即使要求避开也要能播", a);
        assertEquals("only", a.id);
    }

    @Test
    public void clearResetsSessionState() {
        List<Song> lib = library(3);
        Song s = RandomPlayQueue.INSTANCE.next(lib, null);
        assertNotNull(s);
        RandomPlayQueue.INSTANCE.markStarted(s);
        assertEquals(1, RandomPlayQueue.INSTANCE.markFinished(s));
        assertTrue(RandomPlayQueue.INSTANCE.isCurrentTrack(s) == false);
        RandomPlayQueue.INSTANCE.clear();
        assertEquals(0, RandomPlayQueue.INSTANCE.getCycle());
        assertEquals(0, RandomPlayQueue.INSTANCE.getRemaining());
        assertEquals(0, RandomPlayQueue.INSTANCE.getPlayedInCycle());
        assertEquals(0, RandomPlayQueue.INSTANCE.playCount(s.id));
    }
}
