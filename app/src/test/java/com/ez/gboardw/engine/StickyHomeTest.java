package com.ez.gboardw.engine;

/**
 * Sticky home (T1): the selected keyboard language is the home every word starts in.
 * A word that is not a legal Vietnamese spelling releases its own raw keys and does
 * not flip a persistent English mode. A legal Vietnamese reading always stays, before
 * frequency/context/capital scores. Earlier words are read-only evidence: no automatic
 * multiword rewrites (B10 retired). B5/B6 escapes, digit context and the single-word
 * B1 undo payload are preserved.
 */
public final class StickyHomeTest {
    private static void equal(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]");
    }

    private static final class Editor implements GuardedHost.Editor {
        String text = "";
        int cursor, writes;
        final Object connection = new Object();
        public GuardedHost.Snapshot read() {
            return new GuardedHost.Snapshot(connection, cursor, cursor,
                text.substring(Math.max(0, cursor - GuardedHost.BEFORE_LENGTH), cursor),
                text.substring(cursor, Math.min(text.length(), cursor + GuardedHost.CONTEXT_LENGTH)));
        }
        public void replace(int before, String value) {
            writes++;
            text = text.substring(0, cursor - before) + value + text.substring(cursor);
            cursor += value.length() - before;
        }
        public void begin() {}
        void key(WordComposer composer, char key) {
            if (composer.type(key)) return;
            if (key == '\b') {
                if (cursor > 0) {
                    int before = text.offsetByCodePoints(cursor, -1);
                    text = text.substring(0, before) + text.substring(cursor);
                    cursor = before;
                }
            } else replace(0, String.valueOf(key));
        }
        void keys(WordComposer composer, String keys) {
            for (char key : keys.toCharArray()) key(composer, key);
        }
    }

    private static final class RenamedCallback {
        final Editor editor;
        RenamedCallback(Editor editor) { this.editor = editor; }
        public void kick() { editor.begin(); }
        public void replace(String text) { throw new AssertionError("Unexpected composing callback"); }
        public void insert(String text) { throw new AssertionError("Unexpected commit callback"); }
        public static void wrong(String text) {}
    }

    private static WordComposer throughCallbacks(Editor editor) throws Exception {
        CallbackHost callback = new CallbackHost(new RenamedCallback(editor),
                RenamedCallback.class.getMethod("kick"),
                RenamedCallback.class.getMethod("replace", String.class),
                RenamedCallback.class.getMethod("insert", String.class));
        return new WordComposer(new GuardedHost(new GuardedHost.Editor() {
            public GuardedHost.Snapshot read() { return editor.read(); }
            public void replace(int before, String value) { editor.replace(before, value); }
            public void begin() { callback.begin(); }
        }));
    }

    /** Type the keys, assert the text, then assert the visible word survives teardown unchanged. */
    private static void expect(String keys, String expected) throws Exception {
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, keys);
        equal(editor.text, expected);
        composer.close();
        equal(editor.text, expected);
    }

    @org.junit.Test
    public void mixedVietnameseHomeReleasesOnlyTheIllegalWord() throws Exception {
        // "email" is not a legal Vietnamese spelling: it is released as typed for its own
        // word only, and "rồi gõ tiếp" continue in the Vietnamese home.
        expect("Tooi guwir email roofi gox tieesp ", "Tôi gửi email rồi gõ tiếp ");
        // The released word must not leave English mode behind: the next word composes
        // Vietnamese again (ĐẮC is the uppercase Telex composition of "đắc").
        expect("Tooi safe DDAWCS ", "Tôi safe ĐẮC ");
    }

    @org.junit.Test
    public void consecutiveGuestWordsDoNotStick() throws Exception {
        // Two released words in a row: the third word is Vietnamese again.
        expect("Tooi guwir email slack roofi gox tieesp ", "Tôi gửi email slack rồi gõ tiếp ");
        expect("anh email slack vaayj ", "anh email slack vậy ");
        expect("Tooi safe source DDAWCS ", "Tôi safe source ĐẮC ");
    }

    @org.junit.Test
    public void legalVietnameseReadingStaysEvenWhenRareOrCapitalized() throws Exception {
        // B7 owner rule: legality (spelling validity) decides before frequency, context
        // and capital scores. Dictionary absence is not illegality.
        expect("this ", "thí ");
        expect("or ", "ỏ ");
        expect("Thuowr ", "Thuở ");
        expect("Max ", "Mã ");
        // Per-word legality in one sentence: "makes" is not a legal Vietnamese spelling and
        // is released, while "sến" is legal and stays composed. Earlier words are not
        // rewritten when a later word decides ("thí" is not turned back into "this").
        expect("this makes sense ", "thí makes sến ");
    }

    @org.junit.Test
    public void previousWordsAreReadOnlyEvidence() throws Exception {
        // Every word is decided once, where it is typed: no automatic rewrite of earlier
        // words (B10 retired). Backspace after the boundary is a normal single-word edit,
        // not a multiword undo.
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "vaof office its nhaats ");
        equal(editor.text, "vào office ít nhất ");
        editor.key(composer, '\b');          // the boundary space
        equal(editor.text, "vào office ít nhất");
        editor.key(composer, '\b');          // one whole visible character deleted (no mark peel)
        equal(editor.text, "vào office ít nhấ");
        composer.close();
        equal(editor.text, "vào office ít nhấ");
    }

    @org.junit.Test
    public void escapesAndDigitContextArePreserved() throws Exception {
        // B5 doubled-letter escape and B6 doubled-tone escape stay literal.
        expect("ww ", "w ");
        expect("awss ", "ăs ");
        expect("uwss ", "ưs ");
        // Digit context and acronym/caps handling.
        expect("5trawm ", "5trăm ");
        expect("100W ", "100W ");
        expect("DDAWCS ", "ĐẮC ");
    }

    @org.junit.Test
    public void singleWordUndoPayloadStillRestoresTheVietnameseWord() throws Exception {
        // Rare valid Vietnamese stays Vietnamese ("more " -> "moẻ "); Backspace deletes 1 char cleanly
        // without flipping released illegal words back to mangled Vietnamese.
        expect("more \bf ", "moè ");
        expect("safe \b", "safe");
        expect("safe \b\b\bos ", "sáo ");
    }
}
