package io.github.Nyameph.nyaentworks.common.tool;

import org.apache.commons.lang3.StringUtils;

import java.text.Normalizer;

/**
 * 跨模块共用的文本归一工具，纯静态、不依赖 Spring。
 * <p>比较键必须走同一套归一逻辑，否则会出现「值明明在库里、却匹配不上」。
 */
public final class TextUtil {

    private TextUtil() {
    }

    /** 按 Unicode NFC 归一；null 原样返回。 */
    public static String nfc(String s) {
        return s == null || Normalizer.isNormalized(s, Normalizer.Form.NFC)
                ? s
                : Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    /** 名字比较键：NFC + trim + 大写；入参为空白时返回 null。 */
    public static String normalizeNameKey(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        return nfc(raw).trim().toUpperCase();
    }

    /** 转义 SQL LIKE 模式里的特殊字符（先反斜杠，后 % 与 _）。 */
    public static String escapeLike(String raw) {
        return raw == null ? null : raw
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
