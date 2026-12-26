package com.local.ktv;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 占位/试看片 CDN 过滤测试。
 *
 * wb66.cn 固定返回 3.6 分钟试看片，sk.ai679.cn 间歇返回 68 秒“设备未授权”提示片；
 * 二者都必须被丢弃并换源/重新取址，否则会被当成歌曲文件下载入库或直接在线播放。
 */
public final class PlaceholderCdnTest {

    @Test
    public void detectsWb66PreviewCdn() {
        assertTrue(SongUrlResolverKt.isPlaceholderCdn("http://cdn.wb66.cn/ts/123.ts"));
        assertTrue(SongUrlResolverKt.isPlaceholderCdn("https://WB66.CN/x.ts"));
    }

    @Test
    public void detectsAi679UnauthorizedCdn() {
        assertTrue(SongUrlResolverKt.isPlaceholderCdn("https://sk.ai679.cn/video/7339716.ts?token=1"));
        assertTrue(SongUrlResolverKt.isPlaceholderCdn("http://sk.ai679.cn/7339716.ts"));
    }

    @Test
    public void acceptsRealSongCdn() {
        assertFalse(SongUrlResolverKt.isPlaceholderCdn(
                "http://txog.ktvsky.com/264/lvbr/480/E/ts/47.1/202209220333/480p/7303235.ts?token=526e505e"));
        assertFalse(SongUrlResolverKt.isPlaceholderCdn(
                "http://download.origjoy.com/264/lvbr/480/E/ts/39.6/202309070206/480p/7445418.ts?token=abc"));
        assertFalse(SongUrlResolverKt.isPlaceholderCdn("https://pan.admin90.com/p/%E9%BA%A6%E5%8A%A8/8762954.ts?sign=x"));
        assertFalse(SongUrlResolverKt.isPlaceholderCdn(""));
    }
}
