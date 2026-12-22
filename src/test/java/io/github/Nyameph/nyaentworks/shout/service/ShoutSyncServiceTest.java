package io.github.Nyameph.nyaentworks.shout.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.github.Nyameph.nyaentworks.shout.consts.ShoutFileType;
import io.github.Nyameph.nyaentworks.shout.consts.ShoutStatus;
import io.github.Nyameph.nyaentworks.shout.entity.ShoutFile;
import io.github.Nyameph.nyaentworks.shout.entity.ShoutGroup;
import io.github.Nyameph.nyaentworks.shout.mapper.ShoutFileMapper;
import io.github.Nyameph.nyaentworks.shout.mapper.ShoutGroupMapper;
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
 * 喊麦归档镜像同步。
 */
public class ShoutSyncServiceTest {

    private final ShoutGroupService groupService = mock(ShoutGroupService.class);
    private final ShoutGroupMapper groupMapper = mock(ShoutGroupMapper.class);
    private final ShoutFileMapper fileMapper = mock(ShoutFileMapper.class);
    private final ShoutSyncService service = new ShoutSyncService(groupService, groupMapper, fileMapper);

    @TempDir
    Path tempDir;

    @BeforeAll
    static void initLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, ShoutGroup.class);
        TableInfoHelper.initTableInfo(assistant, ShoutFile.class);
    }

    @Test
    public void caseOnlyRenameUpdatesExistingRowFoundByDatabaseCollation() {
        String lowerMain = "美女奶（number nine）";
        String upperMain = "美女奶（Number Nine）";
        String upperFile = upperMain + ".mp3";

        ShoutGroupService.ShoutGroup group = new ShoutGroupService.ShoutGroup(
                tempDir.toString(), "#7佳作", 7, upperMain, null, upperFile, List.of());
        when(groupService.archivedRoot()).thenReturn(tempDir.toString());
        when(groupService.listArchived(null)).thenReturn(List.of(group));

        ShoutGroup storedGroup = new ShoutGroup();
        storedGroup.setId(88L);
        storedGroup.setPartitionName("#7佳作");
        storedGroup.setMainName(upperMain);
        storedGroup.setStatus(ShoutStatus.ACTIVE);
        when(groupMapper.selectOne(any())).thenReturn(storedGroup);
        when(groupMapper.selectList(any())).thenReturn(List.of());

        ShoutFile oldRow = new ShoutFile();
        oldRow.setId(99L);
        oldRow.setShoutId(88L);
        oldRow.setMainName(lowerMain);
        oldRow.setSuffix(".mp3");
        oldRow.setFileType(ShoutFileType.AUDIO);
        oldRow.setSortOrder(0);
        when(fileMapper.selectList(any())).thenReturn(List.of(oldRow));
        when(fileMapper.selectOne(any())).thenReturn(oldRow);

        ShoutSyncService.SyncResult result = service.sync();

        verify(fileMapper).selectOne(any());
        verify(fileMapper, never()).insert(any(ShoutFile.class));
        verify(fileMapper).updateById(oldRow);
        assertEquals(0, result.filesInserted());
        assertEquals(1, result.filesUpdated());
        assertEquals(0, result.filesDeleted());
        assertEquals(upperMain, oldRow.getMainName());
        assertEquals(".mp3", oldRow.getSuffix());
    }
}
