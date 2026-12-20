package com.ez.gboardw.engine;

import java.text.Normalizer;

/** The upstream engine has process-global state. Each field claims exclusive ownership. */
public final class NativeEngine {
    static { System.loadLibrary("vikey"); }
    private static volatile long generation;
    private NativeEngine() {}

    public static synchronized long claim() {
        resetNative();
        return ++generation;
    }

    public static synchronized void reset(long owner) {
        requireOwner(owner);
        resetNative();
    }

    public static boolean owns(long owner) { return owner == generation; }

    /**
     * Import the visible editor word directly as native graphemes (exact case,
     * vowel shapes, đ, and tone), discarding any prior raw keystroke history so
     * re-entered or backspaced words never resurrect deleted letters or
     * auto-restore synthetic keys.
     */
    public static synchronized boolean importWord(long owner, String word) {
        requireOwner(owner);
        if (word == null || word.isEmpty()) {
            resetNative();
            return false;
        }
        String nfc = toNfc(word);
        if (nfc.length() >= 32) {
            resetNative();
            return false;
        }
        if (importWordNative(nfc)) return true;
        resetNative();
        return false;
    }

    public static synchronized Edit press(long owner, char key) {
        requireOwner(owner);
        String packed = pressNative(key);
        if (packed == null || packed.isEmpty()) {
            throw new IllegalStateException("Unsupported native edit");
        }
        return new Edit(packed.charAt(0), packed.substring(1));
    }

    public static String[] suggest(String currentWord, int maxResults) {
        if (currentWord == null || currentWord.isEmpty() || maxResults <= 0) return new String[0];
        String nfc = toNfc(currentWord);
        if (nfc.length() >= 32) return new String[0];
        String joined = suggestNative(nfc, maxResults);
        if (joined == null || joined.isEmpty()) return new String[0];
        return joined.split("\n");
    }

    /** Zero-lock lookup of top build-time Vietnamese bigrams for {@code prevWord}. */
    public static String[] nextWords(String prevWord, int maxResults) {
        if (prevWord == null || prevWord.isEmpty() || maxResults <= 0) return new String[0];
        String nfc = toNfc(prevWord);
        if (nfc.length() >= 32) return new String[0];
        String joined = nextWordsNative(nfc, maxResults);
        if (joined == null || joined.isEmpty()) return new String[0];
        return joined.split("\n");
    }

    static String toNfc(String value) {
        int len = value.length();
        boolean needsCheck = false;
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x0080 || RenderedWord.isVietnamesePrecomposed(c)) continue;
            if ((c >= 0x0300 && c <= 0x036F) || (c >= 0x1AB0 && c <= 0x1AFF)
                    || (c >= 0x1DC0 && c <= 0x1DFF) || (c >= 0x20D0 && c <= 0x20FF)
                    || (c >= 0xFE20 && c <= 0xFE2F) || Character.isSurrogate(c)) {
                needsCheck = true;
                break;
            }
        }
        if (!needsCheck) return value;
        return Normalizer.isNormalized(value, Normalizer.Form.NFC)
            ? value : Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    private static void requireOwner(long owner) {
        if (owner != generation) throw new IllegalStateException("Retired engine session");
    }

    public record Edit(int deleteCount, String text) {}
    private static native void resetNative();
    private static native boolean importWordNative(String nfcWord);
    private static native String pressNative(char key);
    private static native String suggestNative(String currentWord, int maxResults);
    private static native String nextWordsNative(String prevWord, int maxResults);
}
