package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.Nyameph.nyaentworks.song.entity.SongArtistAlias;
import io.github.Nyameph.nyaentworks.song.mapper.SongArtistAliasMapper;
import io.github.Nyameph.nyaentworks.song.service.SongGroupService.SongGroup;
import io.github.Nyameph.nyaentworks.song.util.SongNameParser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class SongArtistAliasService {
    private final SongArtistAliasMapper mapper;
    private final SongGroupService groupService;

    public List<SongArtistAlias> list(String artist) {
        String key = requireKey(artist);
        return mapper.selectList(Wrappers.<SongArtistAlias>lambdaQuery()
                .eq(SongArtistAlias::getArtistKey, key)
                .orderByAsc(SongArtistAlias::getAliasName));
    }

    public SongArtistAlias findByAlias(String alias) {
        String aliasKey = requireKey(alias);
        return mapper.selectOne(Wrappers.<SongArtistAlias>lambdaQuery()
                .eq(SongArtistAlias::getAliasKey, aliasKey).last("LIMIT 1"));
    }

    @Transactional(rollbackFor = Exception.class)
    public List<SongArtistAlias> replace(String artist, List<String> aliases) {
        String key = requireKey(artist);
        Map<String, String> aliasesByKey = new LinkedHashMap<>();
        if (aliases != null) {
            for (String alias : aliases) {
                String name = requireName(alias);
                aliasesByKey.putIfAbsent(requireKey(name), name);
            }
        }
        List<String> normalized = List.copyOf(aliasesByKey.values());
        Map<String, String> currentNames = currentArtistNames();
        for (String alias : normalized) {
            String aliasKey = requireKey(alias);
            if (aliasKey.equals(key)) {
                throw new IllegalArgumentException("别名不能与作者当前名相同：「" + alias + "」");
            }
            String currentName = currentNames.get(aliasKey);
            if (currentName != null && !aliasKey.equals(key)) {
                throw new IllegalArgumentException("「" + alias + "」是作者「" + currentName + "」的当前名");
            }
            SongArtistAlias duplicate = mapper.selectOne(Wrappers.<SongArtistAlias>lambdaQuery()
                    .eq(SongArtistAlias::getAliasKey, aliasKey).last("LIMIT 1"));
            if (duplicate != null && !duplicate.getArtistKey().equals(key)) {
                throw new IllegalArgumentException("别名已被作者「" + duplicate.getArtistKey() + "」使用：" + alias);
            }
        }
        mapper.delete(Wrappers.<SongArtistAlias>lambdaQuery().eq(SongArtistAlias::getArtistKey, key));
        for (String alias : normalized) {
            String aliasKey = requireKey(alias);
            SongArtistAlias row = new SongArtistAlias();
            row.setArtistKey(key);
            row.setAliasName(alias);
            row.setAliasKey(aliasKey);
            mapper.insert(row);
        }
        return list(artist);
    }

    @Transactional(rollbackFor = Exception.class)
    public void renamed(String oldName, String newName) {
        renamed(oldName, newName, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void renamed(String oldName, String newName, String releasedAlias) {
        String oldKey = requireKey(oldName);
        String newKey = requireKey(newName);
        if (releasedAlias != null) {
            mapper.delete(Wrappers.<SongArtistAlias>lambdaQuery()
                    .eq(SongArtistAlias::getAliasKey, requireKey(releasedAlias)));
        }
        if (oldKey.equals(newKey)) {
            return;
        }
        List<SongArtistAlias> aliases = mapper.selectList(Wrappers.<SongArtistAlias>lambdaQuery()
                .eq(SongArtistAlias::getArtistKey, oldKey));
        for (SongArtistAlias alias : aliases) {
            SongArtistAlias existing = findByAlias(alias.getAliasName());
            if (existing != null && !existing.getArtistKey().equals(oldKey)
                    && !existing.getArtistKey().equals(newKey)) {
                throw new IllegalArgumentException("作者别名已属于其他作者：「" + alias.getAliasName() + "」");
            }
        }
        mapper.delete(Wrappers.<SongArtistAlias>lambdaQuery().eq(SongArtistAlias::getArtistKey, oldKey));
        for (SongArtistAlias alias : aliases) {
            if (!alias.getAliasKey().equals(oldKey) && !alias.getAliasKey().equals(newKey)) {
                SongArtistAlias existing = findByAlias(alias.getAliasName());
                if (existing == null) {
                    alias.setArtistKey(newKey);
                    mapper.insert(alias);
                }
            }
        }
        if (mapper.selectCount(Wrappers.<SongArtistAlias>lambdaQuery()
                .eq(SongArtistAlias::getAliasKey, oldKey)) == 0) {
            SongArtistAlias oldNameAlias = new SongArtistAlias();
            oldNameAlias.setArtistKey(newKey);
            oldNameAlias.setAliasName(oldName.trim());
            oldNameAlias.setAliasKey(oldKey);
            mapper.insert(oldNameAlias);
        }
    }

    public static String requireName(String value) {
        String name = value == null ? "" : value.trim();
        if (name.isBlank() || name.length() > 200 || name.indexOf('&') >= 0 || name.indexOf('#') >= 0
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入有效的作者别名，且不能含 &、# 或控制字符");
        }
        return name;
    }

    private static String requireKey(String value) {
        String key = SongNameParser.originalKey(value);
        if (key == null) {
            throw new IllegalArgumentException("作者名不能为空");
        }
        return key;
    }

    private Map<String, String> currentArtistNames() {
        Map<String, String> names = new LinkedHashMap<>();
        for (SongGroup group : groupService.listArchived(null)) {
            addArtists(names, group);
        }
        for (SongGroup group : groupService.listStaging()) {
            addArtists(names, group);
        }
        return names;
    }

    private static void addArtists(Map<String, String> names, SongGroup group) {
        if (group.name() == null || !group.name().parsed()) {
            return;
        }
        for (String artist : group.name().artists()) {
            names.putIfAbsent(requireKey(artist), artist);
        }
    }
}
