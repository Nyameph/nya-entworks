package io.github.Nyameph.nyaentworks.song.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 已归档歌曲的播放次数（DB-only，磁盘表达不出来）。
 *
 * <p>key = {@code merge_key}（与 {@code SongNameParser.mergeKey} / {@code song_tag} 同源）。
 * <b>不按 {@code song_group.id}</b>：{@code song_group} 是磁盘镜像，同步会整表重建，
 * id 不稳；merge_key 才是这一行在页面上的身份。
 *
 * <p>口径：只有已归档的歌才计数（待打分区不记）；一次「当次播放」最多 +1 ——
 * 累计播放满 30 秒记一次，之后播多久都不再记。判定在
 * {@link io.github.Nyameph.nyaentworks.song.service.SongPlayStatService}，
 * 前端只负责量出「这一次播了多久」。
 */
@Data
@TableName("song_play_stat")
@Schema(name = "SongPlayStat", description = "已归档歌曲播放次数")
public class SongPlayStat implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 自增主键。全局 {@code id-type: input}，必须显式 AUTO */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @Schema(description = "归一化合并键，与 SongNameParser.mergeKey 同源")
    private String mergeKey;

    @Schema(description = "累计播放次数（一次当次播放最多 +1）")
    private Integer playCount;

    @Schema(description = "最后一次计入的时间")
    private LocalDateTime lastPlayedAt;

    @Schema(description = "创建时间")
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @Schema(description = "更新时间")
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
