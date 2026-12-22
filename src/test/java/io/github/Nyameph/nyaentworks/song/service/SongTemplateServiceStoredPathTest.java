package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.mapper.SongOriginalSettingMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** {@link SongTemplateService#storedSvpPath(Path)} 的落库口径：不把盘符写进填词数据。 */
class SongTemplateServiceStoredPathTest {

    private final SongOriginalSettingMapper mapper =
            mock(SongOriginalSettingMapper.class);

    @Test
    void absoluteSvpUnderTemplateRootIsStoredRelative(@TempDir Path root) throws IOException {
        Path templateRoot = Files.createDirectories(root.resolve("模板"));
        Path svp = Files.createDirectories(templateRoot.resolve("沙漠骆驼_展展与罗罗"))
                .resolve("[工程] 沙漠骆驼.svp");

        SongTemplateService service = service(templateRoot, root.resolve("仅原曲"));

        assertEquals("沙漠骆驼_展展与罗罗/[工程] 沙漠骆驼.svp",
                service.storedSvpPath(svp));
    }

    @Test
    void absoluteSvpUnderOnlyOriginalRootIsStoredRelative(@TempDir Path root) throws IOException {
        Path onlyRoot = Files.createDirectories(root.resolve("仅原曲"));
        Path svp = Files.createDirectories(onlyRoot.resolve("某原曲"))
                .resolve("某工程.svp");

        SongTemplateService service = service(root.resolve("模板"), onlyRoot);

        assertEquals("某原曲/某工程.svp", service.storedSvpPath(svp));
    }

    @Test
    void oldAbsoluteDatabaseValueIsNormalisedOnRead(@TempDir Path root) throws IOException {
        Path templateRoot = Files.createDirectories(root.resolve("模板"));
        Path svp = Files.createDirectories(templateRoot.resolve("某原曲"))
                .resolve("某工程.svp");

        SongTemplateService service = service(templateRoot, root.resolve("仅原曲"));

        assertEquals("某原曲/某工程.svp", service.normalizeStoredSvpPath(svp.toString()));
        assertEquals("某原曲/某工程.svp", service.normalizeStoredSvpPath("某原曲\\某工程.svp"));
        assertNull(service.normalizeStoredSvpPath(null));
    }

    private SongTemplateService service(Path templateRoot, Path onlyRoot) {
        SongProperties props = new SongProperties();
        props.setTemplateDir(templateRoot.toString());
        props.setOnlyOriginalDir(onlyRoot.toString());
        return new SongTemplateService(props, mapper);
    }
}
