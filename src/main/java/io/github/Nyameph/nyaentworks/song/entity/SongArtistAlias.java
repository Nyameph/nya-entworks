package io.github.Nyameph.nyaentworks.song.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("song_artist_alias")
public class SongArtistAlias {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String artistKey;
    private String aliasName;
    private String aliasKey;
}
