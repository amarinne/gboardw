package com.ez.gboardw.engine;

import java.text.Normalizer;

final class RenderedWord {
    private RenderedWord() {}

    static boolean supported(String word) {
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

    /** Deletes one visible grapheme (surrogate-pair and combining-mark safe). */
    static String withoutLast(String word) {
        int end = word.length();
        int c;
        do { c = word.codePointBefore(end); end -= Character.charCount(c); }
        while (end > 0 && (Character.getType(c) == Character.NON_SPACING_MARK
            || Character.getType(c) == Character.COMBINING_SPACING_MARK));
        return word.substring(0, end);
    }
}
