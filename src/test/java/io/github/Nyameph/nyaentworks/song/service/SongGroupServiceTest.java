package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 歌曲扫描归组：归档层保留只剩歌词的组，待打分 / 任意目录展开仍丢弃。
 */
class SongGroupServiceTest {

    @TempDir
    Path root;

    private SongProperties properties() {
        SongProperties properties = new SongProperties();
        properties.setSongDir(root.resolve("archive").toString());
        properties.setStagingDir(root.resolve("staging").toString());
        return properties;
    }

    private static Path touch(Path dir, String name) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, "x");
        return file;
    }

    @Test
    void archivedLyricOnlyGroupIsKeptAndCanBeLocated() throws IOException {
        Path partition = Files.createDirectories(root.resolve("archive").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partition, main + ".lrc");
        SongGroupService service = new SongGroupService(properties());

        List<SongGroupService.SongGroup> groups = service.listArchived(null);

        assertEquals(1, groups.size());
        SongGroupService.SongGroup group = groups.getFirst();
        assertEquals(main, group.mainName());
        assertEquals(List.of(main + ".lrc"), group.lyricFiles());
        assertNull(group.videoFile());
        assertNull(group.audioFile());
        assertFalse(group.hasMedia());
        assertEquals(group, service.require("#9超赞", main));
    }

    @Test
    void archivedUnnumberedLyricStillAttachesToVersionedMediaGroup() throws IOException {
        Path partition = Files.createDirectories(root.resolve("archive").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partition, main + "#q41.mp4");
        touch(partition, main + ".lrc");

        List<SongGroupService.SongGroup> groups =
                new SongGroupService(properties()).listArchived(null);

        assertEquals(1, groups.size(), "共享歌词不能因为保留孤儿逻辑多出一组");
        SongGroupService.SongGroup group = groups.getFirst();
        assertEquals(main + "#q41", group.mainName());
        assertEquals(List.of(main + ".lrc"), group.lyricFiles());
        assertTrue(group.hasMedia());
    }

    @Test
    void stagingStillDropsLyricOnlyGroups() throws IOException {
        Path staging = Files.createDirectories(root.resolve("staging"));
        touch(staging, "张三 - 歌（原曲）.lrc");

        assertTrue(new SongGroupService(properties()).listStaging().isEmpty());
    }

    @Test
    void scanDirectoryStillDropsLyricOnlyGroups() throws IOException {
        Path external = Files.createDirectories(root.resolve("external"));
        touch(external, "张三 - 歌（原曲）.lrc");

        assertTrue(new SongGroupService(properties()).scanDirectory(external).isEmpty());
    }
}
