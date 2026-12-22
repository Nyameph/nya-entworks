package io.github.Nyameph.nyaentworks.song.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SongResourceSearchService#bestMatch} 的纯函数测试（无 Spring / 无 DB，可直接跑）。
 * 覆盖：artist 感知打分、翻唱降权、试听片段剔除、0 分无关候选判 null（避免错填）。
 */
class SongResourceSearchServiceMatchTest {

    private static SongResourceSearchService.SongHit hit(String id, String name, String artist, int durationSec) {
        return new SongResourceSearchService.SongHit(id, name,
                artist == null ? List.of() : List.of(artist), durationSec);
    }

    @Test
    void exactTitleWins() {
        var candidates = List.of(
                hit("a", "晴天", "周杰伦", 269),
                hit("b", "晴天", "周杰伦", 120));
        var best = SongResourceSearchService.bestMatch("晴天", candidates, "周杰伦");
        assertNotNull(best);
        assertEquals("a", best.id());
    }

    @Test
    void artistHintPrefersMatchingArtist() {
        // 同名异曲：标题完全一样，只有歌手能区分
        var candidates = List.of(
                hit("a", "明天", "王力宏", 240),
                hit("b", "明天", "林俊杰", 250));
        var best = SongResourceSearchService.bestMatch("明天", candidates, "林俊杰");
        assertNotNull(best);
        assertEquals("b", best.id());
    }

    @Test
    void coverPenaltyKeepsOriginal() {
        // 原唱在前、翻唱紧随其后；翻唱标题带「DJ版」被降权
        var candidates = List.of(
                hit("a", "晴天", "周杰伦", 269),
                hit("b", "晴天 (DJ版)", "DJ小明", 300));
        var best = SongResourceSearchService.bestMatch("晴天", candidates, null);
        assertNotNull(best);
        assertEquals("a", best.id());
    }

    @Test
    void unrelatedCandidateRejectedWhenNoArtistHit() {
        // 标题毫无关系、artist 也未命中 → 判无结果（落到下一源），避免错填
        var candidates = List.of(hit("a", "完全无关的歌", "张三", 200));
        assertNull(SongResourceSearchService.bestMatch("晴天", candidates, null));
    }

    @Test
    void unrelatedCandidateKeptWhenArtistHit() {
        // 标题毫无关系但歌手对上：视为异名版本，保留兜底
        var candidates = List.of(hit("a", "Summer Breeze", "周杰伦", 200));
        var best = SongResourceSearchService.bestMatch("晴天", candidates, "周杰伦");
        assertNotNull(best);
        assertEquals("a", best.id());
    }

    @Test
    void clipDroppedWhenFullLengthExists() {
        // 候选里存在完整版（≥60s）时，剔除 <60s 的试听片段
        var candidates = List.of(
                hit("a", "晴天", "周杰伦", 30),
                hit("b", "晴天", "周杰伦", 269));
        var best = SongResourceSearchService.bestMatch("晴天", candidates, null);
        assertNotNull(best);
        assertEquals("b", best.id());
    }

    @Test
    void clipKeptWhenOnlyClipExists() {
        // 只有片段可选时保留，避免彻底拿不到
        var candidates = List.of(hit("a", "晴天", "周杰伦", 30));
        var best = SongResourceSearchService.bestMatch("晴天", candidates, null);
        assertNotNull(best);
        assertEquals("a", best.id());
    }

    @Test
    void multiArtistContainsHint() {
        // 「周杰伦」应命中「周杰伦 / 梁心颐」这类多歌手候选
        var candidates = List.of(hit("a", "珊瑚海", "周杰伦 / 梁心颐", 260));
        var best = SongResourceSearchService.bestMatch("珊瑚海", candidates, "周杰伦");
        assertNotNull(best);
        assertEquals("a", best.id());
    }

    @Test
    void audioFormatRecognizesCommonContainers() {
        assertEquals("flac", SongResourceSearchService.audioFormatOf(
                new byte[]{'f', 'L', 'a', 'C', 0, 0, 0, 0}));
        assertEquals("mp3", SongResourceSearchService.audioFormatOf(
                new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0}));
        assertEquals("mp3", SongResourceSearchService.audioFormatOf(
                new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0}));
        assertEquals("m4a", SongResourceSearchService.audioFormatOf(
                new byte[]{0, 0, 0, 0x20, 'f', 't', 'y', 'p'}));
        assertEquals("ogg", SongResourceSearchService.audioFormatOf(
                new byte[]{'O', 'g', 'g', 'S', 0, 0, 0, 0}));
        assertNull(SongResourceSearchService.audioFormatOf(
                "{\"code\":403,\"msg\":\"forbidden\"}".getBytes(StandardCharsets.UTF_8)));
        assertNull(SongResourceSearchService.audioFormatOf(new byte[0]));
    }

    @Test
    void withExtensionReplacesOnlyTheLastSuffix() {
        Path target = Path.of("F:/歌曲/模板/晴天/晴天.mp3");
        assertEquals(Path.of("F:/歌曲/模板/晴天/晴天.flac"),
                SongResourceSearchService.withExtension(target, "flac"));
        assertEquals(Path.of("F:/歌曲/模板/晴天/晴天.m4a"),
                SongResourceSearchService.withExtension(target, "m4a"));
    }

    @Test
    void normalizeNeteaseCookieAddsKeyAndDefaultsWithoutOverwriting() {
        String raw = SongResourceSearchService.normalizeNeteaseCookie("abc123");
        assertTrue(raw.startsWith("MUSIC_U=abc123"));
        assertTrue(raw.contains("; os=pc"));
        assertTrue(raw.contains("; appver=3.1.17.204416"));
        assertTrue(raw.contains("; channel=netease"));
        assertTrue(raw.contains("; deviceId=nya-entworks"));

        String pasted = SongResourceSearchService.normalizeNeteaseCookie(
                "Cookie: MUSIC_U=xyz; os=pc; appver=8.9.70\r\n");
        assertTrue(pasted.startsWith("MUSIC_U=xyz;"));
        assertFalse(pasted.contains("Cookie:"));
        assertTrue(pasted.contains("appver=8.9.70"));
        assertFalse(pasted.contains("appver=3.1.17.204416"), "已有 appver 不能被默认值覆盖");
        assertEquals(1, pasted.split("os=", -1).length - 1, "os 不能重复追加");
        assertEquals("", SongResourceSearchService.normalizeNeteaseCookie("  "));
    }

    @Test
    void rateLimitAndQuotaErrorsAreRecognized() {
        assertTrue(SongResourceSearchService.isRateLimited("{\"code\":-460,\"msg\":\"Cheating\"}"));
        assertTrue(SongResourceSearchService.isRateLimited("{\"code\":403,\"message\":\"操作频繁\"}"));
        assertTrue(SongResourceSearchService.isQuotaExceeded("{\"code\":200,\"msg\":\"下载超限\"}"));
        assertTrue(SongResourceSearchService.isRateLimited("{\"msg\":\"今日下载额度已用完\"}"));
        assertFalse(SongResourceSearchService.isRateLimited(
                "{\"code\":200,\"result\":{\"songs\":[{\"name\":\"晴天\"}]}}"));
        assertFalse(SongResourceSearchService.isQuotaExceeded("{\"code\":200,\"data\":[]}"));
    }

    @Test
    void cooldownEscalatesAndCaps() {
        long minute = 60_000L;
        assertEquals(5 * minute, SongResourceSearchService.neteaseCooldownMs(1, false));
        assertEquals(10 * minute, SongResourceSearchService.neteaseCooldownMs(2, false));
        assertEquals(20 * minute, SongResourceSearchService.neteaseCooldownMs(3, false));
        assertEquals(40 * minute, SongResourceSearchService.neteaseCooldownMs(4, false));
        assertEquals(60 * minute, SongResourceSearchService.neteaseCooldownMs(5, false));
        assertEquals(60 * minute, SongResourceSearchService.neteaseCooldownMs(99, false));

        assertEquals(15 * minute, SongResourceSearchService.neteaseCooldownMs(1, true));
        assertEquals(30 * minute, SongResourceSearchService.neteaseCooldownMs(2, true));
        assertEquals(60 * minute, SongResourceSearchService.neteaseCooldownMs(3, true));
        assertEquals(60 * minute, SongResourceSearchService.neteaseCooldownMs(6, true));
    }
}
