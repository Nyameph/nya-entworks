package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import io.github.Nyameph.nyaentworks.song.entity.SongPlayStat;
import io.github.Nyameph.nyaentworks.song.mapper.SongPlayStatMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 播放次数（{@link SongPlayStatService}）的口径。
 *
 * <p>钉四件事：
 * <ul>
 *   <li>空 mergeKey 直接忽略（不建行、不报错）；</li>
 *   <li>第一次播放<b>建行且 play_count = 1</b>；</li>
 *   <li>已有行时用 {@code play_count = play_count + 1}（<b>不是</b>「读出来 +1 再写回」——
 *       后者在两次上报挨得近时会静默少计，见那段注释）；</li>
 *   <li>批量取次数一次查完，没有记录的不出现在结果里。</li>
 * </ul>
 *
 * <p>不连库：mapper 用 mock，lambda 缓存手工装（同 {@code RhymeWordClassTest}）。
 */
public class SongPlayStatServiceTest {

    private final SongPlayStatMapper mapper = mock(SongPlayStatMapper.class);
    private final SongPlayStatService service = new SongPlayStatService(mapper);

    @BeforeAll
    static void initLambdaCache() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), SongPlayStat.class);
    }

    @Test
    public void record_blankKeyIsIgnored() {
        assertEquals(0, service.record(null));
        assertEquals(0, service.record("   "));
        verify(mapper, never()).insert(any(SongPlayStat.class));
    }

    @Test
    public void record_firstTimeInsertsWithCountOne() {
        when(mapper.selectOne(any())).thenReturn(null);

        assertEquals(1, service.record("  作者|曲名|原曲  "));

        ArgumentCaptor<SongPlayStat> captor = ArgumentCaptor.forClass(SongPlayStat.class);
        verify(mapper).insert(captor.capture());
        SongPlayStat row = captor.getValue();
        assertEquals("作者|曲名|原曲", row.getMergeKey(), "mergeKey 要 trim 后再存");
        assertEquals(1, row.getPlayCount());
        assertNotNull(row.getLastPlayedAt());
    }

    @Test
    public void record_existingIncrementsBySqlAndReturnsNewCount() {
        SongPlayStat existing = new SongPlayStat();
        existing.setId(7L);
        existing.setMergeKey("作者|曲名|原曲");
        existing.setPlayCount(4);
        when(mapper.selectOne(any())).thenReturn(existing);

        assertEquals(5, service.record("作者|曲名|原曲"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<SongPlayStat>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<SongPlayStat> wrapper =
                (LambdaUpdateWrapper<SongPlayStat>) captor.getValue();
        String set = wrapper.getSqlSet();
        assertTrue(set.contains("play_count = play_count + 1"),
                "自增必须写在 SQL 里，不能读出来 +1 再写回：" + set);
        assertTrue(set.contains("last_played_at"),
                "最后一次计入的时间要一起写：" + set);
    }

    @Test
    public void countsBatch_emptyKeysSkipsQuery() {
        assertEquals(Map.of(), service.countsBatch(List.of()));
        assertEquals(Map.of(), service.countsBatch(null));
        verify(mapper, never()).selectList(any());
    }

    @Test
    public void countsBatch_returnsOnlyExistingKeys() {
        SongPlayStat a = new SongPlayStat();
        a.setMergeKey("a");
        a.setPlayCount(3);
        SongPlayStat b = new SongPlayStat();
        b.setMergeKey("b");
        b.setPlayCount(null);   // 老行兜底成 0，不把 null 下发到页面
        when(mapper.selectList(any())).thenReturn(List.of(a, b));

        Map<String, Integer> counts = service.countsBatch(List.of("a", "b", "c"));
        assertEquals(3, counts.get("a"));
        assertEquals(0, counts.get("b"));
        assertEquals(2, counts.size(), "没播过的 mergeKey 不出现在结果里");
        assertTrue(counts.containsKey("a"));
    }
}
