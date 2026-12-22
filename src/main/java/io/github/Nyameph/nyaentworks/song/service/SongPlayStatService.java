package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.github.Nyameph.nyaentworks.song.entity.SongPlayStat;
import io.github.Nyameph.nyaentworks.song.mapper.SongPlayStatMapper;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 已归档歌曲的播放次数（需求：统计播放次数，仅统计已归档歌曲）。
 *
 * <p><b>口径在两边各一半</b>：
 * <ul>
 *   <li><b>前端</b>（{@code songplayer.js}）量「当次播放」累计了多久 —— 它才知道
 *       {@code <video>} 此刻在播还是暂停、是不是拖了进度条；只对<b>已归档</b>的歌
 *       （播放浮层里 variant 的 {@code partitionName} 非空）上报；</li>
 *   <li><b>后端</b>（这里）只做一件事：收到一次「结算」就 {@code +1}。
 *       <b>一次当次播放最多 +1</b>（用户口径）：前端满 {@link #MIN_PLAY_SECONDS} 秒
 *       立刻上报一次并置位，之后关浮层 / 切下一首都不再报，所以这里不按秒数累加。</li>
 * </ul>
 *
 * <p>为什么不校验「已归档」：已归档列表是 {@code SongGroupService#listArchived} 现扫磁盘
 * 得来的，不依赖 {@code song_group} 镜像表；拿镜像表当闸门，用户没同步过就会漏计。
 * 所以判定放在拿到 {@code partitionName} 的那一侧（前端），这里只要求 mergeKey 非空。
 *
 * <p>key 用 {@code merge_key} 而不是 {@code song_group.id} —— 镜像表同步会整表重建，
 * id 不稳（同 {@code SongTagService} 的理由）。
 */
@Service
@RequiredArgsConstructor
public class SongPlayStatService {

    /** 一次「当次播放」要累计播满多少秒才计一次 */
    public static final int MIN_PLAY_SECONDS = 30;

    private final SongPlayStatMapper playStatMapper;

    /**
     * 给一首歌计一次播放。没有行就建一行（{@code play_count = 1}），有就 {@code +1}。
     *
     * @param mergeKey 归并键（后端下发的 {@code MergedSongRow.mergeKey}）；空白直接忽略
     * @return 计入之后的次数（{@code mergeKey} 空白时返回 0）
     */
    @Transactional
    public int record(String mergeKey) {
        String key = StringUtils.trimToNull(mergeKey);
        if (key == null) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        SongPlayStat row = playStatMapper.selectOne(Wrappers.<SongPlayStat>lambdaQuery()
                .eq(SongPlayStat::getMergeKey, key));
        if (row == null) {
            row = new SongPlayStat();
            row.setMergeKey(key);
            row.setPlayCount(1);
            row.setLastPlayedAt(now);
            playStatMapper.insert(row);
            return 1;
        }
        // 用 setSql 自增而不是「读出来 +1 再整行写回」：两次上报挨得很近时，
        // 后者会把前一次的增量覆盖掉（静默少计）
        playStatMapper.update(null, Wrappers.<SongPlayStat>lambdaUpdate()
                .eq(SongPlayStat::getId, row.getId())
                .setSql("play_count = play_count + 1")
                .set(SongPlayStat::getLastPlayedAt, now)
                .set(SongPlayStat::getUpdateTime, now));
        return (row.getPlayCount() == null ? 0 : row.getPlayCount()) + 1;
    }

    /**
     * 批量取次数，列表页一次查完（同 {@code SongTagService#listTagsBatch}）。
     *
     * @return mergeKey → 次数；没播过的不出现在结果里
     */
    public Map<String, Integer> countsBatch(Collection<String> mergeKeys) {
        if (mergeKeys == null || mergeKeys.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        for (SongPlayStat row : playStatMapper.selectList(Wrappers.<SongPlayStat>lambdaQuery()
                .in(SongPlayStat::getMergeKey, mergeKeys))) {
            result.put(row.getMergeKey(), row.getPlayCount() == null ? 0 : row.getPlayCount());
        }
        return result;
    }
}
