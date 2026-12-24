package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.common.config.ConditionalOnSong;
import io.github.Nyameph.nyaentworks.common.tool.ProcessTree;
import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Translates the selected ShanaEncoder XML presets into plain ffmpeg commands.
 *
 * <p>The installed ffmpeg is the regular gyan build, not ShanaEncoder's custom
 * build. Shana-only flags such as {@code -libx265main10}, {@code shanasubtitle},
 * {@code shanakeyframe} and {@code libfdk_aac} therefore have to be translated.
 */
@ConditionalOnSong
@Component
@RequiredArgsConstructor
public class SongMediaCompressor {

    private static final Duration CONVERT_TIMEOUT = Duration.ofHours(12);

    public enum Kind {
        AUDIO_MP3("音频.xml"),
        VIDEO_MP4("视频.xml");

        private final String fileName;

        Kind(String fileName) {
            this.fileName = fileName;
        }

        public String fileName() {
            return fileName;
        }
    }

    /**
     * @param prefix    Shana 的自动文件名前缀；直接调用 ffmpeg 时不使用，最终文件不会带它
     * @param arguments 已翻译为普通 ffmpeg 可识别的参数
     */
    public record Preset(String prefix, List<String> arguments) {
    }

    private record PresetXml(
            String prefix,
            String videoFilter,
            String audioFilter,
            String encoderArguments,
            String tonemap
    ) {
    }

    private final SongProperties properties;

    public void verifyFfmpeg(Path root) {
        List<String> command = List.of(ffmpegCommand(root), "-version");
        ToolResult result = run(command, root, Duration.ofSeconds(20), "ffmpeg 可用性检查");
        if (result.exitCode() != 0) {
            throw new IllegalStateException("ffmpeg 不可用：" + result.output());
        }
    }

    public Preset loadPreset(Path root, Kind kind) {
        Path file = presetDirectory(root).resolve(kind.fileName()).normalize();
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("找不到 ShanaEncoder 预设：" + file
                    + "。请在配置中填写 nya-entworks.song.shana-preset-dir");
        }
        try {
            return parsePreset(Files.readString(file, StandardCharsets.UTF_8), kind);
        } catch (IOException e) {
            throw new IllegalStateException("读取 ShanaEncoder 预设失败：" + file
                    + "：" + e.getMessage(), e);
        }
    }

    static Preset parsePreset(String xml, Kind kind) {
        PresetXml raw = readPresetXml(xml);
        List<String> tokens = new ArrayList<>();
        tokens.addAll(splitCommandLine(raw.videoFilter()));
        tokens.addAll(splitCommandLine(raw.audioFilter()));
        tokens.addAll(splitCommandLine(raw.encoderArguments()));
        List<String> translated = translate(tokens, raw.tonemap(), kind);
        boolean hasFormat = false;
        for (int i = 0; i < translated.size(); i++) {
            if ("-f".equals(translated.get(i))) {
                hasFormat = true;
                break;
            }
        }
        if (!hasFormat) {
            translated.add("-f");
            translated.add(kind == Kind.AUDIO_MP3 ? "mp3" : "mp4");
        }
        return new Preset(StringUtils.trimToEmpty(raw.prefix()), List.copyOf(translated));
    }

    /**
     * Runs ffmpeg from {@code source} to {@code temporaryTarget}. The caller owns
     * the atomic rename from the temporary path to the final work file.
     */
    public void compress(
            Path root,
            Preset preset,
            Path source,
            Path temporaryTarget
    ) {
        Path temporaryInput = null;
        try {
            Path input = source;
            try {
                long id3Prefix = leadingId3v2PrefixSize(source);
                if (id3Prefix > 0) {
                    temporaryInput = Files.createTempFile("nya-mp4-input-", ".mp4");
                    copyFromOffset(source, temporaryInput, id3Prefix);
                    input = temporaryInput;
                }
            } catch (IOException e) {
                throw new IllegalStateException("准备 ffmpeg 输入失败：" + source, e);
            }

            List<String> command = new ArrayList<>();
            command.add(ffmpegCommand(root));
            command.add("-nostdin");
            command.add("-y");
            command.add("-hide_banner");
            command.add("-loglevel");
            command.add("error");
            command.add("-i");
            command.add(input.toString());
            if (preset.arguments().stream().anyMatch("-vn"::equalsIgnoreCase)
                    && preset.arguments().stream().noneMatch("-map"::equalsIgnoreCase)) {
                // 音频成品固定取容器里的第一条音轨；视频容器可能还有第二条评论 / 伴奏轨。
                command.add("-map");
                command.add("0:a:0");
            }
            command.addAll(preset.arguments());
            command.add(temporaryTarget.toString());
            ToolResult result = run(command, root, CONVERT_TIMEOUT, "ffmpeg 压缩");
            if (result.exitCode() != 0) {
                if (missingAudioStream(result.output())) {
                    throw new MissingAudioStreamException(
                            "源文件没有音频流，无法转换为音频：" + source.getFileName());
                }
                throw new IllegalStateException("ffmpeg 压缩失败（退出码 "
                        + result.exitCode() + "）："
                        + SongMediaCompressor.abbreviatedOutput(result.output()));
            }
            try {
                if (!Files.isRegularFile(temporaryTarget) || Files.size(temporaryTarget) <= 0) {
                    throw new IllegalStateException("ffmpeg 未生成有效的压缩文件：" + temporaryTarget);
                }
            } catch (IOException e) {
                throw new IllegalStateException("检查 ffmpeg 输出失败：" + temporaryTarget, e);
            }
        } finally {
            if (temporaryInput != null) {
                try {
                    Files.deleteIfExists(temporaryInput);
                } catch (IOException ignored) {
                    // 临时输入清理失败不影响压缩结果。
                }
            }
        }
    }

    static boolean missingAudioStream(String output) {
        return output != null
                && output.contains("matches no streams")
                && output.contains("0:a:0");
    }

    static String abbreviatedOutput(String output) {
        if (output == null) {
            return "";
        }
        String text = output.strip();
        if (text.length() <= 1200) {
            return text;
        }
        int head = 500;
        int tail = 300;
        return text.substring(0, head)
                + "\n…（省略 " + (text.length() - head - tail) + " 字符）…\n"
                + text.substring(text.length() - tail);
    }

    /**
     * 源文件确实没有音轨（例如纯画面的视频附件），不是 ffmpeg 或预设坏了。
     */
    static class MissingAudioStreamException extends IllegalStateException {
        MissingAudioStreamException(String message) {
            super(message);
        }
    }

    /**
     * 某些 MP4 开头被写入了一段 ID3v2 标签。ffmpeg 的 mov 解复用器不会跳过它，
     * 会直接报 {@code moov atom not found}；这里返回可安全剥离的前缀长度。
     */
    static long leadingId3v2PrefixSize(Path source) throws IOException {
        long fileSize = Files.size(source);
        if (fileSize < 18) {
            return 0;
        }
        try (InputStream input = Files.newInputStream(source)) {
            byte[] header = input.readNBytes(10);
            if (header.length < 10
                    || header[0] != 'I' || header[1] != 'D' || header[2] != '3') {
                return 0;
            }
            int version = header[3] & 0xFF;
            if (version < 2 || version > 4 || (header[4] & 0xFF) == 0xFF) {
                return 0;
            }
            for (int i = 6; i < 10; i++) {
                if ((header[i] & 0x80) != 0) {
                    return 0;
                }
            }
            long tagSize = ((long) (header[6] & 0x7F) << 21)
                    | ((long) (header[7] & 0x7F) << 14)
                    | ((long) (header[8] & 0x7F) << 7)
                    | (header[9] & 0x7F);
            long footerSize = version == 4 && (header[5] & 0x10) != 0 ? 10 : 0;
            long prefixSize = 10 + tagSize + footerSize;
            if (prefixSize + 8 > fileSize) {
                return 0;
            }
            input.skipNBytes(prefixSize - 10);
            byte[] boxHeader = input.readNBytes(8);
            if (boxHeader.length < 8
                    || boxHeader[4] != 'f' || boxHeader[5] != 't'
                    || boxHeader[6] != 'y' || boxHeader[7] != 'p') {
                return 0;
            }
            long boxSize = ((long) (boxHeader[0] & 0xFF) << 24)
                    | ((long) (boxHeader[1] & 0xFF) << 16)
                    | ((long) (boxHeader[2] & 0xFF) << 8)
                    | (boxHeader[3] & 0xFF);
            return boxSize == 0 || boxSize == 1 || boxSize >= 8 ? prefixSize : 0;
        }
    }

    static void copyFromOffset(Path source, Path target, long offset) throws IOException {
        try (InputStream input = Files.newInputStream(source);
             var output = Files.newOutputStream(target)) {
            input.skipNBytes(offset);
            input.transferTo(output);
        }
    }

    private String ffmpegCommand(Path root) {
        String configured = StringUtils.defaultIfBlank(
                properties.getFfmpegCommand(), "ffmpeg").strip();
        if (configured.indexOf('/') < 0 && configured.indexOf('\\') < 0) {
            return configured;
        }
        Path path = Path.of(configured);
        if (!path.isAbsolute()) {
            path = root.resolve(path);
        }
        return path.toAbsolutePath().normalize().toString();
    }

    private Path presetDirectory(Path root) {
        String configured = StringUtils.trimToNull(properties.getShanaPresetDir());
        if (configured != null) {
            Path path = Path.of(configured);
            return (path.isAbsolute() ? path : root.resolve(path))
                    .toAbsolutePath().normalize();
        }
        String environment = StringUtils.trimToNull(System.getenv("SHANA_PRESET_DIR"));
        if (environment != null) {
            return Path.of(environment).toAbsolutePath().normalize();
        }
        for (String variable : List.of("ProgramFiles", "ProgramFiles(x86)")) {
            String base = StringUtils.trimToNull(System.getenv(variable));
            if (base == null) {
                continue;
            }
            Path candidate = Path.of(base).resolve("ShanaEncoder").resolve("presets");
            if (Files.isDirectory(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException(
                "找不到 ShanaEncoder 预设目录。请配置 nya-entworks.song.shana-preset-dir");
    }

    private ToolResult run(
            List<String> command,
            Path root,
            Duration timeout,
            String label
    ) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(root.toFile());
            builder.redirectErrorStream(true);
            process = builder.start();
            Process started = process;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> {
                try (InputStream input = started.getInputStream()) {
                    input.transferTo(buffer);
                } catch (Exception ignored) {
                    // 退出码和已有输出在下面统一处理
                }
            });
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException(label + "超时（"
                        + timeout.toMinutes() + " 分钟），已终止");
            }
            reader.join(5000);
            return new ToolResult(
                    process.exitValue(),
                    buffer.toString(StandardCharsets.UTF_8).strip()
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessTree.destroyForcibly(process);
            throw new IllegalStateException(label + "被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("启动 " + label + " 失败："
                    + e.getMessage(), e);
        }
    }

    private record ToolResult(int exitCode, String output) {
    }

    private static PresetXml readPresetXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setExpandEntityReferences(false);
            Document document = factory.newDocumentBuilder().parse(
                    new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            Element root = document.getDocumentElement();
            return new PresetXml(
                    elementText(root, "prefixtextBox"),
                    elementText(root, "filterparamBoxV"),
                    elementText(root, "filterparamBoxA"),
                    elementText(root, "encparamBox"),
                    elementText(root, "tonemapParam")
            );
        } catch (Exception e) {
            throw new IllegalArgumentException("无法解析 ShanaEncoder 预设 XML：" + e.getMessage(), e);
        }
    }

    private static String elementText(Element root, String name) {
        NodeList nodes = root.getElementsByTagName(name);
        if (nodes.getLength() == 0) {
            return "";
        }
        return StringUtils.defaultString(nodes.item(0).getTextContent());
    }

    static List<String> splitCommandLine(String value) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean single = false;
        boolean doubleQuote = false;
        boolean started = false;
        for (int i = 0; i < StringUtils.defaultString(value).length(); i++) {
            char ch = value.charAt(i);
            if (doubleQuote) {
                if (ch == '"') {
                    doubleQuote = false;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (single) {
                if (ch == '\'') {
                    single = false;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '"') {
                doubleQuote = true;
                started = true;
            } else if (ch == '\'') {
                single = true;
                started = true;
            } else if (Character.isWhitespace(ch)) {
                if (started) {
                    result.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(ch);
                started = true;
            }
        }
        if (single || doubleQuote) {
            throw new IllegalArgumentException("ShanaEncoder 预设里的引号不成对");
        }
        if (started) {
            result.add(current.toString());
        }
        return result;
    }

    static List<String> translate(List<String> tokens, String tonemap, Kind kind) {
        List<String> result = new ArrayList<>();
        boolean main10 = false;
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            String lower = token.toLowerCase(Locale.ROOT);
            if (("-c:v".equals(lower) || "-c:v:0".equals(lower))
                    && i + 1 < tokens.size()
                    && "none".equalsIgnoreCase(tokens.get(i + 1))) {
                result.add("-vn");
                i++;
                continue;
            }
            if (("-tune:v".equals(lower) || "-tune".equals(lower))
                    && i + 1 < tokens.size()
                    && "none".equalsIgnoreCase(tokens.get(i + 1))) {
                // 普通 ffmpeg 的 libx265 不接受 tune=none；默认就是不调音。
                i++;
                continue;
            }
            if ("-libx265main10".equals(lower)) {
                if (!main10) {
                    result.add("-pix_fmt");
                    result.add("yuv420p10le");
                    main10 = true;
                }
                continue;
            }
            if ("-shanakeyframe".equals(lower)) {
                // Shana 的自动关键帧间隔是前端插件行为，不传给普通 ffmpeg。
                if (i + 1 < tokens.size()) {
                    i++;
                }
                continue;
            }
            if ("libfdk_aac".equals(lower)) {
                result.add("aac");
                continue;
            }
            if (("-vf".equals(lower) || "-af".equals(lower))
                    && i + 1 < tokens.size()) {
                String filter = translateFilter(tokens.get(i + 1), tonemap);
                if (!filter.isBlank()) {
                    result.add(token);
                    result.add(filter);
                }
                i++;
                continue;
            }
            result.add(token);
        }
        if (kind == Kind.AUDIO_MP3 && result.stream().noneMatch("-vn"::equalsIgnoreCase)) {
            result.add("-vn");
        }
        return result;
    }

    private static String translateFilter(String filter, String tonemap) {
        List<String> kept = new ArrayList<>();
        for (String raw : StringUtils.defaultString(filter).split(",")) {
            String part = raw.strip();
            if (part.isEmpty()) {
                continue;
            }
            String lower = part.toLowerCase(Locale.ROOT);
            if (lower.startsWith("shanasubtitle=")) {
                continue;
            }
            if ("shanatonemap".equals(lower)) {
                if (StringUtils.isNotBlank(tonemap)) {
                    kept.add(tonemap.strip());
                }
                continue;
            }
            if (lower.startsWith("shana")) {
                throw new IllegalArgumentException(
                        "当前 ffmpeg 不支持 ShanaEncoder 专有滤镜：" + part);
            }
            kept.add(part);
        }
        return String.join(",", kept);
    }
}
