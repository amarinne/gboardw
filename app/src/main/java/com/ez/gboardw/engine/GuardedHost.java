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
        /** Deletes {@code before} characters; false when this host cannot express the deletion. */
        default boolean delete(int before) { replace(before, ""); return true; }
        /** Deletes {@code before} characters against a verified snapshot. */
        default boolean delete(Snapshot expected, int before) { return delete(before); }
        /** True when {@link #delete} can remove {@code before} characters at this snapshot. */
        default boolean canDelete(Snapshot snapshot, int before) { return true; }
    }
    private final Editor editor;
    private String status = "idle";
    public String status() { return status; }
    private WordComposer.Result result(WordComposer.Result value, String reason) { status = reason; return value; }
    private Object connection;
    private int anchor = -1;
    private String left = "", right = "";
    private boolean begun;
    public GuardedHost(Editor editor) {
        if (WordComposer.MAX_TEXT > BEFORE_LENGTH - CONTEXT_LENGTH)
            throw new IllegalStateException("Snapshot window smaller than the owned text bound");
        this.editor = editor;
    }
    public void forget() { connection = null; anchor = -1; left = right = ""; begun = false; }

    public WordComposer.WordOffer offerSurroundingWord() {
        try {
            Snapshot s = editor.read();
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
            if (!RenderedWord.supported(word) || !word.codePoints().anyMatch(Character::isLetter)) return null;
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
            Snapshot s = editor.read();
            if (s == null || s.connection() != offered.connection() || !s.equals(offered)) return false;
            connection = s.connection(); anchor = s.start() - word.length();
            begun = false;
            String prefix = s.before().substring(0, s.before().length() - word.length());
            left = prefix.substring(Math.max(0, prefix.length() - CONTEXT_LENGTH)); right = s.after();
            return true;
        } catch (RuntimeException error) { return false; }
    }

    public boolean literalToken() {
        try {
            Snapshot s = editor.read();
            if (!completeBefore(s)) return false;
            return WordComposer.isLiteralToken(WordComposer.lastToken(s.before()));
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    public boolean digitWordStart() {
        try {
            Snapshot s = editor.read();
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
            Snapshot s = editor.read();
            return usable(s) && splitGrapheme(s);
        } catch (RuntimeException | LinkageError error) { return false; }
    }

    public boolean atWordBoundary() {
        try {
            Snapshot s = editor.read();
            if (!completeBefore(s)) return false;
            if (s.before().isEmpty()) return s.start() == 0;
            int c = s.before().codePointBefore(s.before().length());
            return !wordCharacter(c);
        } catch (RuntimeException | LinkageError error) { return false; }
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
        try { return matches(editor.read(), owned); }
        catch (RuntimeException | LinkageError error) { return false; }
    }

    private boolean matches(Snapshot s, String owned) {
        return s != null && s.connection() == connection && s.start() == s.end()
            && s.start() == anchor + owned.length() && s.before().endsWith(left + owned)
            && s.after().equals(right);
    }

    public WordComposer.Result apply(String owned, String next) {
        boolean wrote = false;
        try {
            Snapshot initial = editor.read();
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
            boolean deleting = !owned.equals(next) && replacement.isEmpty();
            int count = owned.length() - common;
            if (deleting && !editor.canDelete(initial, count))
                return result(WordComposer.Result.REJECTED, "delete_unsupported");
            Snapshot verified = initial;
            if (!begun) {
                wrote = true; editor.begin(); begun = true;
                verified = editor.read();
                if (!matches(verified, owned))
                    return result(WordComposer.Result.FAILED, "begin_context_changed");
            }
            if (!owned.equals(next)) {
                wrote = true;
                if (deleting) {
                    if (!editor.delete(verified, count))
                        return result(WordComposer.Result.FAILED, "delete_failed");
                } else {
                    editor.replace(count, replacement);
                }
            }
            if (!matches(editor.read(), next)) return result(WordComposer.Result.FAILED, "readback_mismatch");
            return result(WordComposer.Result.APPLIED, "applied");
        } catch (RuntimeException | LinkageError error) {
            return result(wrote ? WordComposer.Result.FAILED : WordComposer.Result.REJECTED, wrote ? "write_failed" : "read_failed");
        }
    }
}
