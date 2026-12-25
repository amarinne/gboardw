package com.ez.gboardw.engine;

public final class GuardedHost implements WordComposer.Host {
    public static final int CONTEXT_LENGTH = 32;
    public static final int MIN_BEFORE_LENGTH = 96;
    public static final int BEFORE_LENGTH = WordComposer.MAX_TEXT + CONTEXT_LENGTH;
    public record Snapshot(Object connection, int start, int end, String before, String after) {}
    public interface Editor {
        Snapshot read();
        /** Dynamic-window read hint; implementations may request fewer than {@link #BEFORE_LENGTH} chars. */
        default Snapshot read(int beforeHint) { return read(); }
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
    private Object eventToken;
    private Object activeEventToken;
    private Snapshot cachedSnapshot;
    private int cachedBeforeHint;
    private boolean hasCachedSnapshot;
    private String lastBeforeText = "";
    private String lastAfterText = "";
    private boolean lastAfterStartsWithWordChar;
    private Object lastReadConnection;
    private int lastReadCaret = -1;
    private int readCount, writeCount, beginCount, adoptionCount;
    private long readNanos;

    public GuardedHost(Editor editor) { this.editor = editor; }
    public String lastBefore() { return lastBeforeText; }
    public String lastAfter() { return lastAfterText; }
    public boolean afterStartsWithWordChar() { return lastAfterStartsWithWordChar; }
    public Object lastReadConnection() { return lastReadConnection; }
    public int lastReadCaret() { return lastReadCaret; }
    /** Refreshes {@link #lastBefore()} directly from the editor after a host-handled edit. */
    public String peekBefore() {
        eventToken = null;
        invalidateSnapshot();
        try {
            Snapshot s = readSnapshot(MIN_BEFORE_LENGTH);
            return s != null && s.before() != null ? s.before() : "";
        } catch (RuntimeException | LinkageError ignored) {
            return lastBeforeText;
        }
    }
    @Override
    public boolean matchesCaret(Object expectedConnection, int expectedCaret) {
        if (expectedConnection == null || expectedCaret < 0) return true;
        try {
            Snapshot s = readSnapshot(MIN_BEFORE_LENGTH);
            return usable(s) && s.connection() == expectedConnection && s.start() == expectedCaret;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }
    private static boolean beforeMatches(String actualBefore, String expectedBefore, int windowHint) {
        if (expectedBefore.isEmpty()) return actualBefore.isEmpty();
        if (actualBefore.length() >= expectedBefore.length()) {
            return actualBefore.regionMatches(
                actualBefore.length() - expectedBefore.length(),
                expectedBefore, 0, expectedBefore.length());
        }
        // Only allow a shorter actual window if the editor was clamped by windowHint.
        if (actualBefore.length() < windowHint) return false;
        return expectedBefore.regionMatches(
            expectedBefore.length() - actualBefore.length(),
            actualBefore, 0, actualBefore.length());
    }
    @Override
    public boolean matchesBoundaryContext(Object expectedConnection, int expectedCaret,
                                          String expectedBefore, String expectedAfter) {
        // Capture previously observed context before reading so 5-arg next-word taps
        // (expectedBefore/expectedAfter == null) still detect changed left/right text.
        final String prevBefore = lastBeforeText;
        final String prevAfter = lastAfterText;
        final Object prevConn = lastReadConnection;
        final int prevCaret = lastReadCaret;
        final boolean prevAfterWordChar = lastAfterStartsWithWordChar;
        try {
            int hintLen = expectedBefore != null ? expectedBefore.length() : prevBefore.length();
            int hint = Math.min(BEFORE_LENGTH, Math.max(MIN_BEFORE_LENGTH, hintLen + 16));
            Snapshot s = readSnapshot(hint);
            boolean ok = usable(s)
                && completeBefore(s)
                && (expectedConnection == null || s.connection() == expectedConnection)
                && (expectedCaret < 0 || s.start() == expectedCaret)
                && (s.before().isEmpty() ? s.start() == 0 : !wordCharacter(s.before().codePointBefore(s.before().length())));
            if (ok) {
                if (expectedBefore != null) {
                    ok = beforeMatches(s.before(), expectedBefore, hint);
                }
                if (ok && expectedAfter != null) {
                    ok = s.after().equals(expectedAfter);
                }
                if (ok && expectedBefore == null && expectedAfter == null) {
                    if (prevConn != null
                            && (expectedConnection == null || prevConn == expectedConnection)
                            && (expectedCaret < 0 || prevCaret == expectedCaret)) {
                        ok = beforeMatches(s.before(), prevBefore, hint) && s.after().equals(prevAfter);
                    }
                    if (ok && !s.after().isEmpty() && wordCharacter(s.after().codePointAt(0))) {
                        ok = false;
                    }
                }
            }
            if (!ok) {
                // Keep prior captured boundary context intact so a repeated stale tap cannot treat
                // the mutated text as expected.
                lastBeforeText = prevBefore;
                lastAfterText = prevAfter;
                lastAfterStartsWithWordChar = prevAfterWordChar;
                lastReadConnection = prevConn;
                lastReadCaret = prevCaret;
            }
            return ok;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }
    public int reads() { return readCount; }
    public int writes() { return writeCount; }
    public int begins() { return beginCount; }
    public int adoptions() { return adoptionCount; }
    public long readNanos() { return readNanos; }

    public void beginEvent() {
        if (eventDepth == 0) {
            eventToken = null;
            activeEventToken = null;
            invalidateSnapshot();
        }
        eventDepth++;
    }
    public void endEvent() {
        if (eventDepth > 0 && --eventDepth == 0) {
            eventToken = null;
            activeEventToken = null;
            invalidateSnapshot();
        }
    }
    /** Associates a single-use event-scoped pre-read cache with one host event object (wantsKey -> type). */
    public void beginEvent(Object token) {
        if (eventDepth == 0) {
            if (token != null && token == eventToken) {
                // Consume the single-use preserved cache immediately so it can never leak into a later event.
                eventToken = null;
            } else {
                eventToken = null;
                invalidateSnapshot();
            }
            activeEventToken = token;
        }
        eventDepth++;
    }
    public void endEvent(boolean preserveForToken) {
        if (eventDepth > 0 && --eventDepth == 0) {
            if (preserveForToken && activeEventToken != null) {
                eventToken = activeEventToken;
            } else {
                eventToken = null;
                invalidateSnapshot();
            }
            activeEventToken = null;
        }
    }
    private void invalidateSnapshot() {
        cachedSnapshot = null;
        cachedBeforeHint = 0;
        hasCachedSnapshot = false;
    }
    private static int beforeHintFor(int ownedLen) {
        if (ownedLen <= 60) return MIN_BEFORE_LENGTH;
        if (ownedLen <= 120) return 160;
        if (ownedLen <= 240) return 288;
        return BEFORE_LENGTH;
    }
    private Snapshot readSnapshot() {
        return readSnapshot(MIN_BEFORE_LENGTH);
    }
    private Snapshot readSnapshot(int beforeHint) {
        int clampedHint = Math.min(BEFORE_LENGTH, Math.max(MIN_BEFORE_LENGTH, beforeHint));
        if (eventDepth > 0 && hasCachedSnapshot && cachedBeforeHint >= clampedHint) return cachedSnapshot;
        long startNs = System.nanoTime();
        Snapshot s = editor.read(clampedHint);
        readNanos += System.nanoTime() - startNs;
        readCount++;
        if (s != null && s.before() != null) lastBeforeText = s.before();
        if (s != null && s.after() != null) {
            lastAfterText = s.after();
            lastAfterStartsWithWordChar = !lastAfterText.isEmpty()
                && wordCharacter(lastAfterText.codePointAt(0));
        } else {
            lastAfterText = "";
            lastAfterStartsWithWordChar = false;
        }
        if (usable(s)) {
            lastReadConnection = s.connection();
            lastReadCaret = s.start();
        } else {
            lastReadConnection = null;
            lastReadCaret = -1;
        }
        if (eventDepth > 0) {
            cachedSnapshot = s;
            cachedBeforeHint = clampedHint;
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
        lastAfterText = "";
        lastAfterStartsWithWordChar = false;
        lastReadConnection = null;
        lastReadCaret = -1;
        eventToken = null;
        activeEventToken = null;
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

    private static boolean sameSnapshot(Snapshot a, Snapshot b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.connection() == b.connection()
            && a.start() == b.start()
            && a.end() == b.end()
            && a.before().equals(b.before())
            && a.after().equals(b.after());
    }

    private boolean adoptOffered(Snapshot offered, String word) {
        try {
            Snapshot s = readSnapshot();
            if (!sameSnapshot(s, offered)) return false;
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

    public boolean afterLetterWord() {
        try {
            Snapshot s = readSnapshot();
            if (!usable(s)) return false;
            int from = s.before().length();
            while (from > 0) {
                int c = s.before().codePointBefore(from);
                if (!wordCharacter(c)) return false;
                if (Character.isLetter(c)) return true;
                from -= Character.charCount(c);
            }
            return false;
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
    private static boolean wordMark(int codePoint) {
        if (RenderedWord.isVariationSelector(codePoint)) return false;
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK;
    }
    private static boolean letterOrMark(int codePoint) {
        return Character.isLetter(codePoint) || wordMark(codePoint);
    }
    private static boolean wordCharacter(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || codePoint == '_' || wordMark(codePoint);
    }
    private static boolean splitGrapheme(Snapshot s) {
        String before = s.before();
        String after = s.after();
        if (after.isEmpty()) return false;
        // 1. UTF-16 surrogate split (between high and low surrogate, or orphaned low surrogate).
        if (Character.isLowSurrogate(after.charAt(0))) return true;
        if (!before.isEmpty() && Character.isHighSurrogate(before.charAt(before.length() - 1))) return true;

        int afterCp = after.codePointAt(0);
        // 2. Combining marks (Mn/Mc/Me), variation selectors, skin-tone modifiers, tag chars, or ZWJ after caret.
        if (RenderedWord.isGraphemeExtender(afterCp) || afterCp == 0x200D) return true;
        // 3. ZWJ immediately before caret (e.g. 👩‍|💻).
        if (!before.isEmpty() && before.codePointBefore(before.length()) == 0x200D) return true;
        // 4. Regional indicator pair split (odd number of RIs before caret with RI after caret, e.g. 🇻|🇳).
        if (RenderedWord.isRegionalIndicator(afterCp) && !before.isEmpty()) {
            int riBefore = 0;
            int pos = before.length();
            while (pos > 0) {
                int cp = before.codePointBefore(pos);
                if (!RenderedWord.isRegionalIndicator(cp)) break;
                riBefore++;
                pos -= Character.charCount(cp);
            }
            if ((riBefore & 1) == 1) return true;
        }
        return false;
    }

    public boolean contextMatches(String owned) {
        try { return matches(readSnapshot(beforeHintFor(owned.length())), owned); }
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
        int hint = beforeHintFor(Math.max(owned.length(), next.length()));
        try {
            Snapshot initial = readSnapshot(hint);
            if (anchor < 0) {
                if (!owned.isEmpty() || !usable(initial)) return result(WordComposer.Result.REJECTED, "snapshot_unavailable");
                if (splitGrapheme(initial)) return result(WordComposer.Result.REJECTED, "split_grapheme");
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
                verified = readSnapshot(hint);
                if (!matches(verified, owned))
                    return result(WordComposer.Result.FAILED, "begin_context_changed");
                if (deleting && !editor.canDelete(verified, count))
                    return result(WordComposer.Result.FAILED, "delete_unsupported");
            }
            if (changed) {
                invalidateSnapshot();
                if (deleting) {
                    wrote = true;
                    if (!editor.delete(verified, count))
                        return result(WordComposer.Result.FAILED, "delete_failed");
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
            if (!matches(readSnapshot(hint), next)) return result(WordComposer.Result.FAILED, "readback_mismatch");
            return result(WordComposer.Result.APPLIED, "applied");
        } catch (RuntimeException | LinkageError error) {
            invalidateSnapshot();
            return result(wrote ? WordComposer.Result.FAILED : WordComposer.Result.REJECTED, wrote ? "write_failed" : "read_failed");
        }
    }
}
