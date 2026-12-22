package io.github.Nyameph.nyaentworks.song.audio;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在一批已建指纹的本地原曲里找与查询音频对齐票数最高的候选。
 *
 * <p>同一段伴奏会反复贡献相同的「原曲帧 - 成品帧」偏移，因此按偏移分桶投票；
 * 人声新增的峰值没有对应项，不会形成稳定票仓。最终覆盖率取最高票仓中的指纹数
 * 除以查询指纹数，用来区分「很像」与「只是碰巧几帧相同」。
 */
public final class AudioFingerprintMatcher {

    /**
     * 出现在过多歌曲里的哈希通常是通用节奏 / 噪声特征。保留少量中等频率特征，
     * 可以继续命中同伴奏，同时避免一次查询被几百万条无关 posting 拖慢。
     */
    private static final int MAX_POSTINGS_PER_HASH = 512;

    private AudioFingerprintMatcher() {
    }

    /** 一条可供比对的库音频。key 是调用方的业务主键，通常是原曲设置 id。 */
    public record LibraryTrack(long key, String label, AudioFingerprint.Fingerprint fingerprint) {
    }

    /**
     * @param key          原曲设置 id
     * @param votes        最高偏移票仓的票数
     * @param coverage     票数 / 查询唯一指纹数
     * @param offsetFrames 原曲帧 - 成品帧 的最高票偏移
     * @param confidence   由票数与覆盖率共同判出的 HIGH / MEDIUM / LOW
     */
    public record Match(long key, String label, int votes, double coverage,
                        int offsetFrames, String confidence) {
    }

    /**
     * 可直接复用的全局倒排索引。构建一次之后，每组识曲只遍历查询命中的 posting。
     *
     * <p>旧实现每次查询都会为 500 多首原曲重新建立 {@code Map<Integer,List<Integer>>}，
     * 即使用户连续识别同一个候选池，仍要重复约八百万次装箱 Map 操作。这个类把
     * 那部分成本移到索引加载一次，并把 posting 存成紧凑的 int 数组。
     */
    public static final class SearchIndex {

        private final LibraryTrack[] tracks;
        private final Map<Integer, int[]> postingsByHash;

        private SearchIndex(LibraryTrack[] tracks, Map<Integer, int[]> postingsByHash) {
            this.tracks = tracks;
            this.postingsByHash = postingsByHash;
        }

        public static SearchIndex build(List<LibraryTrack> library) {
            if (library == null || library.isEmpty()) {
                return new SearchIndex(new LibraryTrack[0], Map.of());
            }
            LibraryTrack[] tracks = library.toArray(LibraryTrack[]::new);
            Map<Integer, Integer> counts = new HashMap<>();
            for (LibraryTrack track : tracks) {
                if (track.fingerprint() == null || track.fingerprint().empty()) {
                    continue;
                }
                for (int hash : track.fingerprint().hashes()) {
                    counts.merge(hash, 1, Integer::sum);
                }
            }

            Map<Integer, IntBuilder> builders = new HashMap<>();
            for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
                if (entry.getValue() <= MAX_POSTINGS_PER_HASH) {
                    builders.put(entry.getKey(), new IntBuilder(entry.getValue() * 2));
                }
            }
            for (int trackIndex = 0; trackIndex < tracks.length; trackIndex++) {
                AudioFingerprint.Fingerprint fingerprint = tracks[trackIndex].fingerprint();
                if (fingerprint == null || fingerprint.empty()) {
                    continue;
                }
                for (int i = 0; i < fingerprint.hashes().length; i++) {
                    IntBuilder builder = builders.get(fingerprint.hashes()[i]);
                    if (builder != null) {
                        builder.add(trackIndex);
                        builder.add(fingerprint.frames()[i]);
                    }
                }
            }

            Map<Integer, int[]> postings = new HashMap<>(builders.size() * 2);
            for (Map.Entry<Integer, IntBuilder> entry : builders.entrySet()) {
                postings.put(entry.getKey(), entry.getValue().toArray());
            }
            return new SearchIndex(tracks, Collections.unmodifiableMap(postings));
        }

        public List<Match> rank(AudioFingerprint.Fingerprint query) {
            if (query == null || query.empty() || tracks.length == 0
                    || postingsByHash.isEmpty()) {
                return List.of();
            }
            Map<Integer, IntBuilder> queryTimes = new HashMap<>();
            for (int i = 0; i < query.hashes().length; i++) {
                queryTimes.computeIfAbsent(query.hashes()[i], ignored -> new IntBuilder(2))
                        .add(query.frames()[i]);
            }
            int querySize = query.frames().length;

            Map<Long, Integer> votesByTrackAndOffset = new HashMap<>();
            for (Map.Entry<Integer, IntBuilder> entry : queryTimes.entrySet()) {
                int[] reference = postingsByHash.get(entry.getKey());
                if (reference == null) {
                    continue;
                }
                int[] queryFrames = entry.getValue().array();
                for (int refIndex = 0; refIndex < reference.length; refIndex += 2) {
                    int trackIndex = reference[refIndex];
                    int referenceFrame = reference[refIndex + 1];
                    for (int queryFrame : queryFrames) {
                        int delta = referenceFrame - queryFrame;
                        int offsetBin = Math.floorDiv(delta + 1, 2);
                        long key = ((long) trackIndex << 32)
                                | Integer.toUnsignedLong(offsetBin);
                        votesByTrackAndOffset.merge(key, 1, Integer::sum);
                    }
                }
            }

            int[] bestVotes = new int[tracks.length];
            int[] bestOffsets = new int[tracks.length];
            for (Map.Entry<Long, Integer> entry : votesByTrackAndOffset.entrySet()) {
                int trackIndex = (int) (entry.getKey() >>> 32);
                int votes = entry.getValue();
                if (votes > bestVotes[trackIndex]) {
                    bestVotes[trackIndex] = votes;
                    bestOffsets[trackIndex] = (int) (entry.getKey() & 0xffffffffL);
                }
            }

            List<Match> result = new ArrayList<>();
            for (int trackIndex = 0; trackIndex < tracks.length; trackIndex++) {
                int votes = bestVotes[trackIndex];
                if (votes == 0) {
                    continue;
                }
                LibraryTrack track = tracks[trackIndex];
                double coverage = votes / (double) Math.max(1, querySize);
                result.add(new Match(track.key(), track.label(), votes, coverage,
                        bestOffsets[trackIndex] * 2, confidence(votes, coverage)));
            }
            result.sort(Comparator.comparingDouble(Match::coverage).reversed()
                    .thenComparing(Comparator.comparingInt(Match::votes).reversed())
                    .thenComparingLong(Match::key));
            if (!result.isEmpty()) {
                Match first = result.get(0);
                double secondCoverage = result.size() > 1
                        ? result.get(1).coverage() : 0;
                if (!"HIGH".equals(first.confidence())
                        && first.votes() >= 150
                        && first.coverage() >= 0.035
                        && first.coverage() >= secondCoverage * 5) {
                    result.set(0, new Match(first.key(), first.label(), first.votes(),
                            first.coverage(), first.offsetFrames(), "HIGH"));
                }
            }
            return result;
        }
    }

    /** 返回按覆盖率、票数排序后的全部非零候选。 */
    public static List<Match> rank(AudioFingerprint.Fingerprint query,
                                   List<LibraryTrack> library) {
        if (query == null || query.empty() || library == null || library.isEmpty()) {
            return List.of();
        }
        Map<Integer, List<Integer>> queryTimes = indexTimes(query);
        int querySize = queryTimes.values().stream().mapToInt(List::size).sum();

        List<Match> result = new ArrayList<>();
        for (LibraryTrack track : library) {
            if (track.fingerprint() == null || track.fingerprint().empty()) {
                continue;
            }
            Map<Integer, List<Integer>> refTimes = indexTimes(track.fingerprint());
            Map<Integer, Integer> histogram = new HashMap<>();
            int bestVotes = 0;
            int bestOffsetBin = 0;
            for (Map.Entry<Integer, List<Integer>> entry : queryTimes.entrySet()) {
                List<Integer> queryAt = entry.getValue();
                List<Integer> refAt = refTimes.get(entry.getKey());
                if (refAt == null) {
                    continue;
                }
                for (int queryFrame : queryAt) {
                    for (int refFrame : refAt) {
                        int delta = refFrame - queryFrame;
                        // 两帧一桶，吸收解码边界与轻微剪辑造成的 ±1 帧误差。
                        int bin = Math.floorDiv(delta + 1, 2);
                        int votes = histogram.merge(bin, 1, Integer::sum);
                        if (votes > bestVotes) {
                            bestVotes = votes;
                            bestOffsetBin = bin;
                        }
                    }
                }
            }
            if (bestVotes == 0) {
                continue;
            }
            double coverage = bestVotes / (double) Math.max(1, querySize);
            result.add(new Match(track.key(), track.label(), bestVotes, coverage,
                    bestOffsetBin * 2, confidence(bestVotes, coverage)));
        }
        result.sort(Comparator.comparingDouble(Match::coverage).reversed()
                .thenComparing(Comparator.comparingInt(Match::votes).reversed())
                .thenComparingLong(Match::key));
        return result;
    }

    /**
     * 保守分档给页面显示。低档仍可返回给用户试听，但不会有「已确认」语义。
     */
    private static String confidence(int votes, double coverage) {
        if (votes >= 50 && coverage >= 0.075) {
            return "HIGH";
        }
        if (votes >= 20 && coverage >= 0.025) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private static Map<Integer, List<Integer>> indexTimes(AudioFingerprint.Fingerprint fingerprint) {
        Map<Integer, List<Integer>> byHash = new LinkedHashMap<>();
        for (int i = 0; i < fingerprint.hashes().length; i++) {
            byHash.computeIfAbsent(fingerprint.hashes()[i], ignored -> new ArrayList<>(1))
                    .add(fingerprint.frames()[i]);
        }
        return byHash;
    }

    /** 避免构建 posting 时生成数百万个 Integer。 */
    private static final class IntBuilder {
        private int[] values;
        private int size;

        private IntBuilder(int capacity) {
            values = new int[Math.max(2, capacity)];
        }

        private void add(int value) {
            if (size == values.length) {
                values = java.util.Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = value;
        }

        private int[] array() {
            return size == values.length ? values : java.util.Arrays.copyOf(values, size);
        }

        private int[] toArray() {
            return array();
        }
    }
}
