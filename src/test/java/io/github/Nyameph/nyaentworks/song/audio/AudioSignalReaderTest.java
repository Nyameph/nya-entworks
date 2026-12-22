package io.github.Nyameph.nyaentworks.song.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioSignalReaderTest {

    @TempDir
    Path temp;

    @Test
    void decodesWavThroughBundledFfmpeg() throws Exception {
        int sampleRate = AudioSignalReader.SAMPLE_RATE;
        byte[] pcm = new byte[sampleRate * 4 * Short.BYTES];
        for (int i = 0; i < pcm.length / Short.BYTES; i++) {
            short value = (short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 10000);
            pcm[i * 2] = (byte) value;
            pcm[i * 2 + 1] = (byte) (value >>> 8);
        }
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        Path wav = temp.resolve("tone.wav");
        try (AudioInputStream input = new AudioInputStream(
                new ByteArrayInputStream(pcm), format, pcm.length / Short.BYTES)) {
            AudioSystem.write(input, AudioFileFormat.Type.WAVE, wav.toFile());
        }

        float[] decoded = new AudioSignalReader().readMono(wav);
        assertEquals(sampleRate * 4, decoded.length, 32);
        assertTrue(decoded[100] != 0);
    }

    @Test
    void decodesFromRequestedStartAndReturnsEmptyPastEnd() throws Exception {
        int sampleRate = AudioSignalReader.SAMPLE_RATE;
        byte[] pcm = new byte[sampleRate * 4 * Short.BYTES];
        for (int i = 0; i < pcm.length / Short.BYTES; i++) {
            short value = (short) (Math.sin(2 * Math.PI * 220 * i / sampleRate) * 12000);
            pcm[i * 2] = (byte) value;
            pcm[i * 2 + 1] = (byte) (value >>> 8);
        }
        AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
        Path wav = temp.resolve("range.wav");
        try (AudioInputStream input = new AudioInputStream(
                new ByteArrayInputStream(pcm), format, pcm.length / Short.BYTES)) {
            AudioSystem.write(input, AudioFileFormat.Type.WAVE, wav.toFile());
        }

        AudioSignalReader reader = new AudioSignalReader();
        float[] fromOneSecond = reader.readMono(wav, 1, 2);
        assertEquals(sampleRate * 2, fromOneSecond.length, 128);
        assertEquals(0, reader.readMono(wav, 10, 2).length);
        assertThrows(IllegalArgumentException.class, () -> reader.readMono(wav, 0, 0));
    }
}
