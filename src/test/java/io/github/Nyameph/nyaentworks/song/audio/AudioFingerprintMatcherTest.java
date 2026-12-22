package io.github.Nyameph.nyaentworks.song.audio;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioFingerprintMatcherTest {

    private static final int SAMPLE_RATE = AudioSignalReader.SAMPLE_RATE;

    @Test
    void samePerformanceWithAddedVoiceStillRanksFirst() {
        float[] referencePcm = performance(0, 70, 17);
        float[] query = addVoice(referencePcm, 0.48);

        AudioFingerprint.Fingerprint reference = AudioFingerprint.compute(
                referencePcm, SAMPLE_RATE);
        AudioFingerprint.Fingerprint other = AudioFingerprint.compute(
                performance(40, 110, 71), SAMPLE_RATE);
        AudioFingerprint.Fingerprint queryPrint = AudioFingerprint.compute(query, SAMPLE_RATE);

        List<AudioFingerprintMatcher.Match> ranked = AudioFingerprintMatcher.rank(
                queryPrint,
                List.of(new AudioFingerprintMatcher.LibraryTrack(1, "原曲", reference),
                        new AudioFingerprintMatcher.LibraryTrack(2, "别的歌", other)));

        assertTrue(!ranked.isEmpty(), "没有任何候选");
        assertEquals(1, ranked.get(0).key(), ranked.toString());
        assertTrue(ranked.size() == 1 || ranked.get(0).votes() > ranked.get(1).votes(),
                ranked.toString());
        double offsetSeconds = ranked.get(0).offsetFrames()
                * AudioFingerprint.frameSeconds(SAMPLE_RATE);
        assertEquals(0.0, offsetSeconds, 0.2);

        List<AudioFingerprintMatcher.Match> indexed =
                AudioFingerprintMatcher.SearchIndex.build(List.of(
                        new AudioFingerprintMatcher.LibraryTrack(1, "原曲", reference),
                        new AudioFingerprintMatcher.LibraryTrack(2, "别的歌", other)))
                        .rank(queryPrint);
        assertEquals(ranked, indexed);
    }

    @Test
    void emptyOrFeaturelessAudioReturnsNoCandidates() {
        AudioFingerprint.Fingerprint silence = AudioFingerprint.compute(
                new float[SAMPLE_RATE * 10], SAMPLE_RATE);
        assertTrue(silence.empty());
        assertTrue(AudioFingerprintMatcher.rank(
                silence,
                List.of(new AudioFingerprintMatcher.LibraryTrack(
                        1, "静音", silence))).isEmpty());
    }

    /**
     * 合成一段有和声与节拍噪声的「伴奏」。不同 start 秒数会得到不同音高序列，
     * 同一段从 query 截取时则保留逐渐形成的稳定时间偏移。
     */
    private static float[] performance(int startSecond, int endSecond, long seed) {
        int samples = (endSecond - startSecond) * SAMPLE_RATE;
        float[] pcm = new float[samples];
        Random random = new Random(seed);
        int[] scale = seed == 17
                ? new int[]{196, 220, 247, 262, 294, 330, 392, 440}
                : new int[]{174, 185, 208, 233, 261, 311, 349, 415};
        for (int i = 0; i < samples; i++) {
            double time = (startSecond * SAMPLE_RATE + i) / (double) SAMPLE_RATE;
            int step = (int) (time / 0.42);
            int note = scale[Math.floorMod(step * 5 + step / 3, scale.length)];
            double local = time % 0.42;
            double envelope = Math.min(1, local / 0.025) * Math.exp(-local * 2.4);
            double value = 0.50 * Math.sin(2 * Math.PI * note * time)
                    + 0.20 * Math.sin(2 * Math.PI * note * 2 * time)
                    + 0.10 * Math.sin(2 * Math.PI * note * 3 * time);
            value *= 0.55 + envelope * 0.45;
            if (i % (SAMPLE_RATE / 4) < 280) {
                value += (random.nextDouble() * 2 - 1) * 0.10 * envelope;
            }
            pcm[i] = (float) (value * 0.45);
        }
        return pcm;
    }

    /** 加一条与伴奏无固定谱峰关系的「填词人声」，模拟歌词完全不同。 */
    private static float[] addVoice(float[] base, double vocalLevel) {
        Random random = new Random(99);
        float[] result = new float[base.length];
        for (int i = 0; i < base.length; i++) {
            double time = i / (double) SAMPLE_RATE;
            int step = (int) (time / 0.31);
            double note = 520 + (step * 71 % 430);
            double vibrato = 1 + 0.012 * Math.sin(2 * Math.PI * 5.2 * time);
            double voice = Math.sin(2 * Math.PI * note * vibrato * time)
                    + 0.28 * Math.sin(2 * Math.PI * note * 2.03 * time);
            result[i] = (float) (base[i] + voice * vocalLevel * 0.16
                    + (random.nextDouble() * 2 - 1) * vocalLevel * 0.012);
        }
        return result;
    }
}
