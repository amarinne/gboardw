package com.ez.gboardw.engine;

import java.text.Normalizer;

/** The upstream engine has process-global state. Each field claims exclusive ownership. */
public final class NativeEngine {
    static { System.loadLibrary("vikey"); }
    private static long generation;
    private NativeEngine() {}

    public static synchronized long claim() {
        resetNative();
        return ++generation;
    }

    public static synchronized void reset(long owner) {
        requireOwner(owner);
        resetNative();
    }

    public static synchronized boolean owns(long owner) { return owner == generation; }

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
        String nfc = Normalizer.isNormalized(word, Normalizer.Form.NFC)
            ? word : Normalizer.normalize(word, Normalizer.Form.NFC);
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

    public static synchronized String[] suggest(String currentWord, int maxResults) {
        if (currentWord == null || currentWord.isEmpty() || maxResults <= 0) return new String[0];
        String nfc = Normalizer.isNormalized(currentWord, Normalizer.Form.NFC)
            ? currentWord : Normalizer.normalize(currentWord, Normalizer.Form.NFC);
        if (nfc.length() >= 32) return new String[0];
        String joined = suggestNative(nfc, maxResults);
        if (joined == null || joined.isEmpty()) return new String[0];
        return joined.split("\n");
    }

    private static void requireOwner(long owner) {
        if (owner != generation) throw new IllegalStateException("Retired engine session");
    }

    public record Edit(int deleteCount, String text) {}
    private static native void resetNative();
    private static native boolean importWordNative(String nfcWord);
    private static native String pressNative(char key);
    private static native String suggestNative(String currentWord, int maxResults);
}
