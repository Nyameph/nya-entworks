package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.common.file.GroupFileOps;
import io.github.Nyameph.nyaentworks.common.file.GroupFileOps.FileMove;
import io.github.Nyameph.nyaentworks.common.file.GroupFileOps.GroupPlan;
import io.github.Nyameph.nyaentworks.common.fileop.FileOpRecorder;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpLevel;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpModule;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpType;
import io.github.Nyameph.nyaentworks.song.service.SongGroupService.SongGroup;
import io.github.Nyameph.nyaentworks.song.util.SongName;
import io.github.Nyameph.nyaentworks.song.util.SongNameParser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class SongArtistRenameService {
    private final SongGroupService groupService;
    private final SongSyncService syncService;
    private final SongArtistAliasService aliasService;

    public record Request(String artist, String newName, String resolution) {
        public Request(String artist, String newName) {
            this(artist, newName, null);
        }
    }

    record ArchivedRename(String partition, String oldKey, String newKey,
                          String oldMain, String newMain) {
    }

    private record Batch(GroupPlan plan, List<ArchivedRename> archived, Map<String, String> keys,
                         String effectiveName, String releasedAlias) {
    }

    public GroupPlan plan(Request request) {
        return prepare(request).plan();
    }

    @Transactional(rollbackFor = Exception.class)
    public SongArchiveService.GroupApplyResult apply(Request request) {
        Batch batch = prepare(request);
        GroupPlan plan = batch.plan();
        GroupFileOps.requireExecutable(plan);
        int moved;
        try {
            moved = GroupFileOps.moveAll(plan.moves());
        } catch (RuntimeException failure) {
            recordFailure(failure);
            throw failure;
        }
        int updatedTgFiles = 0;
        try {
            syncService.syncArtistRename(batch.archived(), batch.keys());
            aliasService.renamed(request.artist(), batch.effectiveName(), batch.releasedAlias());
        } catch (RuntimeException writeFailed) {
            List<FileMove> reverse = plan.moves().reversed().stream()
                    .map(move -> new FileMove(move.toFileName(), move.toPath(),
                            move.fileName(), move.fromPath(), null))
                    .toList();
            List<String> restoreErrors = new ArrayList<>();
            restore(() -> GroupFileOps.moveAll(reverse), writeFailed, restoreErrors);
            String recovery = restoreErrors.isEmpty() ? "已恢复原文件名和关联记录。"
                    : "恢复失败：" + String.join("；", restoreErrors) + "。";
            IllegalStateException failure = new IllegalStateException("歌曲记录更新失败。"
                    + recovery + writeFailed.getMessage(), writeFailed);
            recordFailure(failure);
            throw failure;
        }
        FileOpRecorder.recordPlan(FileOpModule.SONG, plan, FileOpLevel.GROUP);
        return new SongArchiveService.GroupApplyResult("RENAME", plan.mainName(), null,
                plan.toMainName(), moved, true);
    }

    private static void restore(Runnable rollback, RuntimeException writeFailed, List<String> errors) {
        try {
            rollback.run();
        } catch (RuntimeException restoreFailed) {
            writeFailed.addSuppressed(restoreFailed);
            errors.add(restoreFailed.getMessage());
        }
    }

    private static void recordFailure(RuntimeException failure) {
        FileOpRecorder.recordFailure(FileOpModule.SONG, FileOpType.MOVE, FileOpLevel.GROUP,
                null, null, failure.getMessage());
    }

    private Batch prepare(Request request) {
        String oldArtist = request.artist();
        String oldKey = SongNameParser.originalKey(oldArtist);
        if (oldKey == null) {
            throw new IllegalArgumentException("原作者名不能为空");
        }
        String requestedName = requireArtistName(request.newName());
        String requestedKey = SongNameParser.originalKey(requestedName);
        List<SongGroup> groups = scanSongs();
        String currentOwner = requestedKey.equals(oldKey) ? null : findCurrentArtist(groups, requestedKey);
        var aliasOwner = aliasService.findByAlias(requestedName);
        String aliasOwnerName = aliasOwner == null || aliasOwner.getArtistKey().equals(oldKey)
                ? null : findCurrentArtist(groups, aliasOwner.getArtistKey());
        String newArtist = requestedName;
        String releasedAlias = null;
        if (currentOwner != null) {
            if (!"MERGE".equals(request.resolution())) {
                return blocked(oldArtist, requestedName,
                        "ARTIST_CURRENT_CONFLICT|" + currentOwner);
            }
        } else if (aliasOwnerName != null) {
            if ("MERGE".equals(request.resolution())) {
                newArtist = aliasOwnerName;
            } else if ("TAKE_ALIAS".equals(request.resolution())) {
                releasedAlias = requestedName;
            } else {
                return blocked(oldArtist, requestedName,
                        "ARTIST_ALIAS_CONFLICT|" + aliasOwnerName + "|" + requestedName);
            }
        } else if (request.resolution() != null) {
            throw new IllegalArgumentException("作者名称冲突状态已变化，请重新预览");
        }
        String newKey = SongNameParser.originalKey(newArtist);
        List<FileMove> moves = new ArrayList<>();
        List<ArchivedRename> archived = new ArrayList<>();
        Map<String, String> keys = new LinkedHashMap<>();
        Map<String, String> sourceOfTarget = new HashMap<>();
        Map<Path, Map<String, List<String>>> filesByDir = new HashMap<>();
        Set<String> targetPaths = new HashSet<>();
        for (SongGroup group : groups) {
            SongName name = group.name();
            if (!name.parsed() || name.artists().stream()
                    .noneMatch(artist -> oldKey.equals(SongNameParser.originalKey(artist)))) {
                continue;
            }
            List<String> artists = replaceArtist(name.artists(), oldKey, newKey, newArtist);
            if (artists.equals(name.artists())) {
                continue;
            }
            String newMain = SongNameParser.replaceArtists(group.mainName(), artists);
            SongName renamed = SongNameParser.parse(newMain);
            if (!renamed.artists().equals(artists) || !name.title().equals(renamed.title())) {
                throw new IllegalArgumentException("新作者名会改变歌曲文件名的解析结果：「" + newMain + "」");
            }
            String fromKey = SongNameParser.mergeKey(name, group.mainName());
            String toKey = SongNameParser.mergeKey(renamed, newMain);
            String previousSource = sourceOfTarget.putIfAbsent(toKey, fromKey);
            if (previousSource != null && !previousSource.equals(fromKey)) {
                return blocked(oldArtist, newArtist, "改名后会与另一首歌曲合并：「" + newMain + "」");
            }
            if (!fromKey.equals(toKey)) {
                keys.put(fromKey, toKey);
            }
            Path dir = group.dir().toAbsolutePath().normalize();
            List<String> files = filesByDir.computeIfAbsent(dir, groupService::scanFileNames)
                    .get(group.mainName());
            if (files == null || !files.containsAll(group.allFiles())) {
                return blocked(oldArtist, newArtist, "扫描期间文件有变动，请重新预览：「" + group.mainName() + "」");
            }
            for (FileMove move : GroupFileOps.planMoves(files.stream().sorted().toList(), dir, dir, newMain)) {
                if (!targetPaths.add(move.toPath().toLowerCase(Locale.ROOT))) {
                    return blocked(oldArtist, newArtist, "多个文件将改成同一个名字：「" + move.toPath() + "」");
                }
                moves.add(move);
            }
            if (group.partitionName() != null) {
                archived.add(new ArchivedRename(group.partitionName(), fromKey, toKey, group.mainName(), newMain));
            }
        }
        if (moves.isEmpty()) {
            return blocked(oldArtist, newArtist, "没有需要改名的歌曲文件");
        }
        moves.sort(Comparator.comparing(FileMove::fromPath));
        return new Batch(new GroupPlan("RENAME", oldArtist, null, newArtist, moves, null), archived, keys,
                newArtist, releasedAlias);
    }

    private List<SongGroup> scanSongs() {
        List<SongGroup> groups = new ArrayList<>();
        String archive = groupService.archivedRoot();
        if (!archive.isBlank()) {
            requireReadableRoot(Path.of(archive));
            groups.addAll(groupService.listArchived(null));
        }
        Path staging = groupService.stagingRoot();
        if (!staging.toString().isBlank()) {
            requireReadableRoot(staging);
            groups.addAll(groupService.listStaging());
        }
        return groups;
    }

    private static void requireReadableRoot(Path root) {
        if (!Files.isDirectory(root) || !Files.isReadable(root)) {
            throw new IllegalStateException("歌曲目录不可读：「" + root + "」");
        }
    }

    private static String findCurrentArtist(List<SongGroup> groups, String key) {
        return groups.stream().filter(group -> group.name() != null && group.name().parsed())
                .flatMap(group -> group.name().artists().stream())
                .filter(artist -> key.equals(SongNameParser.originalKey(artist)))
                .findFirst().orElse(null);
    }

    private static String requireArtistName(String value) {
        // 在完整文件名中校验，作者名可以包含结尾的点（例如艺名 A.）。
        String artist = value == null ? "" : value.trim();
        if (artist.isBlank() || artist.indexOf('&') >= 0 || artist.indexOf('#') >= 0
                || artist.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入一个有效的作者名，且不能含 &、# 或控制字符");
        }
        GroupFileOps.requireMainName(artist + " - 曲名");
        return artist;
    }

    private static List<String> replaceArtist(List<String> artists, String oldKey, String newKey, String newArtist) {
        List<String> result = new ArrayList<>(artists.size());
        boolean hasNewArtist = !oldKey.equals(newKey) && artists.stream()
                .anyMatch(artist -> newKey.equals(SongNameParser.originalKey(artist)));
        boolean alreadyAdded = false;
        for (String artist : artists) {
            String key = SongNameParser.originalKey(artist);
            if (oldKey.equals(key) && hasNewArtist) {
                continue;
            }
            if (!oldKey.equals(key) && !newKey.equals(key)) {
                result.add(artist);
            } else if (!alreadyAdded) {
                result.add(newArtist);
                alreadyAdded = true;
            }
        }
        return result;
    }

    private static Batch blocked(String oldArtist, String newArtist, String reason) {
        return new Batch(new GroupPlan("RENAME", oldArtist, null, newArtist, List.of(), reason),
                List.of(), Map.of(), newArtist, null);
    }
}
