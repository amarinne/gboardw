package com.ez.gboardw.engine;

/** Keeps native history separate from the current word's editor composition. */
public final class WordComposer {
    public enum Result { APPLIED, REJECTED, FAILED }
    public interface Host {
        Result apply(String committed, String preedit, String nextCommitted, String nextPreedit);
        /** Forget anchors without writing into an editor that may have moved. */
        void forget();
    }
    private static final int MAX_TEXT = 512, MAX_KEYS = 1024;
    private final Host host;
    private final long owner;
    private String committed = "", pending = "";
    private int keyCount;
    private boolean retired, bypassToken;

    public WordComposer(Host host) { this.host = host; owner = NativeEngine.claim(); }
    public boolean hasPending() { return isCurrent() && !pending.isEmpty(); }
    public boolean hasHistory() { return isCurrent() && !(committed + pending).isEmpty(); }
    public boolean wantsKey(char key) {
        return isCurrent() && (hasHistory() || bypassToken || letter(key));
    }
    public void abandon() { if (isCurrent()) clear(); retired = true; }

    /** False hands the unchanged event to Gboard. A partial write consumes it and retires. */
    public boolean type(char key) {
        if (!isCurrent()) return false;
        if (!(key >= ' ' && key <= '~') && key != '\b') { finishWord(); return false; }
        if (bypassToken) {
            if (!token(key) && key != '\b') clear();
            return false;
        }
        String owned = committed + pending;
        if (owned.isEmpty() && !letter(key)) return false;
        if (owned.length() >= MAX_TEXT || keyCount >= MAX_KEYS) {
            boolean inWord = !pending.isEmpty();
            finishWord();
            bypassToken = inWord && (token(key) || key == '\b');
            // A full history at a word boundary can start a fresh word immediately.
            return !inWord && letter(key) && type(key);
        }
        NativeEngine.Edit edit = NativeEngine.press(owner, key);
        if (edit.deleteCount() > owned.length()) { finishWithoutRepair(); return false; }
        String next = owned.substring(0, owned.length() - edit.deleteCount()) + edit.text();
        int split = next.length();
        if (token(key) || key == '\b') {
            while (split > 0 && wordCharacter(next.charAt(split - 1))) split--;
        }
        Result result = host.apply(committed, pending, next.substring(0, split), next.substring(split));
        if (result != Result.APPLIED) { clear(); retired = result == Result.FAILED; return result == Result.FAILED; }
        committed = next.substring(0, split); pending = next.substring(split); keyCount++;
        if (next.isEmpty()) clear();
        return true;
    }

    /** Finalize spelling without inserting the host's Enter/Tab separator. */
    public void finishWord() {
        if (!isCurrent()) return;
        String owned = committed + pending;
        if (!owned.isEmpty()) {
            String next = owned;
            NativeEngine.Edit edit = NativeEngine.press(owner, '\n');
            if (edit.deleteCount() <= owned.length() && edit.text().endsWith("\n")) {
                next = owned.substring(0, owned.length() - edit.deleteCount())
                    + edit.text().substring(0, edit.text().length() - 1);
            }
            host.apply(committed, pending, next, "");
        }
        clear();
    }
    private void finishWithoutRepair() {
        if (!pending.isEmpty()) host.apply(committed, pending, committed + pending, "");
        clear();
    }
    public void externalContextChanged() { if (isCurrent()) clear(); }
    public void close() { finishWord(); retired = true; }
    private void clear() {
        committed = pending = ""; keyCount = 0; bypassToken = false;
        host.forget(); NativeEngine.reset(owner);
    }
    private static boolean letter(char key) { return key >= 'a' && key <= 'z' || key >= 'A' && key <= 'Z'; }
    private static boolean token(char key) { return letter(key) || key >= '0' && key <= '9' || key == '_'; }
    private static boolean wordCharacter(char key) { return Character.isLetterOrDigit(key) || key == '_'; }
    private boolean isCurrent() {
        if (!NativeEngine.owns(owner)) { retired = true; committed = pending = ""; host.forget(); }
        return !retired;
    }
}
