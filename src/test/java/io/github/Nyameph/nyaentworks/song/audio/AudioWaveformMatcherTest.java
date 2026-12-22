package io.github.Nyameph.nyaentworks.song.audio;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioWaveformMatcherTest {

    private static final int RATE = 1000;

    @Test
    void identicalFullSongWithLeaderAndTailIsExactAfterRefinement() {
        float[] local = noise(20);
        float[] target = new float[(int) (2.37 * RATE) + local.length + RATE * 2];
        System.arraycopy(local, 0, target, (int) (2.37 * RATE), local.length);

        var result = AudioWaveformMatcher.compare(local, target, 2.30, RATE);

        assertTrue(result.exact(), result.reason());
        assertTrue(result.bestCorrelation() >= 0.99);
        assertEquals(2.37, result.alignedOffsetSeconds(), 0.002);
    }

    @Test
    void dcOffsetAndVolumeDifferenceStillNormalizeToExact() {
        float[] local = noise(20);
        float[] target = new float[(int) (1.13 * RATE) + local.length];
        int offset = (int) (1.13 * RATE);
        for (int i = 0; i < local.length; i++) {
            target[offset + i] = local[i] * 0.42f + 0.17f;
        }

        var result = AudioWaveformMatcher.compare(local, target, 1.12, RATE);

        assertTrue(result.exact(), result.reason());
        assertEquals(1.13, result.alignedOffsetSeconds(), 0.002);
    }

    @Test
    void sameIntroButChangedMiddleIsOnlySimilarWithDifferenceTime() {
        float[] local = noise(25);
        float[] changed = local.clone();
        int start = 10 * RATE;
        int end = 15 * RATE;
        for (int i = start; i < end; i++) {
            changed[i] *= -1;
        }
        float[] target = new float[(int) (1.50 * RATE) + changed.length];
        System.arraycopy(changed, 0, target, (int) (1.50 * RATE), changed.length);

        var result = AudioWaveformMatcher.compare(local, target, 1.48, RATE);

        assertFalse(result.exact());
        assertEquals(11.5, result.differenceSeconds(), 0.02);
        assertTrue(result.reason().contains("附近"), result.reason());
    }

    @Test
    void shortTargetNeverBecomesExactEvenWhenAvailableWindowsMatch() {
        float[] local = noise(20);
        float[] target = new float[RATE * 8];
        System.arraycopy(local, 0, target, 0, target.length);

        var result = AudioWaveformMatcher.compare(local, target, 0.01, RATE);

        assertFalse(result.exact());
        assertTrue(result.reason().contains("不足以覆盖")
                || result.reason().contains("不足"), result.reason());
    }

    @Test
    void onlyIntroMatchIsNotEnoughForAutomaticExact() {
        float[] local = noise(20, 1);
        float[] target = noise(20, 2);
        System.arraycopy(local, 0, target, 0, 5 * RATE);

        var result = AudioWaveformMatcher.compare(local, target, 0, RATE);

        assertFalse(result.exact());
        assertTrue(result.differenceSeconds() >= 0 && result.differenceSeconds() < 1,
                result.reason());
        assertTrue(result.reason().contains("附近") || result.reason().contains("不足以覆盖"),
                result.reason());
    }

    private static float[] noise(int seconds) {
        return noise(seconds, 20261219L);
    }

    private static float[] noise(int seconds, long seed) {
        Random random = new Random(seed);
        float[] result = new float[seconds * RATE];
        for (int i = 0; i < result.length; i++) {
            result[i] = (random.nextFloat() * 2 - 1) * 0.8f;
        }
        return result;
    }
}
