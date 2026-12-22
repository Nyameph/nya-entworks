package io.github.Nyameph.nyaentworks.song.task;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import io.github.Nyameph.nyaentworks.common.config.ConditionalOnSong;
import io.github.Nyameph.nyaentworks.song.audio.SongOriginalRecognitionService;
import io.github.Nyameph.nyaentworks.song.controller.SongController;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskContext;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskHandler;

/**
 * 未归档歌曲的原曲识别。首次运行会解码并缓存本地原曲指纹，后续只重算变化的文件。
 */
@ConditionalOnSong
@Component
@RequiredArgsConstructor
public class SongOriginalRecognitionHandler implements AsyncTaskHandler {

    public static final String TYPE = "song.original-recognition";

    private final SongOriginalRecognitionService recognitionService;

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
        return "自动识别填词歌曲原曲";
    }

    @Override
    public Class<?> paramType() {
        return SongController.OriginalRecognitionRequest.class;
    }

    @Override
    public Object run(Object params, AsyncTaskContext context) {
        SongController.OriginalRecognitionRequest request =
                (SongController.OriginalRecognitionRequest) params;
        context.message("准备本地原曲音频指纹…");
        SongOriginalRecognitionService.Result result = recognitionService.recognize(
                request.mainName(),
                (done, total, message) -> context.progress(done, total, message));
        result.warnings().forEach(context::log);
        return result;
    }

    @Override
    public String summarizeResult(Object result) {
        SongOriginalRecognitionService.Result r =
                (SongOriginalRecognitionService.Result) result;
        return "识曲完成，较可信候选 " + r.matched() + " 个";
    }
}
