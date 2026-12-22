package io.github.Nyameph.nyaentworks.song.task;

import io.github.Nyameph.nyaentworks.common.config.ConditionalOnSong;
import io.github.Nyameph.nyaentworks.common.fileop.FileOpRecorder;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpModule;
import io.github.Nyameph.nyaentworks.common.fileop.consts.FileOpSource;
import io.github.Nyameph.nyaentworks.song.service.SongArchiveService.GroupApplyResult;
import io.github.Nyameph.nyaentworks.song.service.SongArtistRenameService;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskContext;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@ConditionalOnSong
@Component
@RequiredArgsConstructor
public class SongArtistRenameHandler implements AsyncTaskHandler {
    public static final String TYPE = "song.artist-rename";

    private final SongArtistRenameService renameService;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public String module() {
        return SongTaskModule.SONG;
    }

    @Override
    public String taskName() {
        return "修改歌曲作者名";
    }

    @Override
    public Class<?> paramType() {
        return SongArtistRenameService.Request.class;
    }

    @Override
    public Object run(Object params, AsyncTaskContext context) {
        context.message("正在修改作者名并同步歌曲记录…");
        return FileOpRecorder.batch(FileOpModule.SONG, FileOpSource.TASK, context.taskId(),
                () -> renameService.apply((SongArtistRenameService.Request) params));
    }

    @Override
    public String summarizeResult(Object result) {
        GroupApplyResult applied = (GroupApplyResult) result;
        return "已修改作者名，改名 " + applied.movedFiles() + " 个文件";
    }
}
