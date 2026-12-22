package io.github.Nyameph.nyaentworks.song.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.entity.SongOriginalSetting;
import io.github.Nyameph.nyaentworks.song.service.SongSettingService;
import io.github.Nyameph.nyaentworks.song.service.SongTemplateService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SongOriginalFingerprintServiceTest {

    @TempDir
    Path temp;

    @Test
    void indexRoundTripsAndReusesUnchangedSource() throws Exception {
        SongOriginalSetting original = new SongOriginalSetting();
        original.setId(7L);
        original.setRawName("测试原曲");
        original.setArtist("测试歌手");
        original.setAccompanimentFileName("伴奏.mp3");

        Path media = temp.resolve("伴奏.mp3");
        Files.write(media, new byte[]{1, 2, 3, 4});

        SongSettingService settings = mock(SongSettingService.class);
        when(settings.allOriginals()).thenReturn(List.of(original));
        SongTemplateService templates = mock(SongTemplateService.class);
        SongTemplateService.DirIndex dirs = mock(SongTemplateService.DirIndex.class);
        when(templates.scanDirIndex()).thenReturn(dirs);
        when(dirs.resolveFile("测试原曲", "测试歌手", "伴奏.mp3")).thenReturn(media);
        AudioSignalReader reader = mock(AudioSignalReader.class);
        when(reader.readMono(media)).thenReturn(performancePcm());

        SongProperties properties = new SongProperties();
        properties.setOriginalFingerprintIndexFile(
                temp.resolve("fingerprints.bin").toString());

        SongOriginalFingerprintService first = new SongOriginalFingerprintService(
                properties, settings, templates, reader);
        SongOriginalFingerprintService.BuildResult built = first.ensureIndex(null);
        assertEquals(1, built.usableOriginals());
        assertEquals(1, built.rebuilt());
        assertTrue(Files.isRegularFile(temp.resolve("fingerprints.bin")));
        assertTrue(first.entry(7L).fingerprint().hashes().length > 0);

        SongOriginalFingerprintService second = new SongOriginalFingerprintService(
                properties, settings, templates, reader);
        SongOriginalFingerprintService.BuildResult reused = second.ensureIndex(null);
        assertEquals(1, reused.usableOriginals());
        assertEquals(1, reused.reused());
        assertEquals(0, reused.rebuilt());
    }

    private static float[] performancePcm() {
        int rate = AudioSignalReader.SAMPLE_RATE;
        int seconds = 18;
        float[] pcm = new float[rate * seconds];
        for (int i = 0; i < pcm.length; i++) {
            double time = i / (double) rate;
            int note = 180 + 30 * (int) (time / 0.45 % 8);
            pcm[i] = (float) (0.35 * Math.sin(2 * Math.PI * note * time)
                    + 0.14 * Math.sin(2 * Math.PI * note * 2.01 * time)
                    + ((i % 997) - 498) / 8000.0);
        }
        return pcm;
    }
}
