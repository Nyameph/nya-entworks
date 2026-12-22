package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SongMediaCompressorTest {

    private static final String AUDIO_XML = """
            <?xml version="1.0" encoding="utf-8"?>
            <Settings>
              <prefixtextBox />
              <filterparamBoxV />
              <filterparamBoxA> -af "aresample=48000:resampler=soxr"</filterparamBoxA>
              <encparamBox> -f mp3
             -c:v none
             -c:a libmp3lame -b:a 320k
             -sn -map_metadata -1 -map_chapters -1</encparamBox>
              <tonemapParam>unused</tonemapParam>
            </Settings>
            """;

    private static final String VIDEO_XML = """
            <?xml version="1.0" encoding="utf-8"?>
            <Settings>
              <prefixtextBox>[SHANA]</prefixtextBox>
              <filterparamBoxV> -vf "shanasubtitle=0"</filterparamBoxV>
              <filterparamBoxA />
              <encparamBox> -f mp4
             -c:v libx265 -crf:v 23.0 -preset:v faster -tune:v none -libx265main10
             -c:a libfdk_aac -b:a 320k
             -sn -map_metadata -1 -map_chapters -1</encparamBox>
              <tonemapParam>zscale=transfer=linear:npl=100,format=gbrpf32le,zscale=primaries=bt709,tonemap=tonemap=hable:desat=0,zscale=transfer=bt709:matrix=bt709:range=tv,format=yuv420p</tonemapParam>
            </Settings>
            """;

    @Test
    void audioPresetTranslatesToIndependentFfmpegArguments() {
        var preset = SongMediaCompressor.parsePreset(
                AUDIO_XML, SongMediaCompressor.Kind.AUDIO_MP3);

        assertEquals(List.of(
                "-af", "aresample=48000:resampler=soxr",
                "-f", "mp3",
                "-vn",
                "-c:a", "libmp3lame", "-b:a", "320k",
                "-sn", "-map_metadata", "-1", "-map_chapters", "-1"),
                preset.arguments());
        assertEquals("", preset.prefix());
    }

    @Test
    void videoPresetRemovesShanaOnlyFlagsAndPrefix() {
        var preset = SongMediaCompressor.parsePreset(
                VIDEO_XML, SongMediaCompressor.Kind.VIDEO_MP4);

        assertEquals("[SHANA]", preset.prefix());
        assertTrue(preset.arguments().containsAll(List.of(
                "-f", "mp4",
                "-c:v", "libx265", "-crf:v", "23.0", "-preset:v", "faster",
                "-pix_fmt", "yuv420p10le",
                "-c:a", "aac", "-b:a", "320k",
                "-sn", "-map_metadata", "-1", "-map_chapters", "-1")));
        assertFalse(preset.arguments().contains("-libx265main10"));
        assertFalse(preset.arguments().contains("libfdk_aac"));
        assertFalse(preset.arguments().contains("-tune:v"));
        assertFalse(preset.arguments().contains("none"));
        assertFalse(preset.arguments().contains("shanasubtitle=0"));
    }

    @Test
    void quoteAwareSplitterKeepsFilterExpressionsTogether() {
        assertEquals(List.of(
                "-vf", "scale=2560:1440:flags=bicubic,shanasubtitle=0",
                "-c:v", "libx265"),
                SongMediaCompressor.splitCommandLine(
                        "-vf \"scale=2560:1440:flags=bicubic,shanasubtitle=0\" -c:v libx265"));
    }

    @Test
    void installedShanaPresetsLoadWhenAvailable() {
        Path directory = Path.of("C:/Tools/ShanaEncoder/presets");
        Assumptions.assumeTrue(Files.isDirectory(directory));
        SongProperties properties = new SongProperties();
        properties.setShanaPresetDir(directory.toString());
        SongMediaCompressor compressor = new SongMediaCompressor(properties);
        Path root = Path.of("").toAbsolutePath().normalize();

        var audio = compressor.loadPreset(root, SongMediaCompressor.Kind.AUDIO_MP3);
        var video = compressor.loadPreset(root, SongMediaCompressor.Kind.VIDEO_MP4);

        assertTrue(audio.arguments().contains("libmp3lame"));
        assertTrue(video.arguments().contains("libx265"));
        assertTrue(video.arguments().contains("yuv420p10le"));
        assertEquals("[SHANA]", video.prefix());
    }

    @Test
    void leadingId3PrefixBeforeMp4IsDetectedAndStripped(@TempDir Path tempDir) throws Exception {
        byte[] payload = mp4Box("ftypmp42\0\0\0\0", 8);
        byte[] sourceBytes = concat(id3Header(4, 0, 16), new byte[16], payload);
        Path source = tempDir.resolve("with-id3.mp4");
        Files.write(source, sourceBytes);

        long prefixSize = SongMediaCompressor.leadingId3v2PrefixSize(source);

        assertEquals(26, prefixSize);
        Path stripped = tempDir.resolve("stripped.mp4");
        SongMediaCompressor.copyFromOffset(source, stripped, prefixSize);
        assertArrayEquals(payload, Files.readAllBytes(stripped));
    }

    @Test
    void id3V4FooterIsIncludedInPrefixSize(@TempDir Path tempDir) throws Exception {
        byte[] payload = mp4Box("ftypisom\0\0\0\0", 8);
        byte[] sourceBytes = concat(id3Header(4, 0x10, 7), new byte[7], new byte[10], payload);
        Path source = tempDir.resolve("footer.mp4");
        Files.write(source, sourceBytes);

        assertEquals(27, SongMediaCompressor.leadingId3v2PrefixSize(source));
    }

    @Test
    void id3PrefixOnMp3IsNotTreatedAsMp4(@TempDir Path tempDir) throws Exception {
        byte[] sourceBytes = concat(
                id3Header(4, 0, 8), new byte[8], new byte[]{(byte) 0xFF, (byte) 0xFB, 0x10, 0x00});
        Path source = tempDir.resolve("song.mp4");
        Files.write(source, sourceBytes);

        assertEquals(0, SongMediaCompressor.leadingId3v2PrefixSize(source));
    }

    @Test
    void plainMp4AndMalformedOrTruncatedId3AreIgnored(@TempDir Path tempDir) throws Exception {
        Path plain = tempDir.resolve("plain.mp4");
        Files.write(plain, mp4Box("ftypmp42\0\0\0\0", 8));
        assertEquals(0, SongMediaCompressor.leadingId3v2PrefixSize(plain));

        byte[] malformed = concat(id3Header(4, 0, 8), new byte[8], mp4Box("ftypmp42\0\0\0\0", 8));
        malformed[6] = (byte) 0x80;
        Path badSize = tempDir.resolve("bad-size.mp4");
        Files.write(badSize, malformed);
        assertEquals(0, SongMediaCompressor.leadingId3v2PrefixSize(badSize));

        Path truncated = tempDir.resolve("truncated.mp4");
        Files.write(truncated, concat(id3Header(4, 0, 100), new byte[4]));
        assertEquals(0, SongMediaCompressor.leadingId3v2PrefixSize(truncated));
    }

    private static byte[] id3Header(int version, int flags, int size) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("ID3".getBytes(StandardCharsets.ISO_8859_1));
        out.write(version);
        out.write(0);
        out.write(flags);
        out.write((size >> 21) & 0x7F);
        out.write((size >> 14) & 0x7F);
        out.write((size >> 7) & 0x7F);
        out.write(size & 0x7F);
        return out.toByteArray();
    }

    private static byte[] mp4Box(String typeAndPayload, int payloadSize) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int size = 8 + payloadSize;
        out.write((size >> 24) & 0xFF);
        out.write((size >> 16) & 0xFF);
        out.write((size >> 8) & 0xFF);
        out.write(size & 0xFF);
        byte[] text = typeAndPayload.getBytes(StandardCharsets.ISO_8859_1);
        out.writeBytes(Arrays.copyOf(text, 8 + payloadSize));
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
