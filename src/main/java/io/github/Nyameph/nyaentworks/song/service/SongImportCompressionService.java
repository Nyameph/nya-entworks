package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.common.config.ConditionalOnSong;
import io.github.Nyameph.nyaentworks.common.file.RecycleBin;
import io.github.Nyameph.nyaentworks.common.media.MediaExtensions;
import io.github.Nyameph.nyaentworks.song.service.SongMediaCompressor.Kind;
import io.github.Nyameph.nyaentworks.song.service.SongMediaCompressor.Preset;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compresses files selected by the unarchived page's “添加文件” flow before
 * adding the whole group to its target directory.
 *
 * <p>Sources are copied into {@code 歌曲待压缩/.nya-import} first. Only after
 * every output has been produced does the whole group move to its final target.
 * Any failure removes this working subtree and leaves the original sources
 * untouched so the task can be retried.
 */
@ConditionalOnSong
@Service
@RequiredArgsConstructor
@Slf4j
public class SongImportCompressionService {

    private static final String WORK_SUBDIR = ".nya-import";

    public enum Action {
        COPY,
        AUDIO_TO_MP3,
        VIDEO_TO_MP4
    }

    public record FileTask(Path source, Path target, Action action) {
        boolean noOp() {
            return action == Action.COPY && samePath(source, target);
        }
    }

    public record Result(
            int placedFiles,
            int recycledSources,
            List<String> warnings
    ) {
    }

    private record Item(
            int index,
            FileTask task,
            Path inputCopy,
            Path outputFile,
            boolean noOp
    ) {
    }

    private record Placed(Item item, boolean movedOriginal, boolean replacedInPlace) {
    }

    @FunctionalInterface
    interface Recycler {
        Map<String, String> recycle(List<String> paths);
    }

    private final SongMediaCompressor mediaCompressor;
    // 转换后的旧格式是用户源文件，不能永久删；默认走项目的回收站原语。
    private Recycler recycler = RecycleBin::recycleAll;

    void setRecyclerForTest(Recycler value) {
        recycler = value == null ? RecycleBin::recycleAll : value;
    }

    public static Action actionFor(String fileName) {
        if (MediaExtensions.isVideo(fileName)) {
            return Action.VIDEO_TO_MP4;
        }
        if (MediaExtensions.isAudio(fileName)
                && !"mp3".equalsIgnoreCase(MediaExtensions.extension(fileName))) {
            return Action.AUDIO_TO_MP3;
        }
        return Action.COPY;
    }

    public static String outputSuffix(String fileName) {
        return outputSuffix(fileName, actionFor(fileName));
    }

    public static String outputSuffix(String fileName, Action action) {
        String suffix = rawSuffix(fileName);
        if (action == Action.VIDEO_TO_MP4) {
            return ".mp4".equalsIgnoreCase(suffix) ? suffix : ".mp4";
        }
        if (action == Action.AUDIO_TO_MP3) {
            return ".mp3".equalsIgnoreCase(suffix) ? suffix : ".mp3";
        }
        return suffix;
    }

    private static String rawSuffix(String fileName) {
        String name = StringUtils.defaultString(fileName);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot) : "";
    }

    public Result apply(
            Path root,
            Path stagingDir,
            List<FileTask> tasks,
            AsyncTaskContext context
    ) {
        return SongCompressionWorkspace.locked(
                () -> applyLocked(root, stagingDir, tasks, context));
    }

    private Result applyLocked(
            Path root,
            Path stagingDir,
            List<FileTask> tasks,
            AsyncTaskContext context
    ) {
        if (tasks == null || tasks.isEmpty()) {
            return new Result(0, 0, List.of());
        }
        log(context, "正在准备歌曲待压缩工作区…");
        Path workspace = SongCompressionWorkspace.directory(stagingDir);
        Path work = workspace.resolve(WORK_SUBDIR);
        Path inputDir = work.resolve("input");
        Path outputDir = work.resolve("output");
        try {
            clearTree(work);
            Files.createDirectories(inputDir);
            Files.createDirectories(outputDir);
            validateTasks(tasks);
            List<Item> items = prepareOutputs(root, inputDir, outputDir, tasks, context);
            List<Placed> placed = placeWholeGroup(items, context);
            Result result = removeConsumedSources(items, tasks);
            log(context, "整组 " + placed.size() + " 个文件已放入目标目录");
            return result;
        } catch (IOException | RuntimeException e) {
            if (context != null) {
                context.log("添加/压缩失败，已清理本组半成品，原文件保留可重试："
                        + e.getMessage());
            }
            throw e instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException("压缩并添加歌曲失败：" + e.getMessage(), e);
        } finally {
            try {
                clearTree(work);
            } catch (IOException cleanupError) {
                log.warn("清理歌曲待压缩目录下的导入工作区失败：{}", work, cleanupError);
            }
        }
    }

    private void validateTasks(List<FileTask> tasks) {
        Set<String> targetKeys = new HashSet<>();
        Set<String> sourceKeys = new HashSet<>();
        for (FileTask task : tasks) {
            if (task == null || task.source() == null || task.target() == null
                    || task.action() == null) {
                throw new IllegalArgumentException("添加文件清单里有无效项");
            }
            Path source = normalize(task.source());
            Path target = normalize(task.target());
            if (!Files.isRegularFile(source)) {
                throw new IllegalStateException("源文件不在：" + source);
            }
            String sourceKey = pathKey(source);
            if (!sourceKeys.add(sourceKey)) {
                throw new IllegalArgumentException("同一个源文件被重复加入：" + source);
            }
            String targetKey = pathKey(target);
            if (!targetKeys.add(targetKey)) {
                throw new IllegalArgumentException("两个文件会落到同一个目标路径：" + target
                        + "。给其中一个填个编号就能分开");
            }
            if (Files.exists(target) && !sourceKey.equals(targetKey)) {
                throw new IllegalStateException("目标已存在同名文件，拒绝覆盖：" + target);
            }
        }
    }

    private List<Item> prepareOutputs(
            Path root,
            Path inputDir,
            Path outputDir,
            List<FileTask> tasks,
            AsyncTaskContext context
    ) throws IOException {
        boolean needsAudio = tasks.stream()
                .anyMatch(task -> task.action() == Action.AUDIO_TO_MP3);
        boolean needsVideo = tasks.stream()
                .anyMatch(task -> task.action() == Action.VIDEO_TO_MP4);
        if (needsAudio || needsVideo) {
            mediaCompressor.verifyFfmpeg(root);
        }
        Preset audioPreset = needsAudio
                ? mediaCompressor.loadPreset(root, Kind.AUDIO_MP3) : null;
        Preset videoPreset = needsVideo
                ? mediaCompressor.loadPreset(root, Kind.VIDEO_MP4) : null;

        List<Item> items = new ArrayList<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            FileTask task = tasks.get(i);
            boolean noOp = task.noOp();
            Path inputCopy = null;
            Path outputFile = null;
            if (!noOp) {
                Path source = normalize(task.source());
                Path target = normalize(task.target());
                inputCopy = inputDir.resolve(i + "_" + safeName(source.getFileName().toString()));
                Files.copy(source, inputCopy);
                if (task.action() != Action.COPY) {
                    outputFile = outputDir.resolve(target.getFileName().toString());
                    if (context != null) {
                        context.message("正在压缩 " + source.getFileName() + "…");
                    }
                    log(context, "压缩 " + source.getFileName() + " → "
                            + target.getFileName());
                    Path temp = outputFile.resolveSibling(
                            outputFile.getFileName() + ".nya-part");
                    mediaCompressor.compress(
                            root,
                            task.action() == Action.AUDIO_TO_MP3 ? audioPreset : videoPreset,
                            inputCopy,
                            temp
                    );
                    moveReplacing(temp, outputFile);
                }
                if (outputFile != null
                        && (!Files.isRegularFile(outputFile) || Files.size(outputFile) <= 0)) {
                    throw new IOException("压缩后的文件无效：" + outputFile);
                }
            }
            items.add(new Item(i, task, inputCopy, outputFile, noOp));
        }
        return items;
    }

    private List<Placed> placeWholeGroup(List<Item> items, AsyncTaskContext context)
            throws IOException {
        List<Item> active = items.stream().filter(item -> !item.noOp()).toList();
        if (active.isEmpty()) {
            return List.of();
        }
        for (Item item : active) {
            Path target = normalize(item.task().target());
            boolean sameAsSource = samePath(item.task().source(), target);
            if (Files.exists(target) && !sameAsSource) {
                throw new IOException("目标已存在同名文件，拒绝覆盖：" + target);
            }
        }
        List<Placed> placed = new ArrayList<>();
        try {
            for (Item item : active) {
                Path target = normalize(item.task().target());
                Files.createDirectories(target.getParent());
                if (item.task().action() == Action.COPY) {
                    moveWithoutReplace(normalize(item.task().source()), target);
                    placed.add(new Placed(item, true, false));
                } else {
                    boolean replaceInPlace = samePath(item.task().source(), target);
                    if (replaceInPlace) {
                        moveReplacing(item.outputFile(), target);
                    } else {
                        moveWithoutReplace(item.outputFile(), target);
                    }
                    placed.add(new Placed(item, false, replaceInPlace));
                }
                if (context != null) {
                    context.progress(placed.size(), active.size(),
                            "已放入 " + target.getFileName());
                }
            }
            return placed;
        } catch (IOException | RuntimeException e) {
            for (int i = placed.size() - 1; i >= 0; i--) {
                Placed done = placed.get(i);
                Path target = normalize(done.item().task().target());
                try {
                    if (done.movedOriginal()) {
                        moveWithoutReplace(target, normalize(done.item().task().source()));
                    } else if (done.replacedInPlace()) {
                        copyReplacing(done.item().inputCopy(), target);
                    } else {
                        Files.deleteIfExists(target);
                    }
                } catch (IOException rollbackFailed) {
                    e.addSuppressed(rollbackFailed);
                }
            }
            throw e;
        }
    }

    private Result removeConsumedSources(List<Item> items, List<FileTask> tasks) {
        Set<String> finalTargets = new HashSet<>();
        for (FileTask task : tasks) {
            finalTargets.add(pathKey(task.target()));
        }
        List<String> warnings = new ArrayList<>();
        List<String> obsoleteSources = new ArrayList<>();
        for (Item item : items) {
            if (item.noOp() || item.task().action() == Action.COPY) {
                continue;
            }
            Path source = normalize(item.task().source());
            if (finalTargets.contains(pathKey(source))) {
                continue;
            }
            if (Files.exists(source)) {
                obsoleteSources.add(source.toString());
            }
        }
        int recycled = 0;
        if (!obsoleteSources.isEmpty()) {
            try {
                Map<String, String> failures = recycler.recycle(List.copyOf(obsoleteSources));
                recycled = obsoleteSources.size() - failures.size();
                for (var failure : failures.entrySet()) {
                    String warning = "已添加新格式，但原文件未能送入回收站："
                            + failure.getKey() + "：" + failure.getValue();
                    warnings.add(warning);
                    log.warn(warning);
                }
            } catch (RuntimeException e) {
                String warning = "已添加新格式，但原文件未能送入回收站："
                        + e.getMessage();
                warnings.add(warning);
                log.warn(warning, e);
            }
        }
        return new Result(items.stream().filter(item -> !item.noOp()).toList().size(),
                recycled, List.copyOf(warnings));
    }

    private static void copyReplacing(Path source, Path target) throws IOException {
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void moveWithoutReplace(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(from, to);
        }
    }

    private static void moveReplacing(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void clearTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static String safeName(String value) {
        String name = StringUtils.defaultString(value)
                .replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_")
                .strip();
        return name.isBlank() ? "file.bin" : name;
    }

    private static boolean samePath(Path left, Path right) {
        return pathKey(left).equals(pathKey(right));
    }

    private static String pathKey(Path path) {
        return normalize(path).toString().toLowerCase(Locale.ROOT);
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static void log(AsyncTaskContext context, String message) {
        if (context != null) {
            context.log(message);
        }
    }
}
