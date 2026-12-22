package io.github.Nyameph.nyaentworks.song.audio;

import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.entity.SongOriginalSetting;
import io.github.Nyameph.nyaentworks.song.service.SongSettingService;
import io.github.Nyameph.nyaentworks.song.service.SongTemplateService;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 本地原曲音频指纹索引。
 *
 * <p>每首原曲按「伴奏 &gt; 原曲 &gt; 样例」选择第一份真实存在的媒体。索引落在一个
 * 可随时删除的本地缓存里，并记录文件大小与修改时间；原曲文件变化时只重算那一首。
 * 用户确认的原曲归属不写在这里，而是仍由歌曲文件名里的显式原曲括号表达。
 */
@Service
@RequiredArgsConstructor
public class SongOriginalFingerprintService {

    private static final Logger log = LoggerFactory.getLogger(SongOriginalFingerprintService.class);
    private static final int MAGIC = 0x4E454652; // NEFR
    private static final int FILE_VERSION = 1;
    private static final int QUERY_MAX_SECONDS = 60;

    private final SongProperties properties;
    private final SongSettingService settingService;
    private final SongTemplateService templateService;
    private final AudioSignalReader signalReader;

    /** 进程内缓存；文件变化后由下一次 ensureIndex 覆盖。 */
    private volatile Map<Long, Entry> cachedEntries;
    /** 原曲集合不变时反复识曲共用；任一原曲文件变化时置空后重建。 */
    private volatile AudioFingerprintMatcher.SearchIndex cachedSearchIndex;

    @FunctionalInterface
    public interface Progress {
        void report(int done, int total, String message);
    }

    public record BuildResult(int usableOriginals, int reused, int rebuilt,
                              int removed, int sourceErrors) {
    }

    /**
     * Stable stamp of the persisted original-fingerprint index. A changed file
     * invalidates audio-review checkpoints that depended on this index.
     */
    public String indexStamp() {
        Path file = indexFile();
        try {
            if (!Files.isRegularFile(file)) {
                return "missing";
            }
            return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return "error";
        }
    }

    /**
     * 一个原曲索引项。
     *
     * @param sourceType accompaniment / original / demo
     * @param sourceFile 原曲目录内的文件名，用于解释命中的是哪份素材
     */
    public record Entry(long originalId, String originalTitle, String artist,
                        String sourceType, String sourceFile, String sourcePath,
                        long fileSize, long modifiedMillis,
                        AudioFingerprint.Fingerprint fingerprint) {
    }

    public synchronized BuildResult ensureIndex(Progress progress) {
        List<SongOriginalSetting> originals = settingService.allOriginals();
        Map<Long, Entry> previous = cachedEntries != null ? cachedEntries : loadIndex();
        Map<Long, Entry> next = new LinkedHashMap<>();
        SongTemplateService.DirIndex dirIndex = templateService.scanDirIndex();
        int reused = 0;
        int rebuilt = 0;
        int errors = 0;
        List<PendingBuild> pending = new ArrayList<>();

        for (int i = 0; i < originals.size(); i++) {
            SongOriginalSetting original = originals.get(i);
            Source source = sourceOf(original, dirIndex);
            if (progress != null) {
                progress.report(i, originals.size(),
                        "检查原曲指纹 " + (i + 1) + "/" + originals.size()
                                + "：" + StringUtils.defaultIfBlank(original.getRawName(), "未命名"));
            }
            if (source == null || original.getId() == null) {
                continue;
            }
            try {
                long size = Files.size(source.path());
                long modified = Files.getLastModifiedTime(source.path()).toMillis();
                Entry old = previous.get(original.getId());
                if (sameSource(old, source, size, modified)) {
                    next.put(original.getId(), old);
                    reused++;
                    continue;
                }
                pending.add(new PendingBuild(original, source, size, modified));
            } catch (Exception e) {
                errors++;
                log.warn("原曲指纹生成失败：{} / {}：{}",
                        original.getRawName(), source.path(), e.getMessage());
            }
        }

        if (!pending.isEmpty()) {
            int threads = Math.max(2, Math.min(6,
                    Runtime.getRuntime().availableProcessors() - 1));
            try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
                List<Future<Entry>> futures = new ArrayList<>(pending.size());
                for (PendingBuild item : pending) {
                    futures.add(pool.submit(() -> buildEntry(item)));
                }
                for (int i = 0; i < futures.size(); i++) {
                    PendingBuild item = pending.get(i);
                    try {
                        Entry entry = futures.get(i).get();
                        if (entry == null) {
                            errors++;
                        } else {
                            next.put(entry.originalId(), entry);
                            rebuilt++;
                        }
                    } catch (Exception e) {
                        errors++;
                        Throwable cause = e.getCause() == null ? e : e.getCause();
                        log.warn("原曲指纹生成失败：{} / {}：{}",
                                item.original().getRawName(), item.source().path(),
                                cause.getMessage());
                    }
                    if (progress != null) {
                        int done = originals.size() - pending.size() + i + 1;
                        progress.report(done, originals.size(),
                                "生成原曲指纹 " + (i + 1) + "/" + futures.size()
                                        + "：" + item.original().getRawName());
                    }
                }
            }
        }

        int removed = (int) previous.keySet().stream()
                .filter(id -> !next.containsKey(id))
                .count();
        if (rebuilt > 0 || removed > 0 || !Files.isRegularFile(indexFile())) {
            saveIndex(next.values());
        }
        cachedEntries = Map.copyOf(next);
        if (rebuilt > 0 || removed > 0 || cachedSearchIndex == null) {
            if (progress != null) {
                progress.report(originals.size(), originals.size(),
                        "准备候选索引…");
            }
            List<AudioFingerprintMatcher.LibraryTrack> library = next.values().stream()
                    .sorted(Comparator.comparingLong(Entry::originalId))
                    .map(e -> new AudioFingerprintMatcher.LibraryTrack(
                            e.originalId(), StringUtils.defaultString(e.originalTitle()),
                            e.fingerprint()))
                    .toList();
            cachedSearchIndex = AudioFingerprintMatcher.SearchIndex.build(library);
        }
        if (progress != null) {
            progress.report(originals.size(), originals.size(),
                    "原曲指纹索引就绪：" + next.size() + " 首");
        }
        return new BuildResult(next.size(), reused, rebuilt, removed, errors);
    }

    /**
     * 对一份未归档媒体找候选。返回结果按覆盖率降序，调用方负责截取与展示。
     */
    public List<AudioFingerprintMatcher.Match> match(Path query, int limit) throws IOException {
        Map<Long, Entry> entries = cachedEntries == null ? loadIndex() : cachedEntries;
        cachedEntries = entries;
        if (entries.isEmpty()) {
            return List.of();
        }
        float[] pcm = signalReader.readMono(query, QUERY_MAX_SECONDS);
        AudioFingerprint.Fingerprint fingerprint =
                AudioFingerprint.compute(pcm, AudioSignalReader.SAMPLE_RATE);
        AudioFingerprintMatcher.SearchIndex searchIndex = cachedSearchIndex;
        if (searchIndex == null) {
            synchronized (this) {
                searchIndex = cachedSearchIndex;
                if (searchIndex == null) {
                    List<AudioFingerprintMatcher.LibraryTrack> library =
                            entries.values().stream()
                                    .sorted(Comparator.comparingLong(Entry::originalId))
                                    .map(e -> new AudioFingerprintMatcher.LibraryTrack(
                                            e.originalId(),
                                            StringUtils.defaultString(e.originalTitle()),
                                            e.fingerprint()))
                                    .toList();
                    searchIndex = AudioFingerprintMatcher.SearchIndex.build(library);
                    cachedSearchIndex = searchIndex;
                }
            }
        }
        List<AudioFingerprintMatcher.Match> ranked = searchIndex.rank(fingerprint);
        return ranked.stream().limit(Math.max(1, limit)).toList();
    }

    private Entry buildEntry(PendingBuild item) throws IOException {
        float[] pcm = signalReader.readMono(item.source().path());
        AudioFingerprint.Fingerprint fingerprint =
                AudioFingerprint.compute(pcm, AudioSignalReader.SAMPLE_RATE);
        if (fingerprint.empty()) {
            return null;
        }
        SongOriginalSetting original = item.original();
        return new Entry(original.getId(), original.getRawName(), original.getArtist(),
                item.source().type(), item.source().fileName(),
                item.source().path().toString(), item.size(), item.modified(),
                fingerprint);
    }

    public Entry entry(long originalId) {
        Map<Long, Entry> entries = cachedEntries == null ? loadIndex() : cachedEntries;
        return entries.get(originalId);
    }

    private Source sourceOf(SongOriginalSetting original,
                            SongTemplateService.DirIndex dirIndex) {
        if (original == null || original.getId() == null) {
            return null;
        }
        List<CandidateSource> candidates = List.of(
                new CandidateSource("accompaniment", original.getAccompanimentFileName()),
                new CandidateSource("original", original.getOriginalFileName()),
                new CandidateSource("demo", original.getDemoFileName()));
        for (CandidateSource candidate : candidates) {
            if (StringUtils.isBlank(candidate.fileName())) {
                continue;
            }
            Path path = dirIndex.resolveFile(
                    original.getRawName(), original.getArtist(), candidate.fileName());
            if (path != null && Files.isRegularFile(path)) {
                return new Source(candidate.type(), candidate.fileName(),
                        path.toAbsolutePath().normalize());
            }
        }
        return null;
    }

    private static boolean sameSource(Entry old, Source source, long size, long modified) {
        return old != null
                && old.fileSize() == size
                && old.modifiedMillis() == modified
                && old.sourceType().equals(source.type())
                && old.sourceFile().equals(source.fileName())
                && old.sourcePath().equals(source.path().toString())
                && old.fingerprint().analyzedFrames() > 0;
    }

    private Path indexFile() {
        String configured = StringUtils.trimToNull(properties.getOriginalFingerprintIndexFile());
        return Path.of(configured == null
                ? "data/song-original-fingerprints-v1.bin" : configured)
                .toAbsolutePath().normalize();
    }

    private Map<Long, Entry> loadIndex() {
        Path file = indexFile();
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try (InputStream raw = Files.newInputStream(file);
             DataInputStream in = new DataInputStream(
                     new BufferedInputStream(new GZIPInputStream(raw)))) {
            if (in.readInt() != MAGIC || in.readInt() != FILE_VERSION
                    || in.readInt() != AudioFingerprint.VERSION) {
                log.warn("原曲指纹索引版本不匹配，将重建：{}", file);
                return Map.of();
            }
            int count = in.readInt();
            if (count < 0 || count > 100_000) {
                throw new IOException("索引项数量异常：" + count);
            }
            Map<Long, Entry> result = new HashMap<>();
            for (int i = 0; i < count; i++) {
                long originalId = in.readLong();
                String title = in.readUTF();
                String artist = readNullableUtf(in);
                String sourceType = in.readUTF();
                String sourceFile = in.readUTF();
                String sourcePath = in.readUTF();
                long size = in.readLong();
                long modified = in.readLong();
                int framesCount = in.readInt();
                int hashesCount = in.readInt();
                if (framesCount < 0 || hashesCount < 0 || hashesCount > 10_000_000) {
                    throw new IOException("索引指纹数量异常");
                }
                int[] hashes = new int[hashesCount];
                int[] frames = new int[hashesCount];
                for (int j = 0; j < hashesCount; j++) {
                    hashes[j] = in.readInt();
                    frames[j] = in.readInt();
                }
                result.put(originalId, new Entry(originalId, title, artist,
                        sourceType, sourceFile, sourcePath, size, modified,
                        new AudioFingerprint.Fingerprint(hashes, frames, framesCount)));
            }
            return Map.copyOf(result);
        } catch (EOFException e) {
            log.warn("原曲指纹索引不完整，将重建：{}", file);
        } catch (Exception e) {
            log.warn("原曲指纹索引读取失败，将重建：{}（{}）", file, e.getMessage());
        }
        return Map.of();
    }

    private void saveIndex(Iterable<Entry> values) {
        Path target = indexFile();
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            List<Entry> entries = new ArrayList<>();
            values.forEach(entries::add);
            entries.sort(Comparator.comparingLong(Entry::originalId));
            try (OutputStream raw = Files.newOutputStream(temp);
                 DataOutputStream out = new DataOutputStream(
                         new BufferedOutputStream(new GZIPOutputStream(raw)))) {
                out.writeInt(MAGIC);
                out.writeInt(FILE_VERSION);
                out.writeInt(AudioFingerprint.VERSION);
                out.writeInt(entries.size());
                for (Entry entry : entries) {
                    out.writeLong(entry.originalId());
                    out.writeUTF(StringUtils.defaultString(entry.originalTitle()));
                    writeNullableUtf(out, entry.artist());
                    out.writeUTF(entry.sourceType());
                    out.writeUTF(entry.sourceFile());
                    out.writeUTF(entry.sourcePath());
                    out.writeLong(entry.fileSize());
                    out.writeLong(entry.modifiedMillis());
                    out.writeInt(entry.fingerprint().analyzedFrames());
                    out.writeInt(entry.fingerprint().hashes().length);
                    for (int i = 0; i < entry.fingerprint().hashes().length; i++) {
                        out.writeInt(entry.fingerprint().hashes()[i]);
                        out.writeInt(entry.fingerprint().frames()[i]);
                    }
                }
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("原曲指纹索引写入失败：{}", target, e);
        }
    }

    private static String readNullableUtf(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            return null;
        }
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw new EOFException("字符串不完整");
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void writeNullableUtf(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private record CandidateSource(String type, String fileName) {
    }

    private record Source(String type, String fileName, Path path) {
    }

    private record PendingBuild(SongOriginalSetting original, Source source,
                                long size, long modified) {
    }
}
