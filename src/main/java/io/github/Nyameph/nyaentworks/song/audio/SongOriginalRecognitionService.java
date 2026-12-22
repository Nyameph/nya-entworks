package io.github.Nyameph.nyaentworks.song.audio;

import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import io.github.Nyameph.nyaentworks.song.entity.SongOriginalSetting;
import io.github.Nyameph.nyaentworks.song.service.SongGroupService;
import io.github.Nyameph.nyaentworks.song.service.SongGroupService.SongGroup;
import io.github.Nyameph.nyaentworks.song.service.SongSettingService;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 自动识别未归档填词歌曲的原曲。
 *
 * <p>只处理文件名没有显式原曲括号的 variant；显式括号视为用户已经确认。
 * 识别结果从不直接改名或写库，页面只拿候选去预填现有归档表单，用户点击保存后
 * 才会变成显式原曲归属。
 */
@Service
@RequiredArgsConstructor
public class SongOriginalRecognitionService {

    private final SongGroupService groupService;
    private final SongSettingService settingService;
    private final SongOriginalFingerprintService fingerprintService;

    public record Candidate(long originalId, String originalTitle, String originalArtist,
                            double coverage, int votes, double offsetSeconds,
                            String confidence, String sourceType, String sourceFile) {
    }

    public record Item(String mainName, String title, String assumedOriginalTitle,
                       List<Candidate> candidates) {
    }

    public record Result(int indexedOriginals, int queryMedia, int matched,
                         int skippedConfirmed, List<Item> items, List<String> warnings) {
    }

    public Result recognize(String mainName,
                            SongOriginalFingerprintService.Progress indexProgress) {
        if (StringUtils.isBlank(mainName)) {
            throw new IllegalArgumentException("要识曲的歌曲组 mainName 不能为空");
        }
        SongOriginalFingerprintService.BuildResult build =
                fingerprintService.ensureIndex(indexProgress);
        List<SongOriginalSetting> originals = settingService.allOriginals();
        Map<Long, SongOriginalSetting> originalById = new HashMap<>();
        for (SongOriginalSetting original : originals) {
            originalById.put(original.getId(), original);
        }

        List<Item> items = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int skippedConfirmed = 0;
        int queryMedia = 0;
        int matched = 0;

        List<SongGroup> staging = groupService.listStaging();
        for (SongGroup group : staging) {
            if (!mainName.equals(group.mainName())) {
                continue;
            }
            if (group.name() == null || !group.name().parsed()) {
                throw new IllegalStateException("这一组文件名解析失败，先修正作者与曲名再识曲");
            }
            if (group.name().originalExplicit()) {
                skippedConfirmed++;
                continue;
            }
            Path playFile = group.dir().resolve(group.playFile());
            queryMedia++;
            if (indexProgress != null) {
                indexProgress.report(build.usableOriginals(), build.usableOriginals() + 1,
                        "分析当前歌曲音频…");
            }
            try {
                List<AudioFingerprintMatcher.Match> matches =
                        fingerprintService.match(playFile, 3);
                List<Candidate> candidates = new ArrayList<>();
                for (AudioFingerprintMatcher.Match match : matches) {
                    SongOriginalSetting original = originalById.get(match.key());
                    SongOriginalFingerprintService.Entry evidence =
                            fingerprintService.entry(match.key());
                    if (original == null || evidence == null) {
                        continue;
                    }
                    candidates.add(new Candidate(
                            match.key(), original.getRawName(), original.getArtist(),
                            round(match.coverage()), match.votes(),
                            round(match.offsetFrames()
                                    * AudioFingerprint.frameSeconds(AudioSignalReader.SAMPLE_RATE)),
                            match.confidence(), evidence.sourceType(), evidence.sourceFile()));
                }
                if (!candidates.isEmpty()
                        && !"LOW".equals(candidates.get(0).confidence())) {
                    matched++;
                }
                items.add(new Item(group.mainName(), group.name().title(),
                        group.name().originalTitle(), List.copyOf(candidates)));
            } catch (Exception e) {
                warnings.add(group.mainName() + "：" + e.getMessage());
            }
        }
        if (items.isEmpty() && skippedConfirmed == 0) {
            throw new IllegalStateException(
                    "未归档目录里找不到这一组，可能已经改名、移走或刷新后分页已变化");
        }
        warnings.addAll(build.sourceErrors() == 0 ? List.of()
                : List.of("有 " + build.sourceErrors() + " 首本地原曲无法建立指纹；其余原曲仍可参与匹配"));
        return new Result(build.usableOriginals(), queryMedia, matched,
                skippedConfirmed, List.copyOf(items), List.copyOf(warnings));
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
