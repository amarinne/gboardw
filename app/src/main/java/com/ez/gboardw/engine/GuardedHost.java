package com.ez.gboardw.engine;

public final class GuardedHost implements WordComposer.Host {
    public static final int CONTEXT_LENGTH = 32;
    public static final int BEFORE_LENGTH = WordComposer.MAX_TEXT + CONTEXT_LENGTH;
    public record Snapshot(Object connection, int start, int end, String before, String after) {}
    public interface Editor {
        Snapshot read();
        /** Ends any host composing span and resets host composer state before our first write. */
        void begin();
        void replace(int before, String value);
        /** Deletes {@code before} characters against a verified snapshot. */
        default boolean delete(Snapshot expected, int before) { replace(before, ""); return true; }
        /** True when {@link #delete} can remove {@code before} characters at this snapshot. */
        default boolean canDelete(Snapshot snapshot, int before) { return true; }
    }
    private final Editor editor;
    private volatile String status = "idle";
    public String status() { return status; }
    private WordComposer.Result result(WordComposer.Result value, String reason) { status = reason; return value; }
    private Object connection;
    private int anchor = -1;
    private String left = "", right = "";
    private boolean begun;
    private int eventDepth;
    private Snapshot cachedSnapshot;
    private boolean hasCachedSnapshot;
    private String lastBeforeText = "";
    private Object lastReadConnection;
    private int lastReadCaret = -1;
    private int readCount, writeCount, beginCount, adoptionCount;
    private long readNanos;

    public GuardedHost(Editor editor) { this.editor = editor; }
    public String lastBefore() { return lastBeforeText; }
    public Object lastReadConnection() { return lastReadConnection; }
    public int lastReadCaret() { return lastReadCaret; }
    /** Refreshes {@link #lastBefore()} directly from the editor after a host-handled edit. */
    public String peekBefore() {
        try {
            Snapshot s = readSnapshot();
            return s != null && s.before() != null ? s.before() : "";
        } catch (RuntimeException | LinkageError ignored) {
            return lastBeforeText;
        }
    }
    @Override
    public boolean matchesCaret(Object expectedConnection, int expectedCaret) {
        if (expectedConnection == null || expectedCaret < 0) return true;
        try {
            Snapshot s = readSnapshot();
            return usable(s) && s.connection() == expectedConnection && s.start() == expectedCaret;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }
    public int reads() { return readCount; }
    public int writes() { return writeCount; }
    public int begins() { return beginCount; }
    public int adoptions() { return adoptionCount; }
    public long readNanos() { return readNanos; }

    public void beginEvent() { eventDepth++; }
    public void endEvent() {
        if (eventDepth > 0 && --eventDepth == 0) invalidateSnapshot();
    }
    private void invalidateSnapshot() { cachedSnapshot = null; hasCachedSnapshot = false; }
    private Snapshot readSnapshot() {
        if (eventDepth > 0 && hasCachedSnapshot) return cachedSnapshot;
        long startNs = System.nanoTime();
        Snapshot s = editor.read();
        readNanos += System.nanoTime() - startNs;
        readCount++;
        if (s != null && s.before() != null) lastBeforeText = s.before();
        if (usable(s)) {
            lastReadConnection = s.connection();
            lastReadCaret = s.start();
        } else {
            lastReadConnection = null;
            lastReadCaret = -1;
        }
        if (eventDepth > 0) {
            cachedSnapshot = s;
            hasCachedSnapshot = true;
        }
        return s;
    }

    public void forget() {
        connection = null;
        anchor = -1;
        left = right = "";
        begun = false;
        lastBeforeText = "";
        lastReadConnection = null;
        lastReadCaret = -1;
        invalidateSnapshot();
    }

    public void trimPrefix(int count, String trimmed) {
        if (anchor < 0 || count <= 0) return;
        anchor += count;
        String combined = left + trimmed;
        left = combined.substring(Math.max(0, combined.length() - CONTEXT_LENGTH));
        invalidateSnapshot();
    }

    public WordComposer.WordOffer offerSurroundingWord() {
        try {
            Snapshot s = readSnapshot();
            if (!completeBefore(s)) return null;
            int from = s.before().length();
            while (from > 0) {
                int c = s.before().codePointBefore(from);
                if (!wordCharacter(c)) break;
                from -= Character.charCount(c);
            }
            if (splitGrapheme(s)) return null;
            int length = s.before().length() - from;
            // A clipped token is not a complete word. Keep the stock editor's deletion in that case.
            if (length == 0 || length > WordComposer.MAX_TEXT || from == 0 && s.start() > s.before().length()) return null;
            // Strip leading digits at the start of a word (e.g. "5tr" -> "tr") while preserving
            // embedded digits inside an alphanumeric token (e.g. "t5a", "f0").
            int letterStart = from;
            while (letterStart < s.before().length() && Character.isDigit(s.before().codePointAt(letterStart))) {
                letterStart += Character.charCount(s.before().codePointAt(letterStart));
            }
            if (letterStart > from && letterStart < s.before().length()) from = letterStart;
            String word = s.before().substring(from);
            if (!RenderedWord.supported(word) || !hasLetter(word)) return null;
            int suffixEnd = 0;
            while (suffixEnd < s.after().length()) {
                int c = s.after().codePointAt(suffixEnd);
                if (!letterOrMark(c)) break;
                suffixEnd += Character.charCount(c);
            }
            String suffix = s.after().substring(0, suffixEnd);
            if (!suffix.isEmpty() && (!RenderedWord.supported(suffix) || suffixEnd == s.after().length() && suffixEnd >= CONTEXT_LENGTH)) {
                suffix = "";
            }
            final String finalSuffix = suffix;
            return new WordComposer.WordOffer() {
                public String text() { return word; }
                public String suffix() { return finalSuffix; }
                public boolean adopt() { return adoptOffered(s, word); }
            };
        } catch (RuntimeException error) { return null; }
    }

    private boolean adoptOffered(Snapshot offered, String word) {
        try {
            Snapshot s = readSnapshot();
            if (s == null || s.connection() != offered.connection() || !s.equals(offered)) return false;
            connection = s.connection(); anchor = s.start() - word.length();
            begun = false;
            int prefixLen = s.before().length() - word.length();
            left = s.before().substring(Math.max(0, prefixLen - CONTEXT_LENGTH), prefixLen);
            right = s.after();
            adoptionCount++;
            return true;
        } catch (RuntimeException error) { return false; }
    }

    public boolean literalToken() {
        try {
            Snapshot s = readSnapshot();
            if (!completeBefore(s)) return false;
            return WordComposer.isLiteralToken(WordComposer.lastToken(s.before()));
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    public boolean digitWordStart() {
        try {
            Snapshot s = readSnapshot();
            if (!completeBefore(s) || s.before().isEmpty()) return false;
            int from = s.before().length();
            while (from > 0 && Character.isDigit(s.before().codePointBefore(from)))
                from -= Character.charCount(s.before().codePointBefore(from));
            if (from == s.before().length()) return false;
            if (from == 0) return s.start() <= s.before().length();
            int c = s.before().codePointBefore(from);
            return !wordCharacter(c);
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    public boolean splitGrapheme() {
        try {
            Snapshot s = readSnapshot();
            return usable(s) && splitGrapheme(s);
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    public boolean atWordBoundary() {
        try {
            Snapshot s = readSnapshot();
            if (!completeBefore(s)) return false;
            if (s.before().isEmpty()) return s.start() == 0;
            int c = s.before().codePointBefore(s.before().length());
            return !wordCharacter(c);
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    private static boolean hasLetter(String word) {
        for (int i = 0; i < word.length(); ) {
            int cp = word.codePointAt(i);
            if (Character.isLetter(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }
    private static boolean usable(Snapshot s) {
        return s != null && s.connection() != null && s.start() >= 0 && s.start() == s.end();
    }
    private static boolean completeBefore(Snapshot s) {
        return usable(s) && s.start() >= s.before().length();
    }
    private static boolean combiningMark(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK;
    }
    private static boolean letterOrMark(int codePoint) {
        return Character.isLetter(codePoint) || combiningMark(codePoint);
    }
    private static boolean wordCharacter(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || codePoint == '_' || combiningMark(codePoint);
    }
    private static boolean splitGrapheme(Snapshot s) {
        return !s.after().isEmpty() && combiningMark(s.after().codePointAt(0));
    }

    public boolean contextMatches(String owned) {
        try { return matches(readSnapshot(), owned); }
        catch (RuntimeException | LinkageError error) { return false; }
    }

    private boolean matches(Snapshot s, String owned) {
        return s != null && s.connection() == connection && s.start() == s.end()
            && s.start() == anchor + owned.length() && endsWithConcat(s.before(), left, owned)
            && s.after().equals(right);
    }

    private static boolean endsWithConcat(String value, String first, String second) {
        int len = first.length() + second.length();
        int offset = value.length() - len;
        if (offset < 0) return false;
        return value.regionMatches(offset, first, 0, first.length())
            && value.regionMatches(offset + first.length(), second, 0, second.length());
    }

    public WordComposer.Result apply(String owned, String next) {
        boolean wrote = false;
        try {
            Snapshot initial = readSnapshot();
            if (anchor < 0) {
                if (!owned.isEmpty() || !usable(initial)) return result(WordComposer.Result.REJECTED, "snapshot_unavailable");
                connection = initial.connection(); anchor = initial.start();
                begun = false;
                left = initial.before().substring(Math.max(0, initial.before().length() - CONTEXT_LENGTH)); right = initial.after();
            }
            if (!matches(initial, owned)) return result(WordComposer.Result.REJECTED, "context_mismatch");
            int common = 0;
            while (common < owned.length() && common < next.length()
                    && owned.charAt(common) == next.charAt(common)) common++;
            String replacement = next.substring(common);
            boolean changed = !owned.equals(next);
            boolean deleting = changed && replacement.isEmpty();
            int count = owned.length() - common;
            if (deleting && !editor.canDelete(initial, count))
                return result(WordComposer.Result.REJECTED, "delete_unsupported");
            Snapshot verified = initial;
            if (!begun) {
                wrote = true;
                invalidateSnapshot();
                beginCount++;
                editor.begin();
                begun = true;
                verified = readSnapshot();
                if (!matches(verified, owned))
                    return result(WordComposer.Result.FAILED, "begin_context_changed");
                if (deleting && !editor.canDelete(verified, count))
                    return result(WordComposer.Result.FAILED, "delete_unsupported");
            }
            if (changed) {
                invalidateSnapshot();
                if (deleting) {
                    boolean preWrite = !wrote;
                    wrote = true;
                    if (!editor.delete(verified, count))
                        return result(preWrite ? WordComposer.Result.REJECTED : WordComposer.Result.FAILED, "delete_failed");
                    writeCount++;
                } else {
                    wrote = true;
                    writeCount++;
                    editor.replace(count, replacement);
                }
            } else if (!wrote) {
                return result(WordComposer.Result.APPLIED, "applied");
            }
            invalidateSnapshot();
            if (!matches(readSnapshot(), next)) return result(WordComposer.Result.FAILED, "readback_mismatch");
            return result(WordComposer.Result.APPLIED, "applied");
        } catch (RuntimeException | LinkageError error) {
            invalidateSnapshot();
            return result(wrote ? WordComposer.Result.FAILED : WordComposer.Result.REJECTED, wrote ? "write_failed" : "read_failed");
        }
    }
}
