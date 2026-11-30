package com.ez.gboardw.engine;

/** Runs the real C++ engine over JNI against an editor model. No suggestions. */
public final class ComposerTest {
    private static void equal(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]");
    }

    private static final class Editor implements GuardedHost.Editor {
        String text = "";
        int cursor, writes;
        final Object connection = new Object();
        public GuardedHost.Snapshot read() {
            return new GuardedHost.Snapshot(connection, cursor, cursor,
                text.substring(Math.max(0, cursor - GuardedHost.BEFORE_LENGTH), cursor), text.substring(cursor, Math.min(text.length(), cursor + GuardedHost.CONTEXT_LENGTH)));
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
        void move(WordComposer composer, int position) {
            cursor = position;
            composer.externalContextChanged();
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

    @org.junit.Test
    public void deletingAnEnglishWordAllowsVietnameseRetyping() throws Exception {
        for (String keys : new String[] {"safe aa\baas", "office aa\baas", "safe ab\b\baas"}) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, keys);
            equal(editor.text, keys.startsWith("office") ? "office ấ" : "safe ấ");
            composer.close();
        }
    }

    @org.junit.Test
    public void undoCaseAndDigitRegressions() throws Exception {
        String[][] vectors = {
            // Valid Vietnamese stays Vietnamese ("more " -> "moẻ "); Backspace deletes space and tone replaces cleanly.
            {"more \bf ", "moè "},
            {"more \bf safe ", "moè safe "},
            {"more \bf source ", "moè source "},
            // Released illegal words never flip back on Backspace: Backspace deletes 1 char cleanly.
            {"safe \b", "safe"},
            {"safe \b\b\bos ", "sáo "},
            // Capitalized th-exception: only the second vowel takes the horn.
            {"Thuowr ", "Thuở "},
            {"Thuowr aays ", "Thuở ấy "},
            {"thuowr ", "thuở "},
            // Standalone W after digits is a unit, not a horn key.
            {"100W ", "100W "},
            {"100w ", "100w "},
            {"1W ", "1W "},
            // Digit controls that must keep working.
            {"1casi ", "1cái "},
            {"ma2s ", "ma2s "}
        };
        for (String[] vector : vectors) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, vector[0]);
            equal(editor.text, vector[1]);
            composer.close();
            equal(editor.text, vector[1]);
        }
    }

    @org.junit.Test
    public void nulCorruptionAndDoubledToneEscapes() throws Exception {
        String[][] vectors = {
            // I-6: undoing a circumflex on a toned vowel re-renders that vowel (à/é), never U+0000.
            {"afaa", "àa"},
            {"esee", "ée"},
            {"awsw", "áw"},
            // B6: a doubled tone key on a W/double-key vowel cancels only the tone and
            // appends the literal key, preserving ă/ư/ươ (and â/ô by the same rule).
            {"awss ", "ăs "},
            {"uwss ", "ưs "},
            {"uowss ", "ươs "},
            {"awss mas ", "ăs má "}
        };
        for (String[] vector : vectors) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, vector[0]);
            equal(editor.text, vector[1]);
            if (editor.text.indexOf('\0') >= 0) throw new AssertionError("NUL in output for " + vector[0]);
            composer.close();
            equal(editor.text, vector[1]);
            if (editor.text.indexOf('\0') >= 0) throw new AssertionError("NUL after close for " + vector[0]);
        }
    }

    @org.junit.Test
    public void resumedNumericPrefixAndSplitGraphemeAndDoubleSpace() throws Exception {
        // A1: a digit-started stable prefix resumes Telex after a session restart.
        Editor editor = new Editor();
        editor.text = "5tr"; editor.cursor = editor.text.length();
        WordComposer composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "awm ");
        equal(editor.text, "5trăm ");
        composer.close();

        // A4: a caret inside an NFD grapheme is not adopted; the tone key stays literal.
        editor = new Editor();
        editor.text = "ca\u0300"; editor.cursor = 2;
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "s");
        equal(editor.text, "cas\u0300");
        composer.close();

        // Continued typing at the same split caret also stays with stock handling.
        editor = new Editor();
        editor.text = "ca\u0300"; editor.cursor = 2;
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "as");
        equal(editor.text, "caas\u0300");
        composer.close();

        // A2: the second consecutive space is handed back to the host (double-space period).
        editor = new Editor();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "xin ");
        equal(editor.text, "xin ");
        equal(composer.type(' '), false);
        equal(editor.text, "xin ");
        composer.close();
    }

    @org.junit.Test
    public void identifierUrlAndEmailTokensStayLiteral() throws Exception {
        String[][] vectors = {
            {"obj.dir ", "obj.dir "},
            {"my_var ", "my_var "},
            {"https://var.com ", "https://var.com "},
            {"foo@bar.com ", "foo@bar.com "},
            // Protection ends at whitespace: the next word composes normally.
            {"obj.dir aays ", "obj.dir ấy "},
            {"my_var aays ", "my_var ấy "},
            // Sentence punctuation starts a new token, so the next word composes.
            {"word. aays ", "word. ấy "},
            // Digit control has no identifier marker and still composes.
            {"5trawm ", "5trăm "}
        };
        for (String[] vector : vectors) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, vector[0]);
            equal(editor.text, vector[1]);
            composer.close();
            equal(editor.text, vector[1]);
        }
    }


    @org.junit.Test
    public void peelChainAfterLiteralTokens() throws Exception {
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "obj.dir my_var ddawcs");
        equal(editor.text, "obj.dir my_var đắc");
        // Backspace always deletes one whole visible character (no mark peeling).
        for (String step : new String[] {"đắ", "đ", ""}) {
            editor.key(composer, '\b');
            equal(editor.text, "obj.dir my_var " + step);
        }
        composer.close();
    }


    @org.junit.Test
    public void adoptedWordBackspaceAfterPeel() throws Exception {
        Editor editor = new Editor();
        editor.text = "dac"; editor.cursor = 3;
        WordComposer composer = throughCallbacks(editor);
        editor.key(composer, '\b');
        equal(editor.text, "da");
        editor.key(composer, '\b');
        equal(editor.text, "d");
        composer.close();
    }

    @org.junit.Test
    public void backspacePeelsMarksBeforeDeleting() throws Exception {
        // Explicit z peels tone -> vowel shape -> đ -> literal z; Backspace always deletes 1 whole visible character.
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "ddawcs");
        equal(editor.text, "đắc");
        for (String expected : new String[] {"đăc", "đac", "dac", "dacz"}) {
            editor.key(composer, 'z');
            equal(editor.text, expected);
        }
        composer.close();

        // After z strips the tone, a tone key applies cleanly again.
        editor = new Editor();
        composer = throughCallbacks(editor);
        editor.keys(composer, "ddawcszs");
        equal(editor.text, "đắc");
        composer.close();

        // Whole marked vowels delete in one Backspace and peel cleanly with z.
        editor = new Editor();
        composer = throughCallbacks(editor);
        editor.keys(composer, "aas\b");
        equal(editor.text, "");
        editor.keys(composer, "aasz");
        equal(editor.text, "â");
        editor.key(composer, 'z');
        equal(editor.text, "a");
        composer.close();

        // An adopted (previously rendered) word deletes whole chars on Backspace and peels on z.
        editor = new Editor();
        editor.text = "đắc"; editor.cursor = editor.text.length();
        composer = new WordComposer(new GuardedHost(editor));
        editor.key(composer, '\b');
        equal(editor.text, "đắ");
        editor.key(composer, '\b');
        equal(editor.text, "đ");
        editor.key(composer, 'z');
        equal(editor.text, "d");
        composer.close();
    }

    @org.junit.Test
    public void previousWordsAreNotRewrittenAndBackspaceEditsOneWord() throws Exception {
        // B10 is retired by policy (sticky home): previous words are read-only evidence, so
        // there is no multiword correction to undo. Each word is decided where it is typed:
        // "office" is not a legal Vietnamese spelling and is released, "ít" and "nhất" are
        // legal and stay. Backspace is then an ordinary single-word edit.
        Editor editor = new Editor();
        WordComposer composer = throughCallbacks(editor);
        editor.keys(composer, "vaof office its nhaats ");
        equal(editor.text, "vào office ít nhất ");
        editor.key(composer, '\b');
        equal(editor.text, "vào office ít nhất");
        // Retyping the separator is an ordinary space, not a re-applied correction.
        editor.key(composer, ' ');
        equal(editor.text, "vào office ít nhất ");
        composer.close();

        // Single-word undo keeps its existing continuation behavior.
        editor = new Editor();
        composer = throughCallbacks(editor);
        editor.keys(composer, "booj source vaay \bj ");
        equal(editor.text, "bộ source vậy ");
        composer.close();
    }

    @org.junit.Test
    public void realEngineTypingAndLifecycle() throws Exception {
        String[][] vectors = {
            {"bwosng", "bướng"}, {"buwosng", "bướng"}, {"buowsng", "bướng"},
            {"Buowngs", "Bướng"}, {"w", "ư"}, {"ww", "w", "w"}, {"www", "ww"},
            {"uww", "uw"}, {"cwnw", "cwn"}, {"DD", "Đ"}, {"dd", "đ"},
            {"Tieengs Vieetj", "Tiếng Việt"}, {"buowsng\b", "bướn"},
            // Whole-character Backspace always deletes one visible grapheme (no mark peeling).
            {"buowsng\b\b", "bướ"}, {"aas\b", ""}, {"uw\b", ""},
            {"safe", "saè", "saè"}, {"safe ", "safe "}, {"DDAWCS ", "ĐẮC "}, {"ww ", "w "}, {"safe,", "safe,"},
            {"tooi dang gox tieengs Vieetj.", "tôi dang gõ tiếng Việt."},
            {"aas\bs", "s"}, {"buowsng \bs", "bươngs"},
            {"aa🙂s", "â🙂s"}, {"aa\ns", "â\ns"}, {"aa5s", "â5s", "â5s"},
            {"aa/path", "â/path"},
            // Sticky home (B7 owner rule): the Vietnamese home no longer switches to English
            // for a word. A legal Vietnamese reading always stays ("moẻ", "thí", "sến", "sê",
            // "thêm", "ò", "rút", "á", "sôn", "dóc"); only a word that is not a legal
            // Vietnamese spelling is released as typed ("makes", "you", "office", "err").
            {"more ", "moẻ "}, {"this makes sense ", "thí makes sến "},
            {"see you ", "sê you "}, {"the theme of rust ", "the thêm ò rút "},
            {"as soon as ", "á sôn á "}, {"office ", "office "}, {"err ", "err "},
            {"safe!", "safe!"}, {"safe?", "safe?"}, {"safe;", "safe;"},
            {"safe\n", "safe\n"}, {"safe\t", "safe\t"},
            {"booj source vaay \bj ", "bộ source vậy "},
            // B10 retired: Backspace over the boundary space is a plain delete, not a
            // multiword undo of a correction that no longer happens.
            {"booj source vaay \b ", "bộ source vây "},
            {"vaof office its nhaats ", "vào office ít nhất "},
            {"cos\bo ", "co "}, {"sex \b\be ", "se "},
            {"xem docs nhes ", "xem dóc nhé "}
        };
        for (String[] vector : vectors) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, vector[0]);
            equal(editor.text, vector[1]);
            composer.close();
            equal(editor.text, vector.length > 2 ? vector[2] : vector[1]);
        }

        Editor editor = new Editor();
        editor.text = "prefix 🙂 suffix";
        editor.cursor = "prefix 🙂".length();
        WordComposer composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "buowsng");
        equal(editor.text, "prefix 🙂bướng suffix");
        editor.move(composer, 0);
        editor.keys(composer, "as ");
        equal(editor.text, "á prefix 🙂bướng suffix");
        equal(editor.cursor, 2);
        composer.close();

        // Retired callbacks cannot alter either field or reset the new global session.
        Editor old = new Editor();
        WordComposer previous = new WordComposer(new GuardedHost(old));
        old.keys(previous, "aa");
        Editor current = new Editor();
        WordComposer next = new WordComposer(new GuardedHost(current));
        current.keys(next, "a");
        int oldWrites = old.writes;
        String oldText = old.text;
        equal(previous.type('s'), false);
        previous.close();
        equal(old.writes, oldWrites);
        equal(old.text, oldText);
        current.keys(next, "s");
        equal(current.text, "á");
        next.close();

        editor = new Editor();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "b".repeat(140));
        composer.close();
        equal(editor.text, "b".repeat(140));

        // A bounded region cannot rewrite pre-existing text, even after context repair and undo.
        editor = new Editor();
        editor.text = "prefix 🙂 suffix";
        editor.cursor = "prefix 🙂".length();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "this makes sense booj source vaay \bj ");
        composer.close();
        equal(editor.text, "prefix 🙂thí makes sến bộ source vậy  suffix");

        // Oversized tokens pass through until their boundary; their suffix must not become Telex.
        editor = new Editor();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "b".repeat(520) + "aas office ");
        composer.close();
        equal(editor.text, "b".repeat(520) + "aas office ");

        // Repeated deletions stop at the region boundary and hand the original key to the editor.
        editor = new Editor();
        editor.text = "🙂"; editor.cursor = editor.text.length();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "aa\b");
        equal(editor.text, "🙂");
        equal(composer.type('\b'), false);
        composer.close();

        try {
            new CallbackHost(new RenamedCallback(editor), RenamedCallback.class.getMethod("kick"),
                    RenamedCallback.class.getMethod("wrong", String.class),
                    RenamedCallback.class.getMethod("insert", String.class));
            throw new AssertionError("Static callback accepted");
        } catch (IllegalArgumentException expected) {}
        try {
            new CallbackHost(new Object(), RenamedCallback.class.getMethod("kick"),
                    RenamedCallback.class.getMethod("replace", String.class),
                    RenamedCallback.class.getMethod("insert", String.class));
            throw new AssertionError("Wrong receiver accepted");
        } catch (IllegalArgumentException expected) {}
    }
}
