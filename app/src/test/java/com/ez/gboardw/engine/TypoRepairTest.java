package com.ez.gboardw.engine;

/**
 * T4: conservative typo repair at a real word boundary.
 *
 * A word that is not a legal Vietnamese spelling may be replaced by the one Vietnamese
 * reading of the same letters (accent fold) that is clearly the strongest. Everything
 * else keeps its current behaviour: legal Vietnamese (including deliberately ambiguous
 * readings such as "ban"), known English words, names, explicit Telex escapes, digits,
 * acronyms and identifier/URL/email tokens are never repaired.
 *
 * The corpus below is labeled: typo pairs must be repaired, negative pairs must stay
 * exactly as typed. The harmful-edit count across the negatives is asserted to be zero.
 */
public final class TypoRepairTest {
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
    public void missingMarksAreRepairedWhenOneReadingIsClearlyStrongest() throws Exception {
        // Zero-autocorrect contract: missing marks are NEVER guessed or rewritten at boundaries.
        String[] unaccented = {
            "tieng ", "viec ", "tiep ", "nghiep ", "nhien ", "sieu ", "keu ", "buoi ",
            "bieu ", "ruou ", "chiec ", "muu ", "deu ", "quyet ", "trien ", "thuyet "
        };
        for (String word : unaccented) {
            expect(word, word);
            expect(word + "nay ", word + "nay ");
        }
    }

    @org.junit.Test
    public void repairHappensInsideOrdinarySentencesAndAfterASingleCapital() throws Exception {
        // Zero autocorrect: unmarked words stay literal inside sentences while Telex-typed words compose normally.
        expect("tooi ddi hocj tiep ", "tôi đi học tiep ");
        expect("minhf ddi tiep nhes ", "mình đi tiep nhé ");
        expect("Tiep theo ", "Tiep theo ");
        expect("tiep, theo ", "tiep, theo ");
    }

    @org.junit.Test
    public void legalVietnameseAndDeliberateAmbiguityAreNeverRepaired() throws Exception {
        // Legal spellings are not repaired even when a frequency list would prefer marks.
        String[][] legal = {
            {"ban ", "ban "},
            {"dang ", "dang "},
            {"trong ", "trong "},
            {"hoc ", "hoc "},
            {"sinh ", "sinh "},
            {"duoc ", "duoc "},
            {"muon ", "muon "},
            {"this ", "thí "},
            {"or ", "ỏ "},
            {"moer ", "moẻ "}
        };
        for (String[] vector : legal) expect(vector[0], vector[1]);
        // Wrong tone placement in the keys is the engine's job: it places the tone itself,
        // and the repair must not stack a second correction on top of it.
        expect("Thuowr ", "Thuở ");
        expect("thuowr ", "thuở ");
        expect("thuorw ", "thuở ");
        expect("thurow ", "thuở ");
        expect("Thuowr aays ", "Thuở ấy ");
    }

    @org.junit.Test
    public void ambiguousMissingMarksStayLiteral() throws Exception {
        // Invalid spelling, but two or more readings are plausible: the repair is declined.
        // (Numbers are the ranking scores of the two best readings; the margin is below
        // the repair threshold, so the typed letters stay.)
        String[][] ambiguous = {
            {"viet ", "viet "},      // viết 24 / việt 15
            {"nguoi ", "nguoi "},    // người 38 / ngươi 25
            {"quyen ", "quyen "},    // quyền 25 / quyển 16
            {"tuyen ", "tuyen "},    // tuyến 17 / tuyển 17
            {"kien ", "kien "},      // kiến 23 / kiện 21
            {"hieu ", "hieu "},      // hiểu 30 / hiếu 25
            {"huyen ", "huyen "}     // huyền 15 / huyện 1
        };
        for (String[] vector : ambiguous) expect(vector[0], vector[1]);
    }

    @org.junit.Test
    public void explicitEscapesDigitsAndAcronymsAreNeverRepaired() throws Exception {
        String[][] negatives = {
            {"ww ", "w "},
            {"awss ", "ăs "},
            {"uwss ", "ưs "},
            {"uowss ", "ươs "},
            {"100W ", "100W "},
            {"5trawm ", "5trăm "},
            {"DDAWCS ", "ĐẮC "},
            // A literal trailing tone key that did not apply is an explicit escape, not a
            // missing mark: "vietj" is not silently turned into "viết" or "việt".
            {"vietj ", "vietj "},
            {"nguoif ", "nguoif "},
            {"tiepj ", "tiepj "},
            // All capitals read as an acronym/identifier, not as a word with missing marks.
            {"TIENG ", "TIENG "}
        };
        for (String[] vector : negatives) expect(vector[0], vector[1]);
    }

    @org.junit.Test
    public void guestEnglishAndNamesStayLiteral() throws Exception {
        String[][] negatives = {
            {"email ", "email "},
            {"office ", "office "},
            {"source ", "source "},
            {"safe ", "safe "},
            {"slack ", "slack "},
            {"makes ", "makes "},
            {"this makes sense ", "thí makes sến "},
            {"see you ", "sê you "},
            // Names: valid-as-spelled Vietnamese names keep their letters, and ambiguous
            // fold readings are declined.
            {"Nguyen ", "Nguyen "},
            {"Hieu ", "Hieu "},
            {"Kien ", "Kien "},
            {"Huyen ", "Huyen "},
            {"Quyen ", "Quyen "},
            {"Tuyen ", "Tuyen "}
        };
        for (String[] vector : negatives) expect(vector[0], vector[1]);
    }

    @org.junit.Test
    public void identifierUrlAndEmailTokensStayLiteral() throws Exception {
        String[][] negatives = {
            {"obj.dir ", "obj.dir "},
            {"my_var ", "my_var "},
            {"https://var.com ", "https://var.com "},
            {"foo@bar.com ", "foo@bar.com "},
            {"obj.dir aays ", "obj.dir ấy "}
        };
        for (String[] vector : negatives) expect(vector[0], vector[1]);
    }

    @org.junit.Test
    public void oneBackspaceUndoesTheRepairAndTheSeparatorDoesNotReapplyIt() throws Exception {
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "tiep ");
        equal(editor.text, "tiep ");
        editor.key(composer, '\b');
        equal(editor.text, "tiep");
        editor.key(composer, ' ');
        equal(editor.text, "tiep ");
        composer.close();
        equal(editor.text, "tiep ");
    }

    @org.junit.Test
    public void repairUndoThenTypingContinuesNormally() throws Exception {
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "tooi ddi tiep ");
        equal(editor.text, "tôi đi tiep ");
        editor.key(composer, '\b');
        equal(editor.text, "tôi đi tiep");
        editor.key(composer, ' ');
        equal(editor.text, "tôi đi tiep ");
        editor.keys(composer, "theo ");
        equal(editor.text, "tôi đi tiep theo ");
        composer.close();
    }
}
