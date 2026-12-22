package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.song.util.SongNameParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 归并行的 variant 排序：有媒体可播，只剩歌词的排最后。 */
class SongMergeServiceTest {

    private static SongGroupService.SongGroup group(String mainName, String video, String audio) {
        return new SongGroupService.SongGroup(
                "root", "#9超赞", 9, mainName, SongNameParser.parse(mainName),
                video, audio, video == null && audio == null ? List.of(mainName + ".lrc") : List.of());
    }

    @Test
    void videoThenAudioThenLyricOnlyBeforeVersionOrder() {
        SongGroupService.SongGroup lyricOnly =
                group("张三 - 歌（原曲）#9", null, null);
        SongGroupService.SongGroup audio =
                group("张三 - 歌（原曲）#1", null, "张三 - 歌（原曲）#1.mp3");
        SongGroupService.SongGroup video =
                group("张三 - 歌（原曲）#0", "张三 - 歌（原曲）#0.mp4", null);
        List<SongGroupService.SongGroup> bucket =
                new ArrayList<>(List.of(lyricOnly, audio, video));

        SongMergeService.sortVariants(bucket);

        assertEquals("张三 - 歌（原曲）#0", bucket.get(0).mainName());
        assertEquals("张三 - 歌（原曲）#1", bucket.get(1).mainName());
        assertEquals("张三 - 歌（原曲）#9", bucket.get(2).mainName());
    }

    @Test
    void videoVariantsStillKeepVersionOrderWhenOneAlsoHasAudio() {
        SongGroupService.SongGroup olderWithAudio = group(
                "张三 - 歌（原曲）#1",
                "张三 - 歌（原曲）#1.mp4",
                "张三 - 歌（原曲）#1.mp3");
        SongGroupService.SongGroup newerVideoOnly = group(
                "张三 - 歌（原曲）#2",
                "张三 - 歌（原曲）#2.mp4",
                null);
        List<SongGroupService.SongGroup> bucket =
                new ArrayList<>(List.of(olderWithAudio, newerVideoOnly));

        SongMergeService.sortVariants(bucket);

        assertEquals("张三 - 歌（原曲）#2", bucket.get(0).mainName());
        assertEquals("张三 - 歌（原曲）#1", bucket.get(1).mainName());
    }
}
