package io.github.Nyameph.nyaentworks.song.service;

import io.github.Nyameph.nyaentworks.song.config.SongProperties;
import io.github.Nyameph.nyaentworks.song.mapper.SongOriginalSettingMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** 原曲名 / 歌手改动后，原曲目录跟着改身份名。 */
class SongTemplateServiceRenameTest {

    @Test
    void renameTemplateFoldersForIdentity_renamesTemplateDir(@TempDir Path root) throws IOException {
        Path templateRoot = Files.createDirectories(root.resolve("模板"));
        Files.createDirectories(root.resolve("仅原曲"));
        Path oldDir = Files.createDirectories(templateRoot.resolve("旧曲_旧唱"));
        Files.writeString(oldDir.resolve("旧曲.mp3"), "x");

        service(templateRoot, root.resolve("仅原曲"))
                .renameTemplateFoldersForIdentity("旧曲", "旧唱", "新曲", "新唱");

        assertFalse(Files.exists(oldDir));
        assertTrue(Files.isDirectory(templateRoot.resolve("新曲_新唱")));
    }

    @Test
    void renameTemplateFoldersForIdentity_renamesBareDirInOnlyRoot(@TempDir Path root)
            throws IOException {
        Path templateRoot = Files.createDirectories(root.resolve("模板"));
        Path onlyRoot = Files.createDirectories(root.resolve("仅原曲"));
        Path oldDir = Files.createDirectories(onlyRoot.resolve("旧曲"));
        Files.writeString(oldDir.resolve("旧曲.mp3"), "x");

        service(templateRoot, onlyRoot)
                .renameTemplateFoldersForIdentity("旧曲", null, "新曲", "新唱");

        assertFalse(Files.exists(oldDir));
        assertTrue(Files.isDirectory(onlyRoot.resolve("新曲_新唱")));
    }

    private SongTemplateService service(Path templateRoot, Path onlyRoot) {
        SongProperties props = new SongProperties();
        props.setTemplateDir(templateRoot.toString());
        props.setOnlyOriginalDir(onlyRoot.toString());
        return new SongTemplateService(props, mock(SongOriginalSettingMapper.class));
    }
}
