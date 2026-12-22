package io.github.Nyameph.nyaentworks.common.settings;

import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 配置页顶部的提示条：<b>「按配置页上这份配置启动，因为缺了什么，所以哪些功能是关着的」</b>。
 *
 * <p>与 {@code SettingsService.plan()} 的 {@code warnings} 不是一回事，别混：
 * 那些是拿<b>提交值</b>算的「这一改会怎样」，只在预演/保存时出现；
 * 这里是页面一打开就有的「这台机器上什么用不了」。
 *
 * <p><b>判据是「重启后会生效的值」（不是进程里那个快照）</b> —— 2026-09-25 作者报
 * 「删除本地 eh 库之后没有任何提示」时改的：原先判的是进程里那一份（这些 Bean 在<b>构造时</b>
 * 就把路径快照走了），所以删完保存、页面重画，提示照样不出现，只有重启后端才轮到它变 ——
 * 而「删了就等于没配」正是用户此刻要看到的结论。现在这一条与输入框画的是同一个值
 * （{@code SettingsService#restartValue} 那个三层阶梯：覆盖层 > 密钥文件 > 出厂值），
 * <b>保存完立刻就有说法，不用重启</b>。
 *
 * <p>代价是「重启前不算数」，所以每个判断为「缺」的提示都会带上
 * {@link #staleClause} 那句：这项刚改过时，把「此刻其实还在按旧的走」说清楚 ——
 * 否则提示读起来像是已经生效了。
 *
 * <p><b>整张卡片一律按那一份算</b>：包括「漫画模块在不在」（{@code manga.enabled}）
 * 与「要不要提示 AI」（三个功能各自的开关）这些前置闸门，也不再读进程里的值。
 * 于是「这一页上写的」与「这张卡片说的」永远是同一件事。
 * 唯一的例外正是 {@code staleClause} 里那句「此刻实际上是什么样」—— 那里必须读进程里的值
 * （两个 {@code available()} / {@code localReady()}），因为那句话讲的就是进程此刻的状态。
 *
 * <p>为什么要这一层：缺了外部依赖时，这些功能都是<b>静默降级</b>的 ——
 * 没配 NConvert 归档照走、只是不压缩；没配 AI 端点各功能各自不生效。
 * 没有提示的话，用户看到的现象是「这次归档怎么没省空间」「AI 按钮怎么没了」，
 * 而这两件事在页面上长得和「功能坏了」一模一样。
 *
 * <p>判定一律复用各功能自己的口径，不在这里重新判一遍 ——
 * 提示与实际行为必须是同一句话，否则就会出现「提示说没事、实际不工作」。
 * 路径类的两条因此用的是 {@link MangaEhLocalDb#availableAt} /
 * {@link MangaCompressService#availableAt} 这两个<b>参数化</b>的判据
 * （{@code available()} 只是拿进程里那一份来问它），而不是在这里自己写一遍
 * 「非空而且文件在」。
 */
@Component
@RequiredArgsConstructor
public class SettingsNotices {

    /** 提示级别。前端照着上色：{@code WARN} 是黄条，{@code INFO} 是灰条 */
    public static final String WARN = "WARN";
    public static final String INFO = "INFO";

    /** 这些键的判据都要拿「重启后会生效的那份值」来问，所以值从外面传进来（见类注释） */
    private static final String KEY_SONG_ENABLED = SettingsCatalog.PREFIX + "song.enabled";

    /**
     * 这四个 bean 都是进程里那份<b>启动时绑好的</b>配置，本类只拿它们问一件事：
     * 「这一项还没重启的话，此刻实际上是什么样」（{@link #staleClause} 那句里的
     * {@code available()} / {@code localReady()} / 两个路径值）。
     * 判断「缺不缺」一律用外面递进来的那份（见类注释），不吃它们的值。
     */

    /**
     * 一条提示。
     *
     * @param title 一句话说清「缺了什么、后果是什么」，与下面的正文不重复
     * @param text  正文：缺什么、去哪儿补、补之前功能是什么样
     */
    public record Notice(String level, String title, String text) {
    }

    /**
     * 当前的提示条。
     *
     * @param effective 全键 → <b>重启后会生效的值</b>（{@code SettingsService#view()} 算好的那一份）。
     *                  缺的键按空串处理（模块不在构建里时它就不在这张表里，而那几条提示本来就早退）
     * @param stale     其中<b>还没生效</b>的键（＝「重启后生效值 ≠ 现在生效的值」）：
     *                  带上它们，提示才能说清「这条是重启后才算数的」
     */
    public List<Notice> notices(Map<String, String> effective, Set<String> stale) {
        List<Notice> list = new ArrayList<>();
        return list;
    }


    /**
     * 「这一项刚改过、还没重启」的追加句。<b>只在提示判成「缺」而相关项又还没生效时</b>才有 —
     * 否则这一条提示读起来像是已经生效了，而实际上此刻还在按旧的那份走。
     *
     * @param nowText 此刻实际上是什么样（拿各功能自己的 {@code available()} /
     *                {@code localReady()} 现问一句，与上面那份「重启后会生效的值」相对）——
     *                这里是全类唯一读进程里那些值的地方，因为它问的正是「进程现在怎样」
     * @param keys    这一条提示与哪几项有关（AI 那条缺的可能只是 base-url 也可能只是 model，
     *                任一项没生效这句都成立）
     */
    private static String staleClause(Set<String> stale, String nowText, String... keys) {
        boolean anyStale = false;
        for (String key : keys) {
            anyStale |= stale.contains(key);
        }
        if (!anyStale) {
            return "";
        }
        return "  ⚠️ 这一项刚改过、还没重启：现在" + nowText
                + "，后端重启之后才真的按上面这条走。";
    }


    /** 布尔项在这张表里是字符串。缺键（模块不在本次构建里）按关着算 */
    private static boolean isOn(Map<String, String> effective, String key) {
        return StringUtils.equalsIgnoreCase(StringUtils.trimToEmpty(effective.get(key)), "true");
    }
}
