package io.github.Nyameph.nyaentworks.song.controller;

import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.service.SongArchiveService;
import io.github.Nyameph.nyaentworks.song.service.SongArtistAliasService;
import io.github.Nyameph.nyaentworks.song.service.SongArtistRenameService;
import io.github.Nyameph.nyaentworks.song.service.SongArtistStatService;
import io.github.Nyameph.nyaentworks.song.service.SongGroupService;
import io.github.Nyameph.nyaentworks.song.service.SongImportService;
import io.github.Nyameph.nyaentworks.song.service.SongLyricService;
import io.github.Nyameph.nyaentworks.song.service.SongMergeService;
import io.github.Nyameph.nyaentworks.song.service.SongPlayStatService;
import io.github.Nyameph.nyaentworks.song.service.SongSettingService;
import io.github.Nyameph.nyaentworks.song.service.SongStatService;
import io.github.Nyameph.nyaentworks.song.service.SongTagService;
import io.github.Nyameph.nyaentworks.task.service.AsyncTaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 只剩歌词的归档歌曲仍能从列表接口查到，但播放接口给出明确拒绝而不是空指针。 */
class SongControllerLyricOnlyTest {

    @TempDir
    Path root;

    private SongController controller(Path songDir, SongGroupService groups) {
        SongSettingService setting = mock(SongSettingService.class);
        SongTagService tags = mock(SongTagService.class);
        SongPlayStatService plays = mock(SongPlayStatService.class);
        when(setting.loadGroupSettings(anyList())).thenReturn(Map.of());
        when(setting.allOriginals()).thenReturn(List.of());
        when(tags.listTagsBatch(any())).thenReturn(Map.of());
        when(plays.countsBatch(any())).thenReturn(Map.of());
        when(setting.resolveRate(any(), any(), any(), any()))
                .thenReturn(new SongSettingService.RateResolution(
                        BigDecimal.ONE, "DEFAULT", null));
        SongProperties properties = new SongProperties();
        properties.setSongDir(songDir.toString());
        SongMergeService merge = new SongMergeService(setting, tags, plays);
        return new SongController(
                groups,
                merge,
                setting,
                mock(SongArchiveService.class),
                mock(SongImportService.class),
                mock(SongLyricService.class),
                plays,
                mock(SongStatService.class),
                mock(SongArtistStatService.class),
                mock(SongArtistRenameService.class),
                mock(SongArtistAliasService.class),
                mock(AsyncTaskService.class),
                properties
        );
    }

    @Test
    void mergedGroupsFindsArchivedLyricOnlySong() throws Exception {
        Path songDir = Path.of(root.toString(), "archive");
        Path partition = Files.createDirectories(songDir.resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        Files.writeString(partition.resolve(main + ".lrc"), "x");
        SongGroupService groups = new SongGroupService(properties(songDir));

        var result = controller(songDir, groups).mergedGroups(null, "歌", false, false);

        assertTrue(result.success());
        assertEquals(1, result.data().size());
        assertEquals("歌", result.data().getFirst().title());
        assertEquals("原曲", result.data().getFirst().originalTitle());
        assertEquals(List.of(main + ".lrc"),
                result.data().getFirst().variants().getFirst().lyricFiles());
    }

    @Test
    void playInfoRejectsLyricOnlyGroupWithReadableMessage() throws Exception {
        Path songDir = Path.of(root.toString(), "archive");
        Path partition = Files.createDirectories(songDir.resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        Files.writeString(partition.resolve(main + ".lrc"), "x");
        SongGroupService groups = new SongGroupService(properties(songDir));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> controller(songDir, groups).playInfo("#9超赞", main, null));

        assertTrue(error.getMessage().contains("只剩歌词"));
    }

    @Test
    void playInfoCanSwitchBetweenVideoAndPureAudioInOneGroup() throws Exception {
        Path songDir = Path.of(root.toString(), "archive");
        Path partition = Files.createDirectories(songDir.resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        Path video = Files.writeString(partition.resolve(main + ".mp4"), "v");
        Path audio = Files.writeString(partition.resolve(main + ".mp3"), "a");
        SongGroupService groups = new SongGroupService(properties(songDir));
        SongController controller = controller(songDir, groups);

        Map<String, Object> videoInfo = controller.playInfo("#9超赞", main, null).data();
        Map<String, Object> audioInfo = controller.playInfo("#9超赞", main, "audio").data();

        assertEquals(main + ".mp4", videoInfo.get("playFile"));
        assertEquals(video.toString(), videoInfo.get("playPath"));
        assertEquals(true, videoInfo.get("hasVideo"));
        assertEquals(main + ".mp3", audioInfo.get("playFile"));
        assertEquals(audio.toString(), audioInfo.get("playPath"));
        assertEquals(false, audioInfo.get("hasVideo"));
    }

    private static SongProperties properties(Path songDir) {
        SongProperties properties = new SongProperties();
        properties.setSongDir(songDir.toString());
        return properties;
    }
}
