package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.github.Nyameph.nyaentworks.song.consts.SongFileType;
import io.github.Nyameph.nyaentworks.song.consts.SongStatus;
import io.github.Nyameph.nyaentworks.song.entity.SongFile;
import io.github.Nyameph.nyaentworks.song.entity.SongGroup;
import io.github.Nyameph.nyaentworks.song.mapper.SongFileMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongGroupMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongPlayStatMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongTagMapper;
import io.github.Nyameph.nyaentworks.song.util.SongNameParser;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 歌曲归档镜像同步。
 */
public class SongSyncServiceTest {

    private final SongGroupService groupService = mock(SongGroupService.class);
    private final SongGroupMapper songGroupMapper = mock(SongGroupMapper.class);
    private final SongFileMapper songFileMapper = mock(SongFileMapper.class);
    private final SongTagMapper songTagMapper = mock(SongTagMapper.class);
    private final SongPlayStatMapper songPlayStatMapper = mock(SongPlayStatMapper.class);
    private final SongSyncService service = new SongSyncService(
            groupService, songGroupMapper, songFileMapper, songTagMapper, songPlayStatMapper);

    @TempDir
    Path tempDir;

    @BeforeAll
    static void initLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, SongGroup.class);
        TableInfoHelper.initTableInfo(assistant, SongFile.class);
    }

    @Test
    public void caseOnlyRenameUpdatesExistingRowFoundByDatabaseCollation() {
        String lowerMain = "kinray7 & 曼曼 - 美女奶（number nine）";
        String upperMain = "kinray7 & 曼曼 - 美女奶（Number Nine）";
        String upperFile = upperMain + ".mp3";

        SongGroupService.SongGroup variant = new SongGroupService.SongGroup(
                tempDir.toString(), "#7佳作", 7, upperMain,
                SongNameParser.parse(upperMain), null, upperFile, List.of());
        when(groupService.archivedRoot()).thenReturn(tempDir.toString());
        when(groupService.listArchived(null)).thenReturn(List.of(variant));

        SongGroup storedGroup = new SongGroup();
        storedGroup.setId(38L);
        storedGroup.setPartitionName("#7佳作");
        storedGroup.setMergeKey(SongNameParser.mergeKey(SongNameParser.parse(upperMain), upperMain));
        storedGroup.setStatus(SongStatus.ACTIVE);
        when(songGroupMapper.selectOne(any())).thenReturn(storedGroup);
        when(songGroupMapper.selectList(any())).thenReturn(List.of());

        SongFile oldRow = new SongFile();
        oldRow.setId(3077L);
        oldRow.setSongId(38L);
        oldRow.setMainName(lowerMain);
        oldRow.setSuffix(".mp3");
        oldRow.setFileType(SongFileType.AUDIO);
        oldRow.setVariantSort(0);
        oldRow.setSortOrder(0);
        when(songFileMapper.selectList(any())).thenReturn(List.of(oldRow));
        when(songFileMapper.selectOne(any())).thenReturn(oldRow);

        SongSyncService.SyncResult result = service.sync();

        verify(songFileMapper).selectOne(any());
        verify(songFileMapper, never()).insert(any(SongFile.class));
        verify(songFileMapper).updateById(oldRow);
        assertEquals(0, result.filesInserted());
        assertEquals(1, result.filesUpdated());
        assertEquals(0, result.filesDeleted());
        assertEquals(upperMain, oldRow.getMainName());
        assertEquals(".mp3", oldRow.getSuffix());
    }
}
