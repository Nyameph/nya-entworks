package io.github.Nyameph.nyaentworks.song.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SongImportCompressionServiceTest {

    @Test
    void mp3IsMovedDirectlyIntoStagingWithoutCompression(@TempDir Path root) throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path source = Files.writeString(root.resolve("source.mp3"), "mp3-data");
        Path target = staging.resolve("作者 - 歌（原曲）.mp3");
        SongMediaCompressor compressor = mock(SongMediaCompressor.class);
        SongImportCompressionService service = new SongImportCompressionService(compressor);
        List<String> recycled = recycledRecorder(service);

        var result = service.apply(root, staging, List.of(
                new SongImportCompressionService.FileTask(
                        source, target, SongImportCompressionService.Action.COPY)), null);

        assertEquals(1, result.placedFiles());
        assertEquals("mp3-data", Files.readString(target));
        assertFalse(Files.exists(source));
        assertEquals(List.of(), recycled);
        verify(compressor, never()).compress(any(), any(), any(), any());
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));
    }

    @Test
    void conversionProducesMp3AndRetiresOriginalThroughRecycler(@TempDir Path root)
            throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path source = Files.writeString(root.resolve("source.wav"), "wav-data");
        Path target = staging.resolve("作者 - 歌（原曲）.mp3");
        SongMediaCompressor compressor = mock(SongMediaCompressor.class);
        when(compressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("", List.of()));
        doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "mp3-converted");
            return null;
        }).when(compressor).compress(any(), any(), any(), any());
        SongImportCompressionService service = new SongImportCompressionService(compressor);
        List<String> recycled = recycledRecorder(service);

        var result = service.apply(root, staging, List.of(
                new SongImportCompressionService.FileTask(
                        source, target, SongImportCompressionService.Action.AUDIO_TO_MP3)), null);

        assertEquals(1, result.placedFiles());
        assertEquals("mp3-converted", Files.readString(target));
        assertFalse(Files.exists(source));
        assertEquals(List.of(source.toString()), recycled);
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));
    }

    @Test
    void videoWithSameFinalNameReplacesOriginalInPlace(@TempDir Path root) throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path source = Files.writeString(staging.resolve("作者 - 歌（原曲）.mp4"), "old-video");
        Path target = staging.resolve("作者 - 歌（原曲）.mp4");
        SongMediaCompressor compressor = mock(SongMediaCompressor.class);
        when(compressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("[SHANA]", List.of()));
        doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "compressed-video");
            return null;
        }).when(compressor).compress(any(), any(), any(), any());
        SongImportCompressionService service = new SongImportCompressionService(compressor);
        List<String> recycled = recycledRecorder(service);

        var result = service.apply(root, staging, List.of(
                new SongImportCompressionService.FileTask(
                        source, target, SongImportCompressionService.Action.VIDEO_TO_MP4)), null);

        assertEquals(1, result.placedFiles());
        assertEquals("compressed-video", Files.readString(target));
        assertTrue(Files.exists(target));
        assertFalse(target.getFileName().toString().startsWith("[SHANA]"));
        assertEquals(List.of(), recycled, "原地覆盖已经是替换原视频，不重复送回收站");
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));
    }

    @Test
    void wholeGroupFailureLeavesOriginalsAndDeletesWorkingCopies(@TempDir Path root)
            throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path mp3 = Files.writeString(root.resolve("song.mp3"), "mp3-data");
        Path wav = Files.writeString(root.resolve("song.wav"), "wav-data");
        SongMediaCompressor compressor = mock(SongMediaCompressor.class);
        SongImportCompressionService service = new SongImportCompressionService(compressor);
        when(compressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("", List.of()));
        doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "half-compressed");
            throw new IllegalStateException("ffmpeg failed");
        }).doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "converted");
            return null;
        })
                .when(compressor).compress(any(), any(), any(), any());
        List<String> recycled = recycledRecorder(service);
        List<SongImportCompressionService.FileTask> tasks = List.of(
                new SongImportCompressionService.FileTask(
                        mp3, staging.resolve("作者 - 歌（原曲）.mp3"),
                        SongImportCompressionService.Action.COPY),
                new SongImportCompressionService.FileTask(
                        wav, staging.resolve("作者 - 歌（原曲）#2.mp3"),
                        SongImportCompressionService.Action.AUDIO_TO_MP3)
        );

        assertThrows(IllegalStateException.class, () -> service.apply(root, staging, tasks, null));

        assertTrue(Files.exists(mp3), "整组未完成时 mp3 原文件不能提前移走");
        assertTrue(Files.exists(wav));
        assertFalse(Files.exists(staging.resolve("作者 - 歌（原曲）.mp3")));
        assertEquals(List.of(), recycled);
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));

        // 清理掉半成品后，同一组任务可以直接重试并整组落盘。
        var result = service.apply(root, staging, tasks, null);
        assertEquals(2, result.placedFiles());
        assertEquals("mp3-data", Files.readString(staging.resolve("作者 - 歌（原曲）.mp3")));
        assertEquals("converted",
                Files.readString(staging.resolve("作者 - 歌（原曲）#2.mp3")));
        assertEquals(List.of(wav.toString()), recycled);
    }

    @Test
    void existingUnrelatedTargetIsNeverOverwritten(@TempDir Path root) throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path source = Files.writeString(root.resolve("source.mp3"), "new");
        Path target = staging.resolve("作者 - 歌（原曲）.mp3");
        Files.writeString(target, "existing");
        SongImportCompressionService service =
                new SongImportCompressionService(mock(SongMediaCompressor.class));

        assertThrows(IllegalStateException.class, () -> service.apply(root, staging, List.of(
                new SongImportCompressionService.FileTask(
                        source, target, SongImportCompressionService.Action.COPY)), null));

        assertEquals("existing", Files.readString(target));
        assertEquals("new", Files.readString(source));
    }

    @Test
    void placementFailureRollsBackAlreadyPlacedCopies(@TempDir Path root) throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path mp3 = Files.writeString(root.resolve("song.mp3"), "mp3-data");
        Path lyric = Files.writeString(root.resolve("song.lrc"), "lyric-data");
        Path blocker = Files.writeString(staging.resolve("blocker"), "not-a-directory");
        SongImportCompressionService service =
                new SongImportCompressionService(mock(SongMediaCompressor.class));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.apply(root, staging, List.of(
                        new SongImportCompressionService.FileTask(
                                mp3, staging.resolve("song.mp3"),
                                SongImportCompressionService.Action.COPY),
                        new SongImportCompressionService.FileTask(
                                lyric, blocker.resolve("song.lrc"),
                                SongImportCompressionService.Action.COPY)
                ), null));

        assertTrue(failure.getMessage().contains("压缩并添加歌曲失败"), failure.getMessage());
        assertEquals("mp3-data", Files.readString(mp3), "已放入的 mp3 要退回源位置");
        assertEquals("lyric-data", Files.readString(lyric));
        assertEquals("not-a-directory", Files.readString(blocker));
        assertFalse(Files.exists(staging.resolve("song.mp3")));
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));
    }

    @Test
    void inPlaceVideoFailureRestoresOriginalFromWorkCopy(@TempDir Path root) throws Exception {
        Path staging = Files.createDirectory(root.resolve("歌曲"));
        Path video = Files.writeString(staging.resolve("song.mp4"), "old-video");
        Path lyric = Files.writeString(root.resolve("song.lrc"), "lyric-data");
        Path blocker = Files.writeString(staging.resolve("blocker"), "not-a-directory");
        SongMediaCompressor compressor = mock(SongMediaCompressor.class);
        when(compressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("[SHANA]", List.of()));
        doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "new-video");
            return null;
        }).when(compressor).compress(any(), any(), any(), any());
        SongImportCompressionService service = new SongImportCompressionService(compressor);

        assertThrows(IllegalStateException.class, () -> service.apply(root, staging, List.of(
                new SongImportCompressionService.FileTask(
                        video, video, SongImportCompressionService.Action.VIDEO_TO_MP4),
                new SongImportCompressionService.FileTask(
                        lyric, blocker.resolve("song.lrc"),
                        SongImportCompressionService.Action.COPY)
        ), null));

        assertEquals("old-video", Files.readString(video), "原地压缩后的整组失败要还原原视频");
        assertEquals("lyric-data", Files.readString(lyric));
        assertFalse(Files.exists(root.resolve("歌曲待压缩").resolve(".nya-import")));
    }

    @Test
    void actionAndOutputSuffixMatchCompressionRules() {
        assertEquals(SongImportCompressionService.Action.COPY,
                SongImportCompressionService.actionFor("song.MP3"));
        assertEquals(".MP3", SongImportCompressionService.outputSuffix("song.MP3"));
        assertEquals(SongImportCompressionService.Action.COPY,
                SongImportCompressionService.actionFor("song.lrc"));
        assertEquals(".lrc", SongImportCompressionService.outputSuffix("song.lrc"));
        assertEquals(SongImportCompressionService.Action.AUDIO_TO_MP3,
                SongImportCompressionService.actionFor("song.WAV"));
        assertEquals(".mp3", SongImportCompressionService.outputSuffix("song.WAV"));
        assertEquals(SongImportCompressionService.Action.VIDEO_TO_MP4,
                SongImportCompressionService.actionFor("song.MP4"));
        assertEquals(".MP4", SongImportCompressionService.outputSuffix("song.MP4"));
    }

    private static List<String> recycledRecorder(SongImportCompressionService service) {
        List<String> recycled = new ArrayList<>();
        service.setRecyclerForTest(paths -> {
            for (String path : paths) {
                recycled.add(path);
                try {
                    Files.deleteIfExists(Path.of(path));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return Map.of();
        });
        return recycled;
    }

}
