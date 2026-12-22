package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.consts.SongStatus;
import io.github.Nyameph.nyaentworks.song.entity.SongGroup;
import io.github.Nyameph.nyaentworks.song.mapper.SongFileMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongGroupMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongPlayStatMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongTagMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 归档歌曲删到只剩歌词时，数据库镜像仍保留 ACTIVE 组与歌词行，不再误判成 MISSING。
 */
class SongSyncServiceLyricOnlyTest {

    @TempDir
    Path root;

    @Test
    void removingMediaLeavesLyricOnlyGroupActiveInMirror() throws Exception {
        Path archive = Files.createDirectories(root.resolve("archive").resolve("#9超赞"));
        Path staging = Files.createDirectories(root.resolve("staging"));
        String main = "张三 - 歌（原曲）";
        Path media = archive.resolve(main + ".mp3");
        Path lyric = archive.resolve(main + ".lrc");
        Files.writeString(media, "x");
        Files.writeString(lyric, "x");

        SongProperties properties = new SongProperties();
        properties.setSongDir(root.resolve("archive").toString());
        properties.setStagingDir(staging.toString());

        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + root.resolve("lyric-only-sync.db"));
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                    new ClassPathResource("db/nya_entworks.sqlite.sql"));
        }
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(SongGroupMapper.class);
        configuration.addMapper(SongFileMapper.class);
        configuration.addMapper(SongTagMapper.class);
        configuration.addMapper(SongPlayStatMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);

        try (var session = factory.openSession()) {
            var songs = session.getMapper(SongGroupMapper.class);
            var files = session.getMapper(SongFileMapper.class);
            var tags = session.getMapper(SongTagMapper.class);
            var plays = session.getMapper(SongPlayStatMapper.class);
            var sync = new SongSyncService(new SongGroupService(properties), songs, files, tags, plays);

            sync.sync();
            session.commit();
            SongGroup before = songs.selectList(null).getFirst();
            assertEquals(SongStatus.ACTIVE, before.getStatus());
            assertEquals(2, files.selectList(null).size());

            Files.delete(media);
            sync.sync();
            session.commit();

            SongGroup after = songs.selectById(before.getId());
            assertNotNull(after, "只剩歌词时不能把归档歌曲镜像行删掉");
            assertEquals(SongStatus.ACTIVE, after.getStatus());
            List<String> fileNames = files.selectList(null).stream()
                    .peek(file -> assertEquals(after.getId(), file.getSongId()))
                    .map(file -> file.fullName())
                    .toList();
            assertEquals(List.of(main + ".lrc"), fileNames);
        }
    }
}
