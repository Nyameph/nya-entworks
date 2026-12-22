package io.github.Nyameph.nyaentworks.song.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.sqlite.SQLiteDataSource;
import io.github.Nyameph.nyaentworks.common.file.GroupFileOps.FileMove;
import io.github.Nyameph.nyaentworks.common.fileop.FileOpRecorder;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpLevel;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpModule;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpResult;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpSource;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpType;
import io.github.Nyameph.nyaentworks.common.fileop.service.FileOpLogService;
import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.controller.SongController;
import io.github.Nyameph.nyaentworks.song.controller.SongController.ImportFile;
import io.github.Nyameph.nyaentworks.song.controller.SongController.ImportRequest;
import io.github.Nyameph.nyaentworks.song.entity.SongGroup;
import io.github.Nyameph.nyaentworks.song.entity.SongTag;
import io.github.Nyameph.nyaentworks.song.mapper.SongFileMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongGroupMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongPlayStatMapper;
import io.github.Nyameph.nyaentworks.song.mapper.SongTagMapper;
import io.github.Nyameph.nyaentworks.song.service.SongImportService.Form;
import io.github.Nyameph.nyaentworks.song.service.SongImportService.ImportPlan;
import io.github.Nyameph.nyaentworks.song.service.SongImportService.LandingGroup;
import io.github.Nyameph.nyaentworks.song.service.SongImportService.LocatedFile;
import io.github.Nyameph.nyaentworks.song.service.SongImportService.Target;
import io.github.Nyameph.nyaentworks.song.service.SongArchiveService.GroupRef;
import io.github.Nyameph.nyaentworks.song.util.SongNameParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SongImportService} 的 plan / apply 核心（① 与 ②③ 共用那一份）。
 * {@code @TempDir} 当受管根，{@code SongSettingService} / {@code SongTagService} 用
 * Mockito 的 mock —— 后者兼作「库那侧被调了没有」的探针。不连库、不碰 {@code F:\}。
 */
public class SongImportPlanTest {

    @TempDir
    Path root;

    private final SongSettingService settingService = mock(SongSettingService.class);
    private final SongTagService tagService = mock(SongTagService.class);
    private final SongSyncService syncService = mock(SongSyncService.class);
    private final SongMediaCompressor mediaCompressor = mock(SongMediaCompressor.class);
    private final SongImportCompressionService importCompressionService =
            new SongImportCompressionService(mediaCompressor);

    private SongImportCompressionService compressionService() {
        return importCompressionService;
    }

    private SongProperties properties() throws IOException {
        SongProperties properties = new SongProperties();
        properties.setSongDir(root.resolve("成品-歌曲").toString());
        properties.setStagingDir(root.resolve("staging").resolve("歌曲").toString());
        properties.setTemplateDir(root.resolve("模板").toString());
        properties.setOnlyOriginalDir(root.resolve("仅原曲").toString());
        Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Files.createDirectories(root.resolve("staging").resolve("歌曲"));
        return properties;
    }

    private SongImportService service() throws IOException {
        SongProperties properties = properties();
        return new SongImportService(new SongGroupService(properties),
                settingService, tagService, properties, syncService,
                compressionService());
    }

    /** 用临时目录内的真实删除模拟回收站，避免单测往开发者回收站里塞文件。 */
    private static void useFakeRecycler(SongImportService svc, List<String> recycled) {
        svc.setRecyclerForTest(paths -> {
            recycled.addAll(paths);
            for (String path : paths) {
                try {
                    Files.deleteIfExists(Path.of(path));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return Map.of();
        });
    }

    private Path staging() throws IOException {
        return Files.createDirectories(root.resolve("staging").resolve("歌曲"));
    }

    private static Path touch(Path dir, String name) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, "x");
        return file;
    }

    private ImportRequest request(Path dir, String artists, String title, String original,
                                  boolean rename, String target, Integer score,
                                  ImportFile... files) {
        return new ImportRequest(List.of(files), artists, title, original, rename,
                target, score, null);
    }

    // ==================== ① 的 plan ====================

    @Test
    public void duplicateTargetsBlockedWithNameBothFiles() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        touch(dir, "乙.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null,
                new ImportFile(dir.resolve("甲.mp4").toString(), null),
                new ImportFile(dir.resolve("乙.mp4").toString(), null)));
        String reason = plan.plan().firstBlockedReason();
        assertNotNull(reason);
        assertTrue(reason.contains("甲.mp4") && reason.contains("乙.mp4"), "要指名是哪两个文件：" + reason);
        assertTrue(reason.contains("编号"), "建议里要教怎么填：" + reason);
    }

    @Test
    public void versionSeparatesTargets() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        touch(dir, "乙.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null,
                new ImportFile(dir.resolve("甲.mp4").toString(), null),
                new ImportFile(dir.resolve("乙.mp4").toString(), "2")));
        assertNull(plan.plan().blockedReason());
        assertEquals(2, plan.plan().moves().size());
        assertNotEqualsIgnoreCase(plan.plan().moves().get(0).toPath(),
                plan.plan().moves().get(1).toPath());
    }

    private static void assertNotEqualsIgnoreCase(String a, String b) {
        assertTrue(!a.equalsIgnoreCase(b), "两条目标路径不该相同：" + a + " vs " + b);
    }

    @Test
    public void targetExistsBlocked() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        touch(staging(), "张三 - 歌（原曲）.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(dir.resolve("甲.mp4").toString(), null)));
        assertTrue(plan.plan().blocked(), "目标已存在同名要走 FileMove.blockedReason");
        assertTrue(plan.plan().firstBlockedReason().contains("目标已存在"));
    }

    @Test
    public void missingSourceBlocked() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(dir.resolve("不在.mp4").toString(), null)));
        assertTrue(plan.plan().blocked());
        assertTrue(plan.plan().firstBlockedReason().contains("源文件不在"));
    }

    @Test
    public void lyricOnlyNotBlockedByPlan() throws IOException {
        // 「至少一个媒体文件」是表单闸门，plan 不做 —— 只有歌词也能排出清单
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.lrc");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(dir.resolve("甲.lrc").toString(), null)));
        assertNull(plan.plan().blockedReason());
        assertEquals(1, plan.plan().moves().size());
    }

    @Test
    public void versionWithHashBlocked() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(dir.resolve("甲.mp4").toString(), "2#幼")));
        String reason = plan.plan().firstBlockedReason();
        assertNotNull(reason);
        assertTrue(reason.contains("甲.mp4"), "要指出是哪个文件：" + reason);
        assertTrue(reason.contains("#"));
    }

    @Test
    public void blankFormBlocked() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        for (int i = 0; i < 3; i++) {
            String artists = i == 0 ? " " : "张三";
            String title = i == 1 ? " " : "歌";
            String original = i == 2 ? " " : "原曲";
            ImportPlan plan = service().planImport(request(dir, artists, title, original, true,
                    "staging", null, new ImportFile(dir.resolve("甲.mp4").toString(), null)));
            assertTrue(plan.plan().firstBlockedReason().contains("作者、曲名、原曲名都要填")
                            || plan.plan().firstBlockedReason().contains("作者 / 曲名 / 原曲名都要填"),
                    plan.plan().firstBlockedReason());
        }
    }

    @Test
    public void missingPartitionBlockedNotThrown() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        // #7分区 没建：blockedReason、不创建目录、不抛
        SongProperties properties = properties();
        SongImportService svc = new SongImportService(new SongGroupService(properties),
                settingService, tagService, properties, syncService,
                compressionService());
        ImportPlan plan = svc.planImport(request(dir, "张三", "歌", "原曲", true,
                "#7佳作", 7, new ImportFile(dir.resolve("甲.mp4").toString(), null)));
        assertNotNull(plan.plan().firstBlockedReason());
        assertTrue(plan.plan().firstBlockedReason().contains("分区"));
        assertTrue(!Files.exists(root.resolve("成品-歌曲").resolve("#7佳作")), "不许自动创建分区");
    }

    @Test
    public void stagingWithScoreBlocked() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", 9, new ImportFile(dir.resolve("甲.mp4").toString(), null)));
        assertNotNull(plan.plan().firstBlockedReason());
        assertTrue(plan.plan().firstBlockedReason().contains("同一件事"));
    }

    @Test
    public void differentVersionsMakeTwoLandingGroups() throws IOException {
        // ① 允许逐文件不同编号：按 (源目录, 目标主名) 分组算出两组目标路径
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.mp4");
        touch(dir, "乙.mp4");
        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null,
                new ImportFile(dir.resolve("甲.mp4").toString(), null),
                new ImportFile(dir.resolve("乙.mp4").toString(), "幼")));
        assertNull(plan.plan().blockedReason());
        assertEquals(2, plan.plan().moves().size());
        assertTrue(plan.plan().moves().get(0).toPath().contains("歌（原曲）.mp4"));
        assertTrue(plan.plan().moves().get(1).toPath().contains("歌（原曲）#幼.mp4"));
    }

    @Test
    public void importPlanUsesCompressedOutputSuffixes() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "源.wav");
        touch(dir, "源.mp4");
        touch(dir, "源.lrc");

        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null,
                new ImportFile(dir.resolve("源.wav").toString(), null),
                new ImportFile(dir.resolve("源.mp4").toString(), null),
                new ImportFile(dir.resolve("源.lrc").toString(), null)));

        assertNull(plan.plan().blockedReason());
        assertEquals(List.of(
                        "张三 - 歌（原曲）.mp3",
                        "张三 - 歌（原曲）.mp4",
                        "张三 - 歌（原曲）.lrc"),
                plan.plan().moves().stream().map(FileMove::toFileName).toList());
    }

    @Test
    public void convertedSuffixCollisionIsBlockedBeforeAdding() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        touch(dir, "甲.wav");
        touch(dir, "乙.flac");

        ImportPlan plan = service().planImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null,
                new ImportFile(dir.resolve("甲.wav").toString(), null),
                new ImportFile(dir.resolve("乙.flac").toString(), null)));

        assertTrue(plan.plan().blocked());
        String reason = plan.plan().firstBlockedReason();
        assertTrue(reason.contains("甲.wav") && reason.contains("乙.flac"), reason);
        assertTrue(reason.contains("mp3") && reason.contains("编号"), reason);
    }

    @Test
    public void noMovesIsLegalForApply() throws IOException {
        // mp3 已经压缩过；已经在未归档里且名字一致时合法输入，什么都不搬、也不抛
        Path staging = staging();
        Path song = touch(staging, "张三 - 歌（原曲）.mp3");
        SongImportService svc = service();
        var result = svc.applyImport(request(staging, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(song.toString(), null)));
        assertEquals(0, result.movedFiles());
        verify(settingService, never()).editSongGroup(any(), any(), any(), any(), any());
    }

    @Test
    public void crossVolumeDetectableButDisabledHere() {
        // 跨卷要用第二个 FileStore 才能构造，CI / 单盘环境做不到。保留用例：
        // crossVolumeOf 在 getFileStore 不同侧时收集文件名（见 crossVolumeOf 的实现）。
        // 真正的跨卷行为由人工回归（U 盘来源）覆盖 —— 添加歌曲设计 §7.2。
    }

    // ==================== apply：搬动 + 标签 + 库 ====================

    @Test
    public void applyMovesRenamesAndWritesTags() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path song = touch(dir, "甲.mp3");
        SongImportService svc = service();
        var result = svc.applyImport(new ImportRequest(
                List.of(new ImportFile(song.toString(), null)),
                "张三", "歌", "原曲", true, "staging", null, List.of("新标签")));
        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(staging().resolve("张三 - 歌（原曲）.mp3")));
        assertTrue(!Files.exists(song));
        // 标签按落盘后的主名算 mergeKey 写
        verify(tagService, times(1)).replaceTags(anyString(), eq(List.of("新标签")));
    }

    @Test
    public void applyArchiveDoesNotTouchLibrary() throws IOException {
        // ① 归档：libraryAnchors 恒空 —— 新导入的组库里还没有行，入库交给同步补建
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path song = touch(dir, "甲.mp3");
        SongImportService svc = service();
        var result = svc.applyImport(request(dir, "张三", "歌", "原曲", true,
                "#9超赞", 9, new ImportFile(song.toString(), null)));
        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(root.resolve("成品-歌曲").resolve("#9超赞")
                .resolve("张三 - 歌（原曲）.mp3")));
        verify(settingService, never()).editSongGroup(any(), any(), any(), any(), any());
    }

    @Test
    public void applyTagsNullSkipsTagWrite() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path song = touch(dir, "甲.mp3");
        service().applyImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(song.toString(), null)));
        verify(tagService, never()).replaceTags(anyString(), any());
    }

    @Test
    public void applyImportCompressesIntoUnarchivedAndRemovesSource() throws IOException {
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path source = touch(dir, "甲.wav");
        when(mediaCompressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("", List.of()));
        org.mockito.Mockito.doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "converted-mp3");
            return null;
        }).when(mediaCompressor).compress(any(), any(), any(), any());
        List<String> recycled = new java.util.ArrayList<>();
        importCompressionService.setRecyclerForTest(paths -> {
            for (String path : paths) {
                recycled.add(path);
                try {
                    Files.deleteIfExists(Path.of(path));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return Map.of();
        });
        SongImportService svc = service();

        var result = svc.applyImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(source.toString(), null)));

        assertEquals(1, result.movedFiles());
        Path target = staging().resolve("张三 - 歌（原曲）.mp3");
        assertTrue(Files.exists(target));
        assertEquals("converted-mp3", Files.readString(target));
        assertTrue(Files.notExists(source), "转换成功后原 wav 不应继续留在源目录");
        assertTrue(recycled.contains(source.toString()), "原格式应交给回收站原语处理");
        assertTrue(Files.notExists(root.resolve("staging").resolve("歌曲待压缩")
                .resolve(".nya-import")), "整组结束后应清掉待压缩工作区");
        verify(tagService, never()).replaceTags(anyString(), any());
    }

    @Test
    public void applyRevalidatesAndThrowsWhenBlocked() throws IOException {
        // 二次校验：源在 plan 之后被删掉，apply 里重跑 plan 会 blocked → 抛，不静默跳过
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path song = touch(dir, "甲.mp4");
        SongImportService svc = service();
        Files.delete(song);
        assertThrows(IllegalStateException.class, () ->
                svc.applyImport(request(dir, "张三", "歌", "原曲", true,
                        "staging", null, new ImportFile(song.toString(), null))));
    }

    // ==================== ②③ 共用核心：editSongGroup 必被调到 ====================

    @Test
    public void editFormCallsEditSongGroupEvenScoreNull() throws IOException {
        // ②③ 只改标签 / 只改名的情形：score == null、moves 空，editSongGroup 仍要调
        SongProperties properties = properties();
        SongImportService svc = new SongImportService(new SongGroupService(properties),
                settingService, tagService, properties, syncService,
                compressionService());
        Path staging = staging();
        Path song = touch(staging, "张三 - 歌（原曲）.mp4");
        when(settingService.editSongGroup(any(), any(), any(), any(), any())).thenReturn(true);

        LocatedFile file = new LocatedFile(song, song.getFileName().toString(),
                "张三 - 歌（原曲）", null, "|张三 - 歌（原曲）", "");
        Form form = new Form("张三", "歌", "原曲", false);
        Target target = new Target(staging, null, null);
        var result = svc.apply(List.of(new LandingGroup(List.of(file), form, target)),
                null, List.of(new GroupRef("", "张三 - 歌（原曲）")));
        assertEquals(0, result.movedFiles());
        verify(settingService, times(1)).editSongGroup(eq(""), eq("张三 - 歌（原曲）"),
                isNull(), isNull(), eq("张三 - 歌（原曲）"));
    }

    // ==================== ②③ 的 locatedFiles / planEditForm / applyEditForm ====================

    private SongController.EditFormRequest editForm(String partition, String mainName,
                                                    String artists, String title,
                                                    String original, boolean rename,
                                                    Integer score, List<String> tags,
                                                    SongController.EditFormFile... files) {
        return editFormExtra(partition, mainName, artists, title, original, rename,
                score, tags, List.of(), files);
    }

    /** 带 extraFiles（②③ 表单里「＋ 添加文件」选进来的外部文件）的版本 */
    private SongController.EditFormRequest editFormExtra(String partition, String mainName,
                                                         String artists, String title,
                                                         String original, boolean rename,
                                                         Integer score, List<String> tags,
                                                         List<SongController.ImportFile> extraFiles,
                                                         SongController.EditFormFile... files) {
        return new SongController.EditFormRequest(
                List.of(new SongController.EditFormGroup(partition, mainName, List.of(files))),
                artists, title, original, rename, null, score, tags, extraFiles, null);
    }

    private static SongController.EditFormFile file(String fileName, String version) {
        return new SongController.EditFormFile(fileName, version, null);
    }

    private static SongController.EditFormFile excluded(String fileName) {
        return new SongController.EditFormFile(fileName, null, true);
    }

    @Test
    public void editFormSourceLocatedByBackend() throws IOException {
        // 请求只给 (partition, mainName, [fileName…])，盘上真有一组 → moves 落在该组目录里
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Path song = touch(partitionDir, "张三 - 歌（原曲）.mp4");
        var plan = service().planEditForm(editForm("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", true, null, null,
                file("张三 - 歌（原曲）.mp4", "2")));
        assertNull(plan.plan().blockedReason());
        assertEquals(1, plan.plan().moves().size());
        assertTrue(plan.plan().moves().getFirst().fromPath().startsWith(partitionDir.toString()));
        assertTrue(plan.plan().moves().getFirst().toPath().contains("歌（原曲）#2.mp4"));
    }

    @Test
    public void editFormMissingFileOnDiskBlocked() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        touch(partitionDir, "张三 - 歌（原曲）.mp4");
        var plan = service().planEditForm(editForm("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", true, null, null,
                file("张三 - 歌（原曲）.srt", null)));
        assertNotNull(plan.plan().firstBlockedReason());
        assertTrue(plan.plan().firstBlockedReason().contains("先重新扫描"));
    }

    @Test
    public void editFormMissingGroupBlocked() throws IOException {
        var plan = service().planEditForm(editForm("#9超赞", "不存在的歌",
                "张三", "歌", "原曲", true, null, null,
                file("x.mp4", null)));
        assertNotNull(plan.plan().firstBlockedReason());
        assertTrue(plan.plan().firstBlockedReason().contains("重新扫描"));
    }

    @Test
    public void editFormOnlyTagsMovesEmptyButLibraryTouched() throws IOException {
        Path staging = staging();
        touch(staging, "张三 - 歌（原曲）.mp4");
        when(settingService.editSongGroup(any(), any(), any(), any(), any())).thenReturn(true);
        var result = service().applyEditForm(editForm("", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, List.of("标签A"),
                file("张三 - 歌（原曲）.mp4", "9")));
        assertEquals(0, result.movedFiles());
        verify(settingService, times(1)).editSongGroup(any(), any(), any(), any(), any());
        verify(tagService, times(1)).replaceTags(anyString(), eq(List.of("标签A")));
    }

    @Test
    public void editFormRenameWithVersionMoves() throws IOException {
        Path staging = staging();
        touch(staging, "张三 - 歌（原曲）.mp4");
        var result = service().applyEditForm(editForm("", "张三 - 歌（原曲）",
                "李四", "新歌", "新原曲", true, null, null,
                file("张三 - 歌（原曲）.mp4", "幼")));
        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(staging.resolve("李四 - 新歌（新原曲）#幼.mp4")));
    }


    @Test
    public void editFormNoRenameIgnoresVersion() throws IOException {
        Path staging = staging();
        Path song = touch(staging, "张三 - 歌（原曲）.mp4");
        // rename=false 但请求带了不同编号 → 编号被忽略，targetMainName = 现主名，不产生 moves
        var plan = service().planEditForm(editForm("", "张三 - 歌（原曲）",
                "李四", "新歌", "新原曲", false, null, null,
                file("张三 - 歌（原曲）.mp4", "9")));
        assertEquals(0, plan.plan().moves().size());
        assertTrue(Files.exists(song), "文件没动");
    }

    @Test
    public void editFormInconsistentVersionInSameGroupBlocked() throws IOException {
        Path staging = staging();
        touch(staging, "张三 - 歌（原曲）.mp4");
        touch(staging, "张三 - 歌（原曲）.lrc");
        var plan = service().planEditForm(editForm("", "张三 - 歌（原曲）",
                "李四", "新歌", "新原曲", true, null, null,
                file("张三 - 歌（原曲）.mp4", "2"),
                file("张三 - 歌（原曲）.lrc", "3")));
        assertNotNull(plan.plan().firstBlockedReason());
        assertTrue(plan.plan().firstBlockedReason().contains("不同编号"));
    }

    // ==================== 剔除 → 冗余 / extraFiles / 已归档源防双条 ====================

    @Test
    public void excludeArchivedFileMovesToRedundant() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Path keep = touch(partitionDir, "张三 - 歌（原曲）.mp4");
        Path gone = touch(partitionDir, "张三 - 歌（原曲）.lrc");
        var plan = service().planEditForm(editForm("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, null,
                file("张三 - 歌（原曲）.mp4", null), excluded("张三 - 歌（原曲）.lrc")));
        assertNull(plan.plan().blockedReason());
        // 剔除行进同一张清单，目标是「冗余」文件夹；未剔除的 mp4 没改名不搬（from==to 不进清单）
        assertEquals(1, plan.plan().moves().size());
        assertTrue(plan.plan().moves().stream().anyMatch(
                m -> m.toPath().contains("冗余") && m.fromPath().endsWith(".lrc")));

        var result = service().applyEditForm(editForm("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, null,
                file("张三 - 歌（原曲）.mp4", null), excluded("张三 - 歌（原曲）.lrc")));
        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(root.resolve("成品-歌曲").resolve("冗余")
                .resolve("张三 - 歌（原曲）.lrc")));
        assertTrue(!Files.exists(gone));
        // 库侧收尾被调到：该行置 song_id=0、main_name=冗余里的实际名
        verify(settingService).markFileRedundant(eq("#9超赞"), eq("张三 - 歌（原曲）"),
                eq("张三 - 歌（原曲）.lrc"), eq("张三 - 歌（原曲）.lrc"));
        assertTrue(Files.exists(keep), "未剔除的文件不动");
    }

    @Test
    public void excludeAllFilesOfGroupAllowed() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        touch(partitionDir, "张三 - 歌（原曲）.mp4");
        touch(partitionDir, "张三 - 歌（原曲）.lrc");
        var plan = service().planEditForm(editForm("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, null,
                excluded("张三 - 歌（原曲）.mp4"), excluded("张三 - 歌（原曲）.lrc")));
        assertNull(plan.plan().blockedReason(), "整组全部剔除 = 解散到冗余，是合法提交");
        assertEquals(2, plan.plan().moves().size());
    }

    @Test
    public void excludeStagingFilePlansRecycleAndAppliesDelete() throws IOException {
        Path staging = staging();
        Path keep = touch(staging, "张三 - 歌（原曲）.mp4");
        Path gone = touch(staging, "张三 - 歌（原曲）.lrc");
        SongController.EditFormRequest req = editForm("", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, null,
                file("张三 - 歌（原曲）.mp4", null), excluded("张三 - 歌（原曲）.lrc"));

        ImportPlan plan = service().planEditForm(req);
        assertNull(plan.plan().blockedReason());
        assertTrue(plan.plan().moves().isEmpty(),
                "没改名、没评分时，未删除的音频没有搬动项");
        assertEquals(1, plan.deletes().size());
        assertEquals(gone.toString(), plan.deletes().getFirst().fromPath());
        assertNull(plan.deletes().getFirst().toPath());
        assertEquals("EDIT", plan.plan().action(), "仍有保留文件时按编辑保存处理");

        SongImportService svc = service();
        List<String> recycled = new ArrayList<>();
        useFakeRecycler(svc, recycled);
        FileOpLogService log = mock(FileOpLogService.class);
        FileOpRecorder.bindForTest(log);
        try {
            var result = FileOpRecorder.batch(FileOpModule.SONG, FileOpSource.TASK, 1L,
                    () -> svc.applyEditForm(req));
            assertEquals(1, result.movedFiles());
            assertEquals(List.of(gone.toString()), recycled);
            assertTrue(Files.exists(keep), "未标记的音频原样留在未归档");
            assertTrue(Files.notExists(gone), "标记删除的文件已送进回收站");
            verify(log).insert(eq(FileOpModule.SONG), anyString(), eq(FileOpType.DELETE),
                    eq(FileOpLevel.GROUP), eq("删除（进回收站）"), eq(FileOpSource.TASK),
                    eq(1L), eq(gone.toString()), isNull(), eq(FileOpResult.OK), isNull());
        } finally {
            FileOpRecorder.bindForTest(null);
        }
    }

    @Test
    public void excludeStagingFileWithRenameMovesRemainingFiles() throws IOException {
        Path staging = staging();
        Path oldMain = touch(staging, "张三 - 歌（原曲）.mp4");
        Path gone = touch(staging, "张三 - 歌（原曲）.lrc");
        SongController.EditFormRequest req = editForm("", "张三 - 歌（原曲）",
                "李四", "新歌", "新原曲", true, null, null,
                file("张三 - 歌（原曲）.mp4", "幼"), excluded("张三 - 歌（原曲）.lrc"));

        ImportPlan plan = service().planEditForm(req);
        assertNull(plan.plan().blockedReason());
        assertEquals(1, plan.plan().moves().size());
        assertEquals(1, plan.deletes().size());

        SongImportService svc = service();
        List<String> recycled = new ArrayList<>();
        useFakeRecycler(svc, recycled);
        var result = svc.applyEditForm(req);

        assertEquals(2, result.movedFiles());
        assertEquals(List.of(gone.toString()), recycled);
        assertTrue(Files.notExists(oldMain));
        assertTrue(Files.notExists(gone));
        assertTrue(Files.exists(staging.resolve("李四 - 新歌（新原曲）#幼.mp4")));
    }

    @Test
    public void excludeAllStagingFilesRecyclesWholeGroup() throws IOException {
        Path staging = staging();
        Path media = touch(staging, "张三 - 歌（原曲）.mp4");
        Path lyric = touch(staging, "张三 - 歌（原曲）.lrc");
        SongController.EditFormRequest req = editForm("", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", false, null, null,
                excluded("张三 - 歌（原曲）.mp4"), excluded("张三 - 歌（原曲）.lrc"));

        ImportPlan plan = service().planEditForm(req);
        assertNull(plan.plan().blockedReason());
        assertEquals("DELETE", plan.plan().action());
        assertTrue(plan.plan().moves().isEmpty());
        assertEquals(2, plan.deletes().size());

        SongImportService svc = service();
        List<String> recycled = new ArrayList<>();
        useFakeRecycler(svc, recycled);
        var result = svc.applyEditForm(req);

        assertEquals(2, result.movedFiles());
        assertEquals(2, recycled.size());
        assertTrue(Files.notExists(media));
        assertTrue(Files.notExists(lyric));
    }

    @Test
    public void stagingRecycleFailureStopsBeforeMovingOtherFiles() throws IOException {
        Path staging = staging();
        Path media = touch(staging, "张三 - 歌（原曲）.mp4");
        Path lyric = touch(staging, "张三 - 歌（原曲）.lrc");
        SongController.EditFormRequest req = editForm("", "张三 - 歌（原曲）",
                "李四", "新歌", "新原曲", true, null, null,
                file("张三 - 歌（原曲）.mp4", "幼"), excluded("张三 - 歌（原曲）.lrc"));
        SongImportService svc = service();
        svc.setRecyclerForTest(paths -> Map.of(lyric.toString(), "拒绝访问"));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> svc.applyEditForm(req));

        assertTrue(error.getMessage().contains("没能移入回收站"));
        assertTrue(error.getMessage().contains("拒绝访问"));
        assertTrue(Files.exists(media), "回收站失败时，其他文件还没有被改名/归档");
        assertTrue(Files.exists(lyric), "送不进去也不静默永久删");
        assertTrue(Files.notExists(staging.resolve("李四 - 新歌（新原曲）#幼.mp4")));
    }

    @Test
    public void extraFilesAppendedToGroup() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        touch(partitionDir, "张三 - 歌（原曲）.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), "张三 - 歌（原曲）.lrc");
        var plan = service().planEditForm(editFormExtra("#9超赞", "张三 - 歌（原曲）",
                "张三", "歌", "原曲", true, null, null,
                List.of(new SongController.ImportFile(external.toString(), null)),
                file("张三 - 歌（原曲）.mp4", null)));
        assertNull(plan.plan().blockedReason());
        // mp4 改名后与新名一致（from==to 不进清单）；外部 lrc 是真搬动
        assertEquals(1, plan.plan().moves().size(), "既有文件 + 外部文件合并成一份清单");
        assertTrue(plan.plan().moves().stream().anyMatch(
                m -> m.fromPath().equals(external.toString())));
    }

    @Test
    public void extraVideoWithNewVersionCreatesNewVariant() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), "另一份画面.mp4");
        SongController.EditFormRequest req = editFormExtra("#9超赞", main + "#q41",
                "张三", "歌", "原曲", true, null, null,
                List.of(new ImportFile(external.toString(), "2")),
                file(main + "#q41.mp4", "q41"));

        var plan = service().planEditForm(req);

        assertNull(plan.plan().blockedReason(),
                "新视频写新编号应成为同一条目的另一个 variant，而不是挂进旧 variant 后被拦");
        FileMove extra = plan.plan().moves().stream()
                .filter(move -> move.fromPath().equals(external.toString()))
                .findFirst().orElseThrow();
        assertTrue(extra.toPath().endsWith(main + "#2.mp4"), extra.toPath());

        var result = service().applyEditForm(req);

        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(partitionDir.resolve(main + "#2.mp4")));
        verify(syncService).syncGroups(List.of(
                new GroupRef("#9超赞", main + "#q41"),
                new GroupRef("#9超赞", main + "#2")));
    }

    @Test
    public void extraMediaWithExistingVersionStillJoinsVariant() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), "另一条音轨.mp3");

        var plan = service().planEditForm(editFormExtra("#9超赞", main + "#q41",
                "张三", "歌", "原曲", true, null, null,
                List.of(new ImportFile(external.toString(), "q41")),
                file(main + "#q41.mp4", "q41")));

        assertNull(plan.plan().blockedReason());
        FileMove extra = plan.plan().moves().stream()
                .filter(move -> move.fromPath().equals(external.toString()))
                .findFirst().orElseThrow();
        assertTrue(extra.toPath().endsWith(main + "#q41.mp3"), extra.toPath());
    }

    @Test
    public void extraFileWithoutVersionKeepsBaseName() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        touch(partitionDir, main + "#wp9.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), main + ".lrc");
        SongController.EditFormRequest req = new SongController.EditFormRequest(List.of(
                new SongController.EditFormGroup("#9超赞", main + "#q41",
                        List.of(file(main + "#q41.mp4", "q41"))),
                new SongController.EditFormGroup("#9超赞", main + "#wp9",
                        List.of(file(main + "#wp9.mp4", "wp9")))),
                "张三", "歌", "原曲", true, null, null, null,
                List.of(new ImportFile(external.toString(), null)), null);

        var plan = service().planEditForm(req);

        assertNull(plan.plan().blockedReason());
        FileMove extra = plan.plan().moves().stream()
                .filter(move -> move.fromPath().equals(external.toString()))
                .findFirst().orElseThrow();
        assertTrue(extra.toPath().endsWith(main + ".lrc"),
                "无编号歌词按基础名归属，磁盘上也应保持无编号：" + extra.toPath());
    }

    @Test
    public void extraFileWithoutRenameStillFollowsVersionedGroup() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), main + ".lrc");

        var plan = service().planEditForm(editFormExtra("#9超赞", main + "#q41",
                "", "", "", false, null, null,
                List.of(new ImportFile(external.toString(), null)),
                file(main + "#q41.mp4", null)));

        assertNull(plan.plan().blockedReason());
        FileMove extra = plan.plan().moves().stream()
                .filter(move -> move.fromPath().equals(external.toString()))
                .findFirst().orElseThrow();
        assertTrue(extra.toPath().endsWith(main + ".lrc"),
                "不改名时无编号歌词仍按基础名归属：" + extra.toPath());
    }

    @Test
    public void archivedExtraRefreshesAffectedGroupMirror() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        Path external = touch(Files.createDirectories(root.resolve("下载")), main + ".lrc");
        SongController.EditFormRequest req = editFormExtra("#9超赞", main + "#q41",
                "张三", "歌", "原曲", true, null, null,
                List.of(new ImportFile(external.toString(), null)),
                file(main + "#q41.mp4", "q41"));

        service().applyEditForm(req);

        assertTrue(Files.exists(partitionDir.resolve(main + ".lrc")));
        verify(syncService).syncGroups(List.of(
                new GroupRef("#9超赞", main + "#q41")));
    }

    @Test
    public void baseNamedLyricAttachesToVersionedGroup() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        touch(partitionDir, main + "#wp9.mp4");
        touch(partitionDir, main + ".lrc");

        List<SongGroupService.SongGroup> groups =
                new SongGroupService(properties()).listArchived("#9超赞");

        assertEquals(2, groups.size());
        SongGroupService.SongGroup first = groups.stream()
                .filter(group -> group.mainName().equals(main + "#q41"))
                .findFirst().orElseThrow();
        assertEquals(List.of(main + ".lrc"), first.lyricFiles());
    }

    @Test
    public void versionedOrphanLyricDoesNotAttachByBase() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        touch(partitionDir, main + "#wp9.lrc");

        List<SongGroupService.SongGroup> groups =
                new SongGroupService(properties()).listArchived("#9超赞");

        assertEquals(List.of(), groups.getFirst().lyricFiles());
    }

    @Test
    public void editFormKeepsSharedLyricUnnumbered() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）";
        touch(partitionDir, main + "#q41.mp4");
        touch(partitionDir, main + ".lrc");

        var plan = service().planEditForm(editForm("#9超赞", main + "#q41",
                "", "", "", false, null, null,
                file(main + "#q41.mp4", null), file(main + ".lrc", null)));

        assertNull(plan.plan().blockedReason());
        assertEquals(0, plan.plan().moves().size(),
                "日常保存不应把共享的无编号歌词改成随机版本号");
    }

    @Test
    public void archivedSourceTriggersRelocate() throws IOException {
        // ① 从已归档分区选文件：apply 落盘后必须调 relocateArchivedFile 防双条
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Path song = touch(partitionDir, "张三 - 旧歌（旧原曲）.mp3");
        when(settingService.relocateArchivedFile(
                any(), any(), any(), any(), any(), any())).thenReturn(true);
        var result = service().applyImport(request(partitionDir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(song.toString(), null)));
        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(staging().resolve("张三 - 歌（原曲）.mp3")));
        verify(settingService).relocateArchivedFile(eq("#9超赞"), eq("张三 - 旧歌（旧原曲）"),
                eq(".mp3"), isNull(), eq("张三 - 歌（原曲）"), eq(".mp3"));
    }

    @Test
    public void archivedSourceConversionRelocatesWithNewSuffix() throws IOException {
        Path partitionDir = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Path song = touch(partitionDir, "张三 - 旧歌（旧原曲）.wav");
        when(mediaCompressor.loadPreset(any(), any()))
                .thenReturn(new SongMediaCompressor.Preset("", List.of()));
        org.mockito.Mockito.doAnswer(invocation -> {
            Path temp = invocation.getArgument(3);
            Files.writeString(temp, "converted-mp3");
            return null;
        }).when(mediaCompressor).compress(any(), any(), any(), any());
        importCompressionService.setRecyclerForTest(paths -> {
            for (String path : paths) {
                try {
                    Files.deleteIfExists(Path.of(path));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return Map.of();
        });
        when(settingService.relocateArchivedFile(
                any(), any(), any(), any(), any(), any())).thenReturn(true);

        var result = service().applyImport(request(partitionDir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(song.toString(), null)));

        assertEquals(1, result.movedFiles());
        assertTrue(Files.exists(staging().resolve("张三 - 歌（原曲）.mp3")));
        assertTrue(Files.notExists(song));
        verify(settingService).relocateArchivedFile(eq("#9超赞"), eq("张三 - 旧歌（旧原曲）"),
                eq(".wav"), isNull(), eq("张三 - 歌（原曲）"), eq(".mp3"));
    }

    @Test
    public void externalSourceSkipsRelocate() throws IOException {
        // 外部来源（非分区目录）：不触发 relocate
        Path dir = Files.createDirectories(root.resolve("下载"));
        Path song = touch(dir, "甲.mp3");
        service().applyImport(request(dir, "张三", "歌", "原曲", true,
                "staging", null, new ImportFile(song.toString(), null)));
        verify(settingService, never()).relocateArchivedFile(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    public void editFormMultiVariantMergedIntoOnePlan() throws IOException {
        // 一行 ×N 版本（两个 group 在不同分区）：逐项各自定位，moves 合并成一份
        Path p9 = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        Path p5 = Files.createDirectories(root.resolve("成品-歌曲").resolve("#5可用"));
        touch(p9, "张三 - 歌（原曲）.mp4");
        touch(p5, "张三 - 歌（原曲）#2.mp4");
        SongController.EditFormRequest req = new SongController.EditFormRequest(List.of(
                new SongController.EditFormGroup("#9超赞", "张三 - 歌（原曲）",
                        List.of(file("张三 - 歌（原曲）.mp4", null))),
                new SongController.EditFormGroup("#5可用", "张三 - 歌（原曲）#2",
                        List.of(file("张三 - 歌（原曲）#2.mp4", null)))),
                "李四", "新歌", "新原曲", true, null, null, null, null, null);
        var plan = service().planEditForm(req);
        assertNull(plan.plan().blockedReason());
        assertEquals(2, plan.plan().moves().size());
    }

    @Test
    public void renameMergeNeedsConfirmationAndNumbersMediaWithLyrics() throws IOException {
        Path source = Files.createDirectories(root.resolve("成品-歌曲").resolve("#5可用"));
        Path target = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String old = "甲 - 旧歌（原曲）";
        String existing = "乙 - 歌（原曲）";
        Path oldMedia = touch(source, old + ".mp4");
        Path oldLyrics = touch(source, old + ".lrc");
        Path existingMedia = touch(target, existing + ".mp4");
        touch(target, existing + "#1.mp4");
        SongImportService svc = service();
        var request = editForm("#5可用", old, "乙", "歌", "原曲", true,
                null, null, file(old + ".mp4", null), file(old + ".lrc", null));

        var preview = svc.planEditForm(request);
        assertNotNull(preview.merge());
        assertEquals("#9超赞", preview.merge().partition());
        assertEquals(List.of(existing + "#2.mp4", existing + "#2.lrc"),
                preview.plan().moves().stream().map(move -> move.toFileName()).toList());
        assertThrows(IllegalStateException.class, () -> svc.applyEditForm(request));
        assertTrue(Files.exists(oldMedia));
        verify(syncService, never()).syncRenameMerge(any(), any(), any(), any());

        var confirmed = new SongController.EditFormRequest(request.groups(), request.artists(),
                request.title(), request.originalTitle(), true, null, null, null, null,
                preview.merge().confirmation());
        Path newConflict = touch(target, existing + "#2.mp4");
        assertThrows(IllegalStateException.class, () -> svc.applyEditForm(confirmed));
        assertTrue(Files.exists(oldMedia));
        Files.delete(newConflict);

        assertEquals(2, svc.applyEditForm(confirmed).movedFiles());
        assertTrue(Files.notExists(oldMedia));
        assertTrue(Files.notExists(oldLyrics));
        assertTrue(Files.exists(existingMedia));
        assertTrue(Files.exists(target.resolve(existing + "#2.mp4")));
        assertTrue(Files.exists(target.resolve(existing + "#2.lrc")));
        verify(syncService).syncRenameMerge(any(), eq(List.of(new GroupRef("#5可用", old))), isNull(), any());
    }

    @Test
    public void renameMergeRetainsAvailableNumberAndChecksMediaRole() throws IOException {
        Path source = staging();
        Path target = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String old = "甲 - 旧歌（原曲）";
        String existing = "乙 - 歌（原曲）";
        touch(source, old + ".flac");
        touch(source, old + "#1.mp3");
        touch(target, existing + ".mp3");
        var request = new SongController.EditFormRequest(List.of(
                new SongController.EditFormGroup(null, old, List.of(file(old + ".flac", null))),
                new SongController.EditFormGroup(null, old + "#1", List.of(file(old + "#1.mp3", "1")))),
                "乙", "歌", "原曲", true, null, null, null, null, null);

        var preview = service().planEditForm(request);
        assertNotNull(preview.merge());
        assertEquals(List.of(existing + "#2.flac", existing + "#1.mp3"),
                preview.plan().moves().stream().map(move -> move.toFileName()).toList());
    }

    @Test
    public void syncGroupsAddsNewlyMovedLyricToTargetMirrorOnly() throws Exception {
        Path archive = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String main = "张三 - 歌（原曲）#q41";
        touch(archive, main + ".mp4");
        touch(archive, "李四 - 别的歌（别的原曲）#x1.mp4");

        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + root.resolve("targeted-sync.db"));
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/nya_entworks.sqlite.sql"));
        }
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(SongGroupMapper.class);
        configuration.addMapper(SongFileMapper.class);
        configuration.addMapper(SongTagMapper.class);
        configuration.addMapper(SongPlayStatMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession()) {
            var songs = session.getMapper(SongGroupMapper.class);
            var files = session.getMapper(SongFileMapper.class);
            var tags = session.getMapper(SongTagMapper.class);
            var plays = session.getMapper(SongPlayStatMapper.class);
            SongProperties properties = properties();
            var groupService = new SongGroupService(properties);
            var sync = new SongSyncService(groupService, songs, files, tags, plays);

            sync.sync();
            session.commit();
            touch(archive, "张三 - 歌（原曲）.lrc");
            sync.syncGroups(List.of(new GroupRef("#9超赞", main)));
            session.commit();

            SongGroup target = songs.selectList(null).stream()
                    .filter(g -> "张三".equals(g.getAuthor1())).findFirst().orElseThrow();
            assertEquals(List.of(main + ".mp4", "张三 - 歌（原曲）.lrc"),
                    files.selectList(null).stream()
                            .filter(f -> target.getId().equals(f.getSongId()))
                            .map(f -> f.fullName()).sorted().toList());
            assertEquals(1, songs.selectList(null).stream()
                    .filter(g -> "李四".equals(g.getAuthor1())).count(),
                    "只同步目标组，别的组仍保留既有镜像");
        }
    }

    @Test
    public void renameMergeKeepsTargetRowAndCombinesMetadataInSqlite() throws Exception {
        Path archive = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String old = "甲 - 旧歌（原曲）";
        String existing = "乙 - 歌（原曲）";
        touch(archive, old + ".mp4");
        touch(archive, existing + ".mp4");

        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + root.resolve("merge.db"));
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/nya_entworks.sqlite.sql"));
        }
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(SongGroupMapper.class);
        configuration.addMapper(SongFileMapper.class);
        configuration.addMapper(SongTagMapper.class);
        configuration.addMapper(SongPlayStatMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession()) {
            var songs = session.getMapper(SongGroupMapper.class);
            var files = session.getMapper(SongFileMapper.class);
            var tags = session.getMapper(SongTagMapper.class);
            var plays = session.getMapper(SongPlayStatMapper.class);
            SongProperties properties = properties();
            var groupService = new SongGroupService(properties);
            var sync = new SongSyncService(groupService, songs, files, tags, plays);
            sync.sync();
            SongGroup target = songs.selectList(null).stream().filter(g -> "乙".equals(g.getAuthor1()))
                    .findFirst().orElseThrow();
            SongGroup source = songs.selectList(null).stream().filter(g -> "甲".equals(g.getAuthor1()))
                    .findFirst().orElseThrow();
            target.setDefaultRate(new BigDecimal("1.2"));
            songs.updateById(target);
            var songTags = new SongTagService(tags);
            songTags.replaceTags(target.getMergeKey(), List.of("共有", "目标标签"));
            songTags.replaceTags(source.getMergeKey(), List.of("共有", "来源标签"));
            var playStats = new SongPlayStatService(plays);
            playStats.record(target.getMergeKey());
            playStats.record(source.getMergeKey());
            session.commit();

            var svc = new SongImportService(groupService, settingService, songTags, properties, sync,
                    compressionService());
            var request = editForm("#9超赞", old, "乙", "歌", "原曲", true,
                    null, null, file(old + ".mp4", null));
            var preview = svc.planEditForm(request);
            var confirmed = new SongController.EditFormRequest(request.groups(), request.artists(),
                    request.title(), request.originalTitle(), true, null, null, null, null,
                    preview.merge().confirmation());
            svc.applyEditForm(confirmed);
            session.commit();

            assertNull(songs.selectById(source.getId()));
            assertEquals(0, songs.selectById(target.getId()).getDefaultRate().compareTo(new BigDecimal("1.2")));
            assertEquals(9, songs.selectById(target.getId()).getScore());
            assertEquals(List.of(existing + "#1.mp4", existing + ".mp4"), files.selectList(null).stream()
                    .peek(f -> assertEquals(target.getId(), f.getSongId())).map(f -> f.fullName()).sorted().toList());
            assertEquals(List.of("共有", "来源标签", "目标标签"), tags.selectList(null).stream()
                    .peek(tag -> assertEquals(target.getMergeKey(), tag.getMergeKey()))
                    .map(SongTag::getTagName).sorted().toList());
            assertEquals(2, playStats.countsBatch(List.of(target.getMergeKey())).get(target.getMergeKey()));
            assertTrue(playStats.countsBatch(List.of(source.getMergeKey())).isEmpty());
        }
    }

    @Test
    public void artistRenameMergesArchivedSongIntoExistingAuthorAndRetainsMetadata() throws Exception {
        Path archive = Files.createDirectories(root.resolve("成品-歌曲").resolve("#9超赞"));
        String sourceMain = "甲 - 歌（原曲）#2";
        String targetMain = "乙 - 歌（原曲）";
        touch(archive, sourceMain + ".mp3");
        touch(archive, targetMain + ".mp3");

        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + root.resolve("artist-merge.db"));
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/nya_entworks.sqlite.sql"));
        }
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(SongGroupMapper.class);
        configuration.addMapper(SongFileMapper.class);
        configuration.addMapper(SongTagMapper.class);
        configuration.addMapper(SongPlayStatMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession()) {
            var songs = session.getMapper(SongGroupMapper.class);
            var files = session.getMapper(SongFileMapper.class);
            var tags = session.getMapper(SongTagMapper.class);
            var plays = session.getMapper(SongPlayStatMapper.class);
            SongProperties properties = properties();
            var groupService = new SongGroupService(properties);
            var sync = new SongSyncService(groupService, songs, files, tags, plays);
            sync.sync();

            SongGroup target = songs.selectList(null).stream()
                    .filter(group -> "乙".equals(group.getAuthor1())).findFirst().orElseThrow();
            SongGroup source = songs.selectList(null).stream()
                    .filter(group -> "甲".equals(group.getAuthor1())).findFirst().orElseThrow();
            target.setDefaultRate(new BigDecimal("1.2"));
            source.setDefaultRate(new BigDecimal("1.3"));
            songs.updateById(target);
            songs.updateById(source);
            new SongTagService(tags).replaceTags(target.getMergeKey(), List.of("目标标签"));
            new SongTagService(tags).replaceTags(source.getMergeKey(), List.of("来源标签"));
            SongPlayStatService playStats = new SongPlayStatService(plays);
            playStats.record(target.getMergeKey());
            playStats.record(source.getMergeKey());
            session.commit();

            String sourceKey = SongNameParser.mergeKey(SongNameParser.parse(sourceMain), sourceMain);
            String targetKey = SongNameParser.mergeKey(SongNameParser.parse(targetMain), targetMain);
            String renamedMain = "乙 - 歌（原曲）#2";
            Files.move(archive.resolve(sourceMain + ".mp3"), archive.resolve(renamedMain + ".mp3"));
            sync.syncArtistRename(List.of(new SongArtistRenameService.ArchivedRename(
                    "#9超赞", sourceKey, targetKey, sourceMain, renamedMain)), Map.of(sourceKey, targetKey));
            session.commit();

            assertNull(songs.selectById(source.getId()));
            assertEquals(0, songs.selectById(target.getId()).getDefaultRate()
                    .compareTo(new BigDecimal("1.2")));
            assertEquals(List.of(renamedMain + ".mp3", targetMain + ".mp3"), files.selectList(null).stream()
                    .map(file -> file.fullName()).sorted().toList());
            assertEquals(List.of("来源标签", "目标标签"), tags.selectList(null).stream()
                    .map(SongTag::getTagName).sorted().toList());
            assertEquals(2, playStats.countsBatch(List.of(targetKey)).get(targetKey));
        }
    }
}
