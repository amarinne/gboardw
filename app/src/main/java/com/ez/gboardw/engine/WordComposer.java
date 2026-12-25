package com.ez.gboardw.engine;

import java.text.Normalizer;

public final class WordComposer {
    public enum Result { APPLIED, REJECTED, FAILED }
    public interface WordOffer {
        String text();
        default String suffix() { return ""; }
        boolean adopt();
    }
    public interface Host {
        Result apply(String owned, String next);
        /** Forget anchors without writing into an editor that may have moved. */
        void forget();
        WordOffer offerSurroundingWord();
        boolean digitWordStart();
        /** True when the token before the cursor is an identifier/URL/email token. */
        boolean literalToken();
        boolean splitGrapheme();
        boolean contextMatches(String owned);
        /** Verifies that the editor connection and collapsed caret still match a published candidate. */
        default boolean matchesCaret(Object expectedConnection, int expectedCaret) { return true; }
        /** Verifies that surrounding before/after context at a boundary has not changed since publishing. */
        default boolean matchesBoundaryContext(Object expectedConnection, int expectedCaret,
                                               String expectedBefore, String expectedAfter) {
            return matchesCaret(expectedConnection, expectedCaret);
        }
        boolean atWordBoundary();
        /** True when the token left of the caret contains a letter of any script. */
        boolean afterLetterWord();
        default void beginEvent() {}
        default void endEvent() {}
        default void trimPrefix(int count, String trimmed) {}
    }
    public static final int MAX_TEXT = 512;
    private static final int MAX_KEYS = 1024;
    private static final int SLIDE_THRESHOLD = 64;
    private final Host host;
    private final long owner;
    private String committed = "", pending = "", midSuffix = "";
    private int keyCount;
    private boolean retired, bypassToken, imported;
    private boolean contextEligible = true;
    private boolean literalMode, literalContinued;

    public WordComposer(Host host) { this.host = host; owner = NativeEngine.claim(); }
    public boolean hasPending() { return !retired && NativeEngine.owns(owner) && !pending.isEmpty(); }
    public boolean hasHistory() {
        return !retired && NativeEngine.owns(owner) && (!committed.isEmpty() || !pending.isEmpty());
    }
    public boolean isMidWord() { return !retired && !midSuffix.isEmpty(); }
    public boolean isLiteralMode() { return !retired && literalMode; }
    /** Current incomplete/editable word at the caret, or empty when at a boundary. */
    public String activeWord() {
        if (retired || !NativeEngine.owns(owner) || literalMode || bypassToken) return "";
        if (!midSuffix.isEmpty()) return committed;
        if (!pending.isEmpty()) return pending;
        if (imported && !committed.isEmpty()) {
            int split = trailingWordStart(committed);
            return split < committed.length() ? committed.substring(split) : "";
        }
        return "";
    }
    /** Replaces the active word with a user-tapped suggestion (never called automatically on Space). */
    public boolean acceptSuggestion(String replacement, boolean appendSpace) {
        return acceptSuggestion(null, null, -1, null, null, replacement, appendSpace);
    }

    /**
     * Replaces the active word with a user-tapped suggestion after verifying a fresh match
     * against the candidate's expected source word, editor connection, and caret offset.
     */
    public boolean acceptSuggestion(String expectedWord, Object expectedConnection, int expectedCaret,
                                    String replacement, boolean appendSpace) {
        return acceptSuggestion(expectedWord, expectedConnection, expectedCaret, null, null, replacement, appendSpace);
    }

    /**
     * Replaces the active word or inserts a next-word prediction after verifying a fresh match
     * against expected source word, editor connection, caret offset, and surrounding boundary text.
     */
    public boolean acceptSuggestion(String expectedWord, Object expectedConnection, int expectedCaret,
                                    String expectedBefore, String expectedAfter,
                                    String replacement, boolean appendSpace) {
        if (!isCurrent() || replacement == null || replacement.isEmpty()) return false;
        host.beginEvent();
        try {
            boolean nextWordTap = expectedWord != null && expectedWord.isEmpty();
            if (nextWordTap) {
                // Verify boundary + full captured left/right context FIRST (before any other host read
                // overwrites GuardedHost's captured lastBefore/lastAfter for the 5-arg overload).
                if (!host.matchesBoundaryContext(expectedConnection, expectedCaret, expectedBefore, expectedAfter)) {
                    return false;
                }
                if (host.splitGrapheme() || !midSuffix.isEmpty() || !host.atWordBoundary()) {
                    return false;
                }
                String owned = ownedText();
                if (!owned.isEmpty()) {
                    if (!host.contextMatches(owned)) {
                        clear();
                        return false;
                    }
                    if (trailingWordStart(owned) < owned.length()) {
                        return false;
                    }
                }
                // Next-word insertion NEVER adopts an existing word; always appends at verified boundary.
                String nextCommitted = appendSpace ? owned + replacement + " " : owned + replacement;
                Result r = apply(nextCommitted, "");
                if (r != Result.APPLIED) return false;
                imported = false;
                NativeEngine.reset(owner);
                if (committed.length() > SLIDE_THRESHOLD) trimBoundaryHistory();
                return true;
            }
            if (expectedConnection != null && expectedCaret >= 0
                    && !host.matchesCaret(expectedConnection, expectedCaret)) {
                return false;
            }
            if (host.splitGrapheme()) {
                return false;
            }
            String owned = ownedText();
            if (!owned.isEmpty() && !host.contextMatches(owned)) {
                clear();
                owned = "";
            }
            if (!midSuffix.isEmpty()) {
                if (expectedWord != null && !expectedWord.isEmpty() && !expectedWord.equals(committed)) {
                    return false;
                }
                Result r = apply(replacement, "");
                if (r == Result.APPLIED) clear();
                return r == Result.APPLIED;
            }
            if (owned.isEmpty()) {
                WordOffer offer = host.offerSurroundingWord();
                if (offer != null && offer.suffix().isEmpty()) {
                    if (expectedWord != null && !expectedWord.isEmpty() && !expectedWord.equals(offer.text())) {
                        return false;
                    }
                    if (offer.adopt()) {
                        committed = owned = offer.text();
                    }
                } else if (expectedWord != null && !expectedWord.isEmpty()) {
                    return false;
                }
            }
            int split = trailingWordStart(owned);
            String currentTail = owned.substring(split);
            if (expectedWord != null && !expectedWord.isEmpty() && !expectedWord.equals(currentTail)) {
                return false;
            }
            String prefix = owned.substring(0, split);
            String nextCommitted = appendSpace ? prefix + replacement + " " : prefix + replacement;
            Result r = apply(nextCommitted, "");
            if (r != Result.APPLIED) return false;
            imported = false;
            NativeEngine.reset(owner);
            if (committed.length() > SLIDE_THRESHOLD) trimBoundaryHistory();
            return true;
        } finally {
            host.endEvent();
        }
    }

    /**
     * Reverts an immediately preceding suggestion tap when the user presses Backspace,
     * swapping back to the original typed word and restoring live composition/candidates.
     */
    public boolean undoSuggestion(String insertedText, String originalWord) {
        if (!isCurrent() || insertedText == null || insertedText.isEmpty()) return false;
        host.beginEvent();
        try {
            String owned = ownedText();
            if (!owned.isEmpty() && !host.contextMatches(owned)) {
                clear();
                owned = "";
            }
            if (!owned.endsWith(insertedText)) return false;
            String prefix = owned.substring(0, owned.length() - insertedText.length());
            String next = (originalWord == null || originalWord.isEmpty()) ? prefix : prefix + originalWord;
            int split = trailingWordStart(next);
            Result r = apply(next.substring(0, split), next.substring(split));
            if (r != Result.APPLIED) return r == Result.FAILED;
            if (next.isEmpty()) {
                clear();
            } else if (pending.isEmpty()) {
                imported = false;
                NativeEngine.reset(owner);
            } else {
                imported = NativeEngine.importWord(owner, pending);
            }
            return true;
        } finally {
            host.endEvent();
        }
    }
    public boolean wantsKey(char key) {
        if (!isCurrent()) return false;
        if (!committed.isEmpty() || !pending.isEmpty() || bypassToken || letter(key)) return true;
        return key == '\b' && (!contextEligible || host.offerSurroundingWord() != null);
    }
    public void abandon() { if (isCurrent()) clear(); retired = true; }

    /** False hands the unchanged event to Gboard. A partial write consumes it and retires. */
    public boolean type(char key) {
        if (!isCurrent()) return false;
        host.beginEvent();
        try {
            return typeInEvent(key, false);
        } finally {
            host.endEvent();
        }
    }

    /** True when the caret follows a word this composer did not type or adopt. */
    public boolean isAfterHostWord() {
        return isCurrent() && !hasHistory() && host.afterLetterWord();
    }

    /** Writes a separator after a word the host typed. REJECTED leaves the key to the host. */
    public Result commitAfterHostWord(String separator) {
        host.beginEvent();
        try {
            if (!isAfterHostWord() || host.splitGrapheme()) return Result.REJECTED;
            Result result = apply(separator, "");
            if (result == Result.APPLIED) {
                contextEligible = true;
                NativeEngine.reset(owner);
            }
            return result;
        } finally {
            host.endEvent();
        }
    }

    private boolean typeInEvent(char key, boolean retried) {
        if (!(key >= ' ' && key <= '~') && key != '\b') return finishWord() == Result.FAILED;
        if (bypassToken) {
            if (host.atWordBoundary()) clear();
            else {
                if (!isWordKey(key) && key != '\b') clear();
                return false;
            }
        }
        String owned = ownedText();
        // Verify ownership before evaluating first-key policies or mode flags so a silent
        // caret move cannot skip digit/split-grapheme/literal guards.
        if (!owned.isEmpty() && !host.contextMatches(owned)) {
            boolean wasLiteral = literalMode;
            clear();
            owned = "";
            if (wasLiteral) return false;
        }
        // Persistent mid-word editing: stay anchored across consecutive keys left of the suffix.
        if (!midSuffix.isEmpty()) {
            if (key != '\b' && !isWordKey(key)) {
                clear();
                return false;
            }
            if (owned.length() >= MAX_TEXT || keyCount >= MAX_KEYS) {
                clear();
                bypassToken = true;
                return false;
            }
            return typeMidWord(key, owned, midSuffix);
        }
        // Identifier/URL/email tokens stay literal until whitespace.
        if (literalMode) {
            if (key == '\b') {
                if (owned.isEmpty()) {
                    boolean token = literalContinued || host.literalToken();
                    literalMode = token;
                    literalContinued = token;
                    return false;
                }
                String next = RenderedWord.withoutLast(owned);
                Result result = apply(next, "");
                if (result == Result.APPLIED && !literalContinued && !host.literalToken()) {
                    literalMode = false;
                    String word = lastToken(next);
                    if (!word.isEmpty()) imported = NativeEngine.importWord(owner, word);
                }
                return result == Result.APPLIED || result == Result.FAILED;
            }
            if (key == ' ' || key == '\t') { literalMode = false; literalContinued = false; clear(); return false; }
            if (key >= ' ' && key <= '~') {
                if (owned.length() >= MAX_TEXT) {
                    committed = pending = "";
                    keyCount = 0;
                    host.forget();
                    literalContinued = true;
                    owned = "";
                }
                Result result = apply(owned + key, "");
                return result == Result.APPLIED || result == Result.FAILED;
            }
            literalMode = false;
            literalContinued = false;
        }
        // A caret inside a grapheme (combining mark, surrogate pair, ZWJ emoji, flag, VS) is
        // unsupported: check BEFORE literal-token handling, digit guards, adoption, and writes.
        if (owned.isEmpty() && host.splitGrapheme()) return false;
        if ((letter(key) || key >= '0' && key <= '9')
                && (literalToken(owned) || owned.isEmpty() && host.literalToken())) {
            Result result = apply(owned + key, "");
            if (result != Result.APPLIED) return result == Result.FAILED;
            literalMode = true;
            return true;
        }
        // A standalone W after digits is a unit/label (100W), not a horn key. Stock keeps it literal.
        if (owned.isEmpty() && (key == 'w' || key == 'W') && host.digitWordStart()) return false;
        // A second consecutive space belongs to Gboard's double-space period handling.
        if (key == ' ' && owned.endsWith(" ")) return finishWord() == Result.FAILED;
        if (contextEligible && owned.isEmpty() && (letter(key) || key == '\b')) {
            WordOffer offer = host.offerSurroundingWord();
            if (offer != null && offer.adopt()) {
                committed = owned = offer.text();
                String suffix = offer.suffix();
                if (suffix != null && !suffix.isEmpty()) {
                    if (owned.length() >= MAX_TEXT) {
                        clear();
                        bypassToken = isWordKey(key) || key == '\b';
                        return false;
                    }
                    imported = true;
                    midSuffix = suffix;
                    return typeMidWord(key, owned, suffix);
                }
                imported = NativeEngine.importWord(owner, owned);
            }
        }
        if (owned.isEmpty() && !letter(key)) { contextEligible = true; return false; }
        if (owned.length() >= MAX_TEXT || keyCount >= MAX_KEYS) {
            boolean inWord = imported || !pending.isEmpty() || trailingWordStart(owned) < owned.length();
            if (finishWord() == Result.FAILED) return true;
            bypassToken = inWord && (isWordKey(key) || key == '\b');
            return !inWord && !retried && letter(key) && typeInEvent(key, true);
        }
        // Backspace always deletes exactly one visible grapheme (no mark peeling) and
        // re-imports the remaining visible word directly so raw history can never drift.
        if (key == '\b') {
            String next = RenderedWord.withoutLast(owned);
            int split = trailingWordStart(next);
            Result result = apply(next.substring(0, split), next.substring(split));
            if (result != Result.APPLIED) return result == Result.FAILED;
            if (next.isEmpty() || pending.isEmpty()) clear();
            else imported = NativeEngine.importWord(owner, pending);
            return true;
        }
        String base = imported ? nfc(owned) : owned;
        NativeEngine.Edit edit = NativeEngine.press(owner, key);
        int editableLen = base.length() - trailingWordStart(base);
        if (edit.deleteCount() > editableLen) { preserveWord(); return false; }
        String next = base.substring(0, base.length() - edit.deleteCount()) + edit.text();
        boolean boundary = !isWordKey(key);
        int split = boundary ? next.length() : trailingWordStart(next);
        Result result = apply(next.substring(0, split), next.substring(split));
        if (result != Result.APPLIED) return result == Result.FAILED;
        if (next.isEmpty()) clear();
        else if (boundary) {
            if (imported) {
                imported = false;
                NativeEngine.reset(owner);
            }
            if (committed.length() > SLIDE_THRESHOLD) trimBoundaryHistory();
        }
        return true;
    }

    /**
     * Caret inside an existing word (e.g. {@code hoa|ng} + {@code f} -> {@code hoà|ng}).
     * Only mutates text left of the caret so suffix integrity and caret offset stay exact.
     */
    private boolean typeMidWord(char key, String before, String suffix) {
        String nextBefore;
        if (key == '\b') {
            nextBefore = RenderedWord.withoutLast(before);
        } else if (isTelexEditKey(key)) {
            String beforeNfc = nfc(before);
            String suffixNfc = nfc(suffix);
            String fullNfc = beforeNfc + suffixNfc;
            String edited = null;
            boolean fullModifiedSuffix = false;
            if (NativeEngine.importWord(owner, fullNfc)) {
                NativeEngine.Edit edit = NativeEngine.press(owner, key);
                if (edit.deleteCount() <= fullNfc.length()) {
                    String combined = fullNfc.substring(0, fullNfc.length() - edit.deleteCount()) + edit.text();
                    if (combined.endsWith(suffixNfc)) {
                        String candidate = combined.substring(0, combined.length() - suffixNfc.length());
                        if (!candidate.equals(beforeNfc)) edited = candidate;
                    } else if (!combined.equals(fullNfc + key)) {
                        // Repeating a mark key undoes it and appends the literal key at the word end
                        // (hoáng + s -> hoangs). Keep the undo, but insert the key at the caret.
                        String undone = undoneBefore(combined, suffixNfc, key);
                        if (undone != null) edited = undone + key;
                        // The full word consumed the Telex key inside the suffix (e.g. ho|ang + s -> hoáng):
                        // never fall back to beforeNfc alone or tone would misplace onto the wrong vowel (hóang).
                        else fullModifiedSuffix = true;
                    }
                }
            }
            if (edited == null && !fullModifiedSuffix && NativeEngine.importWord(owner, beforeNfc)) {
                NativeEngine.Edit edit = NativeEngine.press(owner, key);
                if (edit.deleteCount() <= beforeNfc.length()) {
                    String candidate = beforeNfc.substring(0, beforeNfc.length() - edit.deleteCount()) + edit.text();
                    if (!candidate.equals(beforeNfc + key)) edited = candidate;
                }
            }
            nextBefore = edited != null ? edited : before + key;
        } else {
            nextBefore = before + key;
        }
        Result result = apply(nextBefore, "");
        if (result == Result.APPLIED && nextBefore.isEmpty()) clear();
        return result == Result.APPLIED || result == Result.FAILED;
    }

    /**
     * Left part of the word after a mark undo, or null when {@code combined} is not an undo or the
     * removed mark sits right of the caret (that text must stay unchanged).
     */
    private static String undoneBefore(String combined, String suffix, char key) {
        int end = combined.length() - 1;
        if (end < suffix.length() || combined.charAt(end) != key) return null;
        String undone = combined.substring(0, end);
        return undone.endsWith(suffix) ? undone.substring(0, end - suffix.length()) : null;
    }

    private void trimBoundaryHistory() {
        int wordEnd = committed.length();
        while (wordEnd > 0) {
            int c = committed.codePointBefore(wordEnd);
            if (wordCharacter(c)) break;
            wordEnd -= Character.charCount(c);
        }
        int trimLen = trailingWordStart(committed, wordEnd);
        if (trimLen <= 0) return;
        String trimmed = committed.substring(0, trimLen);
        committed = committed.substring(trimLen);
        keyCount = committed.length();
        host.trimPrefix(trimLen, trimmed);
    }

    private String ownedText() {
        if (pending.isEmpty()) return committed;
        if (committed.isEmpty()) return pending;
        return committed + pending;
    }

    private static String nfc(String value) {
        return NativeEngine.toNfc(value);
    }

    private static boolean isTelexEditKey(char key) {
        char c = Character.toLowerCase(key);
        return c == 's' || c == 'f' || c == 'r' || c == 'x' || c == 'j'
            || c == 'z' || c == 'w' || c == 'a' || c == 'e' || c == 'o' || c == 'd';
    }

    /**
     * Boundary finalization: releases illegal / EN-only guest words on uninterrupted fresh typing.
     * Imported or explicitly edited words are preserved unchanged by the native engine.
     */
    public Result finishWord() {
        if (!isCurrent()) return Result.REJECTED;
        Result result = Result.APPLIED;
        String owned = ownedText();
        if (!owned.isEmpty() && !imported && !literalMode) {
            String next = owned;
            NativeEngine.Edit edit = NativeEngine.press(owner, '\n');
            int editableLen = owned.length() - trailingWordStart(owned);
            if (edit.deleteCount() <= editableLen && edit.text().endsWith("\n")) {
                next = owned.substring(0, owned.length() - edit.deleteCount())
                    + edit.text().substring(0, edit.text().length() - 1);
            }
            if (!next.equals(owned)) result = host.apply(owned, next);
        }
        retired = result == Result.FAILED;
        clear();
        return result;
    }

    public void preserveWord() { if (isCurrent()) clear(); }
    public Result handoffInsertion() { Result result = finishWord(); contextEligible = false; return result; }
    public void externalContextChanged() { if (isCurrent()) { clear(); contextEligible = true; } }
    public void close() { preserveWord(); retired = true; }

    private void clear() {
        committed = pending = midSuffix = ""; keyCount = 0; bypassToken = imported = false;
        literalMode = literalContinued = false;
        contextEligible = true;
        host.forget(); NativeEngine.reset(owner);
    }

    private boolean literalToken(String owned) { return isLiteralToken(lastToken(owned)); }
    static String lastToken(String text) {
        int from = text.length();
        while (from > 0) {
            int c = text.codePointBefore(from);
            if (Character.isWhitespace(c)) break;
            from -= Character.charCount(c);
        }
        return text.substring(from);
    }
    public static boolean isLiteralToken(String token) {
        int marker = -1;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c == '@' || c == '.' || c == '_' || c == ':') { marker = i; break; }
        }
        if (marker < 1) return false;
        char markerChar = token.charAt(marker);
        if (markerChar == '.' && marker < 3) return false;
        if (markerChar == ':' && marker < 2) return false;
        for (int i = 0; i < marker; i++) {
            char c = token.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) return false;
        }
        if (markerChar != ':') return true;
        int after = marker + 1;
        int rem = token.length() - after;
        if (rem == 0) return true;
        if (token.charAt(after) != '/') return false;
        return rem == 1 || token.charAt(after + 1) == '/';
    }
    private static boolean letter(char key) { return key >= 'a' && key <= 'z' || key >= 'A' && key <= 'Z'; }
    public static boolean isWordKey(char key) { return letter(key) || key >= '0' && key <= '9' || key == '_'; }
    private Result apply(String nextCommitted, String nextPending) {
        String owned = ownedText();
        String next = nextPending.isEmpty() ? nextCommitted
            : (nextCommitted.isEmpty() ? nextPending : nextCommitted + nextPending);
        Result result = host.apply(owned, next);
        if (result == Result.APPLIED) {
            committed = nextCommitted; pending = nextPending; keyCount++;
        } else {
            clear(); retired = result == Result.FAILED;
        }
        return result;
    }
    private static int trailingWordStart(String text) {
        return trailingWordStart(text, text.length());
    }
    private static int trailingWordStart(String text, int end) {
        int from = end;
        while (from > 0) {
            int c = text.codePointBefore(from);
            if (!wordCharacter(c)) break;
            from -= Character.charCount(c);
        }
        return from;
    }
    private static boolean wordCharacter(int codePoint) {
        if (RenderedWord.isVariationSelector(codePoint)) return false;
        int type = Character.getType(codePoint);
        return Character.isLetterOrDigit(codePoint) || codePoint == '_'
            || type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK;
    }
    private boolean isCurrent() {
        if (!NativeEngine.owns(owner)) { retired = true; committed = pending = midSuffix = ""; host.forget(); }
        return !retired;
    }
}
