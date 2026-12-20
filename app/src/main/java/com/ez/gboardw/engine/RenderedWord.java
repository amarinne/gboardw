package com.ez.gboardw.engine;

import java.text.Normalizer;

public final class RenderedWord {
    private RenderedWord() {}

    /** True for all 134 precomposed Vietnamese characters (Latin-1, Latin Ext-A/B, and U+1EA0..U+1EF9). */
    public static boolean isVietnamesePrecomposed(char c) {
        if (c >= 0x1EA0 && c <= 0x1EF9) return true;
        if (c <= 0x00FF) {
            return c == 0x00C0 || c == 0x00C1 || c == 0x00C2 || c == 0x00C3
                || c == 0x00C8 || c == 0x00C9 || c == 0x00CA
                || c == 0x00CC || c == 0x00CD
                || c == 0x00D2 || c == 0x00D3 || c == 0x00D4 || c == 0x00D5
                || c == 0x00D9 || c == 0x00DA || c == 0x00DD
                || c == 0x00E0 || c == 0x00E1 || c == 0x00E2 || c == 0x00E3
                || c == 0x00E8 || c == 0x00E9 || c == 0x00EA
                || c == 0x00EC || c == 0x00ED
                || c == 0x00F2 || c == 0x00F3 || c == 0x00F4 || c == 0x00F5
                || c == 0x00F9 || c == 0x00FA || c == 0x00FD;
        }
        return c == 0x0102 || c == 0x0103 || c == 0x0110 || c == 0x0111
            || c == 0x0128 || c == 0x0129 || c == 0x0168 || c == 0x0169
            || c == 0x01A0 || c == 0x01A1 || c == 0x01AF || c == 0x01B0;
    }

    static boolean supported(String word) {
        boolean needsNfd = false;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < 0x0080) {
                if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_')) {
                    return false;
                }
            } else if (!isVietnamesePrecomposed(c)) {
                needsNfd = true;
                break;
            }
        }
        if (!needsNfd) return true;
        String nfd = Normalizer.isNormalized(word, Normalizer.Form.NFD)
            ? word : Normalizer.normalize(word, Normalizer.Form.NFD);
        for (int i = 0; i < nfd.length(); i++) {
            char c = nfd.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                || c == '_' || c == 'đ' || c == 'Đ' || c == 0x0302 || c == 0x0306 || c == 0x031b
                || c == 0x0300 || c == 0x0301 || c == 0x0309 || c == 0x0303 || c == 0x0323)) {
                return false;
            }
        }
        return true;
    }

    public static boolean isRegionalIndicator(int cp) {
        return cp >= 0x1F1E6 && cp <= 0x1F1FF;
    }

    public static boolean isVariationSelector(int cp) {
        return cp == 0xFE0E || cp == 0xFE0F || (cp >= 0xE0100 && cp <= 0xE01EF);
    }

    public static boolean isGraphemeExtender(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK
            || type == Character.COMBINING_SPACING_MARK
            || type == Character.ENCLOSING_MARK
            || isVariationSelector(cp)
            || (cp >= 0x1F3FB && cp <= 0x1F3FF) // Emoji skin-tone modifiers
            || (cp >= 0xE0020 && cp <= 0xE007F); // Emoji tag characters
    }

    /** Returns the UTF-16 start index of the grapheme cluster immediately preceding {@code end}. */
    public static int previousGraphemeStart(String text, int end) {
        if (end <= 0) return 0;
        int pos = end;
        int cp = text.codePointBefore(pos);
        pos -= Character.charCount(cp);

        if (isRegionalIndicator(cp)) {
            int riCount = 1;
            int scan = pos;
            while (scan > 0) {
                int prev = text.codePointBefore(scan);
                if (!isRegionalIndicator(prev)) break;
                riCount++;
                scan -= Character.charCount(prev);
            }
            if ((riCount & 1) == 0 && pos > 0) {
                int prev = text.codePointBefore(pos);
                pos -= Character.charCount(prev);
            }
            return pos;
        }

        while (pos > 0) {
            if (isGraphemeExtender(cp) || cp == 0x200D) {
                cp = text.codePointBefore(pos);
                pos -= Character.charCount(cp);
                continue;
            }
            if (text.codePointBefore(pos) == 0x200D) {
                pos -= 1; // step over ZWJ
                if (pos > 0) {
                    cp = text.codePointBefore(pos);
                    pos -= Character.charCount(cp);
                    continue;
                }
            }
            break;
        }
        return pos;
    }

    /** Deletes one visible grapheme (combining-mark, surrogate-pair, ZWJ, flag, and VS safe). */
    static String withoutLast(String word) {
        if (word.isEmpty()) return word;
        return word.substring(0, previousGraphemeStart(word, word.length()));
    }
}
