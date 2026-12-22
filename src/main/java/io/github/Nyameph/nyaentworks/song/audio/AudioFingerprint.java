package io.github.Nyameph.nyaentworks.song.audio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 音频指纹的纯算法部分：输入单声道 PCM，输出「频谱峰值对」指纹。
 *
 * <p>这里刻意不依赖 FFmpeg 或任何媒体文件类型。解码由
 * {@link AudioSignalReader} 负责，因此本类可以用合成 PCM 做确定性单测。
 *
 * <p>算法与 audfprint / Shazam 那类 landmark fingerprint 的目标相同：找频谱里的
 * 稳定局部峰值，并把前后两个峰值组成带时间差的哈希。成品的填词人声会遮住一部分
 * 伴奏特征，但只要仍有足够多的同一伴奏峰值落在相同时间偏移上，就能得到高票候选。
 */
public final class AudioFingerprint {

    /** 指纹版本。算法有实质变化时必须上调，旧索引随之整体重建。 */
    public static final int VERSION = 1;

    private static final int FFT_SIZE = 1024;
    private static final int HOP_SIZE = 512;
    private static final int MIN_FREQ_BIN = 3;
    private static final int MAX_FREQ_BIN = 350;
    private static final int MAX_FRAME_PEAKS = 2;
    private static final int MIN_PEAK_SPACING = 8;
    private static final int PAIR_MIN_FRAME_DELTA = 3;
    private static final int PAIR_MAX_FRAME_DELTA = 100;
    private static final int MAX_PAIR_COUNT = 3;
    private static final int MIN_FREQ_DELTA = 3;
    private static final int MAX_FREQ_DELTA = 96;

    private AudioFingerprint() {
    }

    /**
     * 一份可落盘、可匹配的指纹。
     *
     * @param hashes         峰值对哈希
     * @param frames         对应峰值对的第一个峰值帧号
     * @param analyzedFrames 实际分析的 STFT 帧数
     */
    public record Fingerprint(int[] hashes, int[] frames, int analyzedFrames) {

        public Fingerprint {
            if (hashes.length != frames.length) {
                throw new IllegalArgumentException("指纹哈希与帧号数量不一致");
            }
        }

        public boolean empty() {
            return hashes.length == 0;
        }
    }

    /**
     * 计算指纹。本方法只读入参，不持有 PCM 引用。
     *
     * @param pcm        单声道浮点 PCM，建议范围 [-1, 1]
     * @param sampleRate PCM 实际采样率
     */
    public static Fingerprint compute(float[] pcm, int sampleRate) {
        if (pcm == null || pcm.length < FFT_SIZE || sampleRate <= 0) {
            return new Fingerprint(new int[0], new int[0], 0);
        }
        int frameCount = 1 + (pcm.length - FFT_SIZE) / HOP_SIZE;
        if (frameCount <= 0) {
            return new Fingerprint(new int[0], new int[0], 0);
        }

        double[] window = hannWindow(FFT_SIZE);
        float[][] spectra = new float[frameCount][MAX_FREQ_BIN + 1];
        double[] frameRms = new double[frameCount];
        double[] real = new double[FFT_SIZE];
        double[] imag = new double[FFT_SIZE];
        for (int frame = 0; frame < frameCount; frame++) {
            int offset = frame * HOP_SIZE;
            double squareSum = 0;
            for (int i = 0; i < FFT_SIZE; i++) {
                float sample = pcm[offset + i];
                squareSum += sample * sample;
                real[i] = sample * window[i];
                imag[i] = 0;
            }
            frameRms[frame] = Math.sqrt(squareSum / FFT_SIZE);
            fft(real, imag);
            for (int bin = MIN_FREQ_BIN; bin <= MAX_FREQ_BIN; bin++) {
                double power = real[bin] * real[bin] + imag[bin] * imag[bin];
                spectra[frame][bin] = (float) Math.log1p(Math.sqrt(power));
            }
        }

        float rmsFloor = percentile(frameRms, 0.18);
        List<Peak> peaks = new ArrayList<>();
        for (int frame = 0; frame < frameCount; frame++) {
            if (frameRms[frame] < 1e-7 || frameRms[frame] + 1e-9 < rmsFloor) {
                continue;
            }
            peaks.addAll(framePeaks(spectra[frame], frame));
        }

        List<Pair> pairs = pairPeaks(peaks);
        int[] hashes = new int[pairs.size()];
        int[] times = new int[pairs.size()];
        Set<Long> seen = new HashSet<>(pairs.size() * 2);
        int size = 0;
        for (Pair pair : pairs) {
            int hash = (pair.firstBin() << 20) | (pair.secondBin() << 11) | pair.frameDelta();
            long uniqueKey = ((long) hash << 32) | Integer.toUnsignedLong(pair.frame());
            if (seen.add(uniqueKey)) {
                hashes[size] = hash;
                times[size] = pair.frame();
                size++;
            }
        }
        return new Fingerprint(Arrays.copyOf(hashes, size), Arrays.copyOf(times, size), frameCount);
    }

    /** 时间一帧对应的秒数，供匹配结果换算对齐偏移。 */
    public static double frameSeconds(int sampleRate) {
        return HOP_SIZE / (double) sampleRate;
    }

    private static List<Peak> framePeaks(float[] spectrum, int frame) {
        int count = MAX_FREQ_BIN - MIN_FREQ_BIN + 1;
        double sum = 0;
        double squareSum = 0;
        for (int bin = MIN_FREQ_BIN; bin <= MAX_FREQ_BIN; bin++) {
            sum += spectrum[bin];
            squareSum += spectrum[bin] * spectrum[bin];
        }
        double mean = sum / count;
        double variance = Math.max(0, squareSum / count - mean * mean);
        double std = Math.sqrt(variance);
        double threshold = mean + std * 0.35;

        List<Peak> candidates = new ArrayList<>();
        for (int bin = MIN_FREQ_BIN + 2; bin < MAX_FREQ_BIN - 2; bin++) {
            float value = spectrum[bin];
            if (value < threshold
                    || value < spectrum[bin - 1] || value < spectrum[bin + 1]
                    || value < spectrum[bin - 2] || value < spectrum[bin + 2]) {
                continue;
            }
            candidates.add(new Peak(frame, bin, value));
        }
        candidates.sort((a, b) -> Float.compare(b.energy(), a.energy()));

        List<Peak> result = new ArrayList<>(MAX_FRAME_PEAKS);
        for (Peak candidate : candidates) {
            boolean tooClose = result.stream()
                    .anyMatch(p -> Math.abs(p.bin() - candidate.bin()) < MIN_PEAK_SPACING);
            if (!tooClose) {
                result.add(candidate);
                if (result.size() == MAX_FRAME_PEAKS) {
                    break;
                }
            }
        }
        return result;
    }

    private static List<Pair> pairPeaks(List<Peak> peaks) {
        List<Pair> result = new ArrayList<>();
        for (int i = 0; i < peaks.size(); i++) {
            Peak first = peaks.get(i);
            int added = 0;
            for (int j = i + 1; j < peaks.size() && added < MAX_PAIR_COUNT; j++) {
                Peak second = peaks.get(j);
                int frameDelta = second.frame() - first.frame();
                if (frameDelta < PAIR_MIN_FRAME_DELTA) {
                    continue;
                }
                if (frameDelta > PAIR_MAX_FRAME_DELTA) {
                    break;
                }
                int freqDelta = Math.abs(second.bin() - first.bin());
                if (freqDelta < MIN_FREQ_DELTA || freqDelta > MAX_FREQ_DELTA) {
                    continue;
                }
                result.add(new Pair(first.frame(), first.bin(), second.bin(), frameDelta));
                added++;
            }
        }
        return result;
    }

    private static double[] hannWindow(int size) {
        double[] window = new double[size];
        for (int i = 0; i < size; i++) {
            window[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (size - 1));
        }
        return window;
    }

    private static float percentile(double[] values, double quantile) {
        if (values.length == 0) {
            return 0;
        }
        double[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        int index = Math.max(0, Math.min(copy.length - 1,
                (int) Math.floor((copy.length - 1) * quantile)));
        return (float) copy[index];
    }

    /** 原地迭代 FFT。 */
    private static void fft(double[] real, double[] imag) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double tr = real[i];
                real[i] = real[j];
                real[j] = tr;
                double ti = imag[i];
                imag[i] = imag[j];
                imag[j] = ti;
            }
        }
        for (int length = 2; length <= n; length <<= 1) {
            double angle = -2 * Math.PI / length;
            double wLengthReal = Math.cos(angle);
            double wLengthImag = Math.sin(angle);
            for (int start = 0; start < n; start += length) {
                double wReal = 1;
                double wImag = 0;
                int half = length >> 1;
                for (int k = 0; k < half; k++) {
                    int even = start + k;
                    int odd = even + half;
                    double oddReal = real[odd] * wReal - imag[odd] * wImag;
                    double oddImag = real[odd] * wImag + imag[odd] * wReal;
                    real[odd] = real[even] - oddReal;
                    imag[odd] = imag[even] - oddImag;
                    real[even] += oddReal;
                    imag[even] += oddImag;
                    double nextWReal = wReal * wLengthReal - wImag * wLengthImag;
                    wImag = wReal * wLengthImag + wImag * wLengthReal;
                    wReal = nextWReal;
                }
            }
        }
    }

    private record Peak(int frame, int bin, float energy) {
    }

    private record Pair(int frame, int firstBin, int secondBin, int frameDelta) {
    }
}
