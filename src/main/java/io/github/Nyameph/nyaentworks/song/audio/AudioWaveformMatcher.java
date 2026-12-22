package io.github.Nyameph.nyaentworks.song.audio;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 用前 90 秒指纹缩小范围之后，对完整音频做波形核对。
 *
 * <p>指纹反映共同的频谱峰值，同伴奏异词也会得到 HIGH。这里按指纹给出的偏移
 * 在小范围微调，然后逐 5 秒窗口去直流并归一化，比较整首歌曲。自动精确要求
 * 所有有效窗口都高相关；不采用平均分兜底，相关性不足时只给人工复核。
 */
public final class AudioWaveformMatcher {

    static final int WINDOW_SECONDS = 5;
    static final double EXACT_MIN_CORRELATION = 0.93;
    static final double CLEAR_DIFFERENCE_CORRELATION = 0.82;
    private static final double SEARCH_RADIUS_SECONDS = 0.15;
    private static final double COARSE_STEP_SECONDS = 0.005;
    private static final double SILENCE_FLOOR = 1e-4;
    private static final double SILENCE_RELATIVE = 0.008;

    private AudioWaveformMatcher() {
    }

    /**
     * @param initialOffsetSeconds 本地歌曲 0 秒在 TG 完整音频里的位置
     */
    public record Result(
            boolean exact,
            double bestCorrelation,
            double worstCorrelation,
            double alignedOffsetSeconds,
            double differenceSeconds,
            int comparedWindows,
            String reason
    ) {
    }

    public static Result compare(
            float[] local,
            float[] target,
            double initialOffsetSeconds,
            int sampleRate
    ) {
        if (local == null || target == null || local.length == 0 || target.length == 0
                || sampleRate <= 0) {
            return rejected(initialOffsetSeconds, -1, "没有可核对的完整音频");
        }
        int window = Math.multiplyExact(sampleRate, WINDOW_SECONDS);
        if (local.length < window * 3) {
            return rejected(initialOffsetSeconds, -1, "本地有效音频不足 15 秒");
        }
        List<Window> windows = windows(local, window, sampleRate);
        if (windows.isEmpty()) {
            return rejected(initialOffsetSeconds, -1, "本地有效音频不足 15 秒");
        }
        double maxRms = windows.stream().mapToDouble(Window::rms).max().orElse(0);
        double silence = Math.max(SILENCE_FLOOR, maxRms * SILENCE_RELATIVE);
        List<Window> active = windows.stream().filter(w -> w.rms() > silence).toList();
        if (active.size() < 3) {
            return rejected(initialOffsetSeconds, -1, "本地有效音频窗口不足 3 个");
        }

        double initial = initialOffsetSeconds;
        double coarse = refine(local, active, target, initial, sampleRate, window,
                SEARCH_RADIUS_SECONDS, COARSE_STEP_SECONDS);
        double aligned = refine(local, active, target, coarse, sampleRate, window,
                COARSE_STEP_SECONDS, 1.0 / sampleRate);
        long offsetSamples = Math.round(aligned * sampleRate);
        int compared = 0;
        double best = -1;
        double worst = 1;
        double firstFailure = -1;
        double firstFailureCorrelation = 1;
        boolean outsideTarget = false;
        for (Window localWindow : windows) {
            long targetStart = offsetSamples + localWindow.startSample();
            if (targetStart < 0 || targetStart + window > target.length) {
                if (localWindow.rms() > silence) {
                    outsideTarget = true;
                    if (firstFailure < 0) {
                        firstFailure = aligned + localWindow.startSeconds();
                        firstFailureCorrelation = 0;
                    }
                    worst = Math.min(worst, 0);
                }
                continue;
            }
            double targetRms = rms(target, (int) targetStart, window);
            double correlation;
            if (localWindow.rms() <= silence && targetRms <= silence) {
                continue;
            }
            if (localWindow.rms() <= silence || targetRms <= silence) {
                correlation = 0;
            } else {
                correlation = correlation(
                        local, localWindow.startSample(),
                        target, (int) targetStart, window);
            }
            compared++;
            best = Math.max(best, correlation);
            worst = Math.min(worst, correlation);
            if (correlation < EXACT_MIN_CORRELATION && firstFailure < 0) {
                firstFailure = aligned + localWindow.startSeconds();
                firstFailureCorrelation = correlation;
            }
        }
        if (outsideTarget && compared < 3) {
            return rejected(aligned, worst, "TG 音频不足以覆盖本地整首歌曲");
        }
        if (compared < 3) {
            return rejected(aligned, worst, "可比较的有效音频窗口不足 3 个");
        }
        if (firstFailure < 0 && worst >= EXACT_MIN_CORRELATION) {
            return new Result(
                    true,
                    clamp(best),
                    clamp(worst),
                    aligned,
                    -1,
                    compared,
                    "完整音频波形一致"
            );
        }
        double diff = Math.max(0, firstFailure < 0 ? aligned : firstFailure);
        String position = clock(Math.max(0, diff));
        String reason = outsideTarget
                ? "TG 音频不足以覆盖本地整首歌曲"
                : firstFailureCorrelation < CLEAR_DIFFERENCE_CORRELATION
                ? position + " 附近有差异"
                : String.format(Locale.ROOT,
                        "%s 附近波形相关性仅 %.2f，保留待确认",
                        position, clamp(firstFailureCorrelation));
        return new Result(
                false,
                clamp(best),
                clamp(worst),
                aligned,
                diff,
                compared,
                reason
        );
    }

    private static Result rejected(double aligned, double worst, String reason) {
        return new Result(false, -1, worst, aligned, -1, 0, reason);
    }

    private static List<Window> windows(float[] pcm, int windowSize, int sampleRate) {
        List<Window> result = new ArrayList<>();
        for (int start = 0; start + windowSize <= pcm.length; start += windowSize) {
            result.add(new Window(start, start / (double) sampleRate,
                    rms(pcm, start, windowSize)));
        }
        return result;
    }

    private static double refine(
            float[] local,
            List<Window> active,
            float[] target,
            double centerOffsetSeconds,
            int sampleRate,
            int windowSize,
            double radiusSeconds,
            double stepSeconds
    ) {
        List<Window> probes = probeWindows(active);
        int steps = Math.max(1, (int) Math.round(radiusSeconds / stepSeconds));
        double bestOffset = centerOffsetSeconds;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int direction = -1; direction <= 1; direction += 2) {
            for (int step = 0; step <= steps; step++) {
                if (step == 0 && direction == 1) {
                    continue;
                }
                double offset = centerOffsetSeconds + direction * step * stepSeconds;
                double score = probeScore(
                        local, probes, target, offset, sampleRate, windowSize);
                if (score > bestScore) {
                    bestScore = score;
                    bestOffset = offset;
                }
            }
        }
        return bestOffset;
    }

    private static List<Window> probeWindows(List<Window> active) {
        if (active.size() <= 3) {
            return active;
        }
        return List.of(active.getFirst(), active.get(active.size() / 2), active.getLast());
    }

    private static double probeScore(
            float[] local,
            List<Window> probes,
            float[] target,
            double offsetSeconds,
            int sampleRate,
            int windowSize
    ) {
        long offsetSamples = Math.round(offsetSeconds * sampleRate);
        List<Double> values = new ArrayList<>();
        for (Window probe : probes) {
            long targetStart = offsetSamples + probe.startSample();
            if (targetStart < 0 || targetStart + windowSize > target.length) {
                continue;
            }
            double targetRms = rms(target, (int) targetStart, windowSize);
            if (probe.rms() <= SILENCE_FLOOR && targetRms <= SILENCE_FLOOR) {
                continue;
            }
            double value = probe.rms() <= SILENCE_FLOOR || targetRms <= SILENCE_FLOOR
                    ? 0
                    : correlation(
                            local, probe.startSample(),
                            target, (int) targetStart, windowSize);
            values.add(clamp(value));
        }
        if (values.isEmpty()) {
            return -.01;
        }
        values.sort(Comparator.naturalOrder());
        // 中位相关性用于微调，避免单次瞬时噪声把偏移拖走。
        return values.get(values.size() / 2);
    }

    private static double correlation(float[] left, int leftStart,
                                      float[] right, int rightStart, int length) {
        double leftMean = mean(left, leftStart, length);
        double rightMean = mean(right, rightStart, length);
        double dot = 0;
        double leftEnergy = 0;
        double rightEnergy = 0;
        for (int i = 0; i < length; i++) {
            double a = left[leftStart + i] - leftMean;
            double b = right[rightStart + i] - rightMean;
            dot += a * b;
            leftEnergy += a * a;
            rightEnergy += b * b;
        }
        if (leftEnergy <= 1e-12 || rightEnergy <= 1e-12) {
            return 0;
        }
        return dot / Math.sqrt(leftEnergy * rightEnergy);
    }

    private static double mean(float[] samples, int start, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            sum += samples[start + i];
        }
        return sum / length;
    }

    private static double rms(float[] samples, int start, int length) {
        double squares = 0;
        for (int i = 0; i < length; i++) {
            double value = samples[start + i];
            squares += value * value;
        }
        return Math.sqrt(squares / Math.max(1, length));
    }

    private static double clamp(double value) {
        if (!Double.isFinite(value)) {
            return 0;
        }
        return Math.max(0, Math.min(1, value));
    }

    private static String clock(double seconds) {
        int total = Math.max(0, (int) Math.floor(seconds));
        return String.format(Locale.ROOT, "%02d:%02d", total / 60, total % 60);
    }

    private record Window(int startSample, double startSeconds, double rms) {
    }
}
