package com.ez.gboardw.engine;

/** Runs the real C++ engine over JNI against an editor model. No suggestions. */
public final class ComposerTest {
    private static int checks;
    private static void equal(Object actual, Object expected) {
        checks++;
        if (!expected.equals(actual)) throw new AssertionError("Expected [" + expected + "] but got [" + actual + "]");
    }

    private static final class Editor implements GuardedHost.Editor {
        String text = "";
        int cursor, start = -1, end = -1, begins, commits;
        final Object connection = new Object();
        public GuardedHost.Snapshot read() {
            return new GuardedHost.Snapshot(connection, cursor, cursor,
                text.substring(Math.max(0, cursor - 544), cursor), text.substring(cursor, Math.min(text.length(), cursor + 32)));
        }
        public void replace(int before, String value) {
            text = text.substring(0, cursor - before) + value + text.substring(cursor);
            cursor += value.length() - before;
            start = end = -1;
        }
        public void begin() { begins++; }
        public void compose(String value) { replace(value, false); }
        public void commit(String value) { commits++; replace(value, true); }
        private void replace(String value, boolean commit) {
            int from = start < 0 ? cursor : start;
            int to = end < 0 ? cursor : end;
            text = text.substring(0, from) + value + text.substring(to);
            cursor = from + value.length();
            start = commit || value.isEmpty() ? -1 : from;
            end = start < 0 ? -1 : cursor;
        }
        void key(WordComposer composer, char key) {
            if (composer.type(key)) return;
            if (key == '\b') {
                if (cursor > 0) {
                    int before = text.offsetByCodePoints(cursor, -1);
                    text = text.substring(0, before) + text.substring(cursor);
                    cursor = before;
                }
            } else replace(String.valueOf(key), true);
        }
        void keys(WordComposer composer, String keys) {
            for (char key : keys.toCharArray()) key(composer, key);
        }
        void move(WordComposer composer, int position) {
            // The editor has moved the caret and ended the old composing region.
            start = end = -1;
            cursor = position;
            composer.externalContextChanged();
        }
    }

    private static final class RenamedCallback {
        final Editor editor;
        RenamedCallback(Editor editor) { this.editor = editor; }
        public void kick() { editor.begin(); }
        public void replace(String text) { editor.compose(text); }
        public void insert(String text) { editor.commit(text); }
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
            public void compose(String value) { callback.compose(value); }
            public void commit(String value) { callback.commit(value); }
        }));
    }

    @org.junit.Test
    public void realEngineTypingAndLifecycle() throws Exception {
        String[][] vectors = {
            {"bwosng", "bướng"}, {"buwosng", "bướng"}, {"buowsng", "bướng"},
            {"Buowngs", "Bướng"}, {"w", "ư"}, {"ww", "w", "ww"}, {"www", "ww"},
            {"uww", "uw"}, {"cwnw", "cwn"}, {"DD", "Đ"}, {"dd", "đ"},
            {"Tieengs Vieetj", "Tiếng Việt"}, {"buowsng\b", "bướn"},
            {"buowsng\b\b", "bướ"}, {"aas\b", ""}, {"uw\b", ""},
            {"safe", "saè", "safe"}, {"safe ", "safe "}, {"safe,", "safe,"},
            {"tooi dang gox tieengs Vieetj.", "tôi dang gõ tiếng Việt."},
            {"aas\b\bs", "s"}, {"buowsng \bs", "buwowngs"},
            {"aa🙂s", "â🙂s"}, {"aa\ns", "â\ns"}, {"aa5s", "â5s", "aa5s"},
            {"aa/path", "â/path"},
            {"more ", "more "}, {"this makes sense ", "this makes sense "},
            {"see you ", "see you "}, {"the theme of rust ", "the theme of rust "},
            {"as soon as ", "as soon as "}, {"office ", "office "}, {"err ", "err "},
            {"safe!", "safe!"}, {"safe?", "safe?"}, {"safe;", "safe;"},
            {"safe\n", "safe\n"}, {"safe\t", "safe\t"},
            {"booj source vaay \bj ", "bộ source vậy "},
            {"booj source vaay \b ", "bộ source vaay "},
            {"vaof office its nhaats ", "vào office ít nhất "},
            {"cos\bo ", "co "}, {"sex \b\be ", "se "},
            {"xem docs nhes ", "xem docs nhé "}
        };
        for (String[] vector : vectors) {
            Editor editor = new Editor();
            WordComposer composer = throughCallbacks(editor);
            editor.keys(composer, vector[0]);
            equal(editor.text, vector[1]);
            composer.close();
            equal(editor.text, vector.length > 2 ? vector[2] : vector[1]);
            equal(editor.start, -1);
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
        equal(previous.type('s'), false);
        previous.close();
        equal(old.commits, 0);
        current.keys(next, "s");
        equal(current.text, "á");
        next.close();

        editor = new Editor();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "b".repeat(140));
        composer.close();
        equal(editor.text, "b".repeat(140));
        equal(editor.start, -1);

        // A bounded region cannot rewrite pre-existing text, even after context repair and undo.
        editor = new Editor();
        editor.text = "prefix 🙂 suffix";
        editor.cursor = "prefix 🙂".length();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "this makes sense booj source vaay \bj ");
        composer.close();
        equal(editor.text, "prefix 🙂this makes sense bộ source vậy  suffix");

        // Oversized tokens pass through until their boundary; their suffix must not become Telex.
        editor = new Editor();
        composer = new WordComposer(new GuardedHost(editor));
        editor.keys(composer, "b".repeat(520) + "aas office ");
        composer.close();
        equal(editor.text, "b".repeat(520) + "aas office ");
        equal(editor.start, -1);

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
        } catch (IllegalArgumentException expected) { checks++; }
        try {
            new CallbackHost(new Object(), RenamedCallback.class.getMethod("kick"),
                    RenamedCallback.class.getMethod("replace", String.class),
                    RenamedCallback.class.getMethod("insert", String.class));
            throw new AssertionError("Wrong receiver accepted");
        } catch (IllegalArgumentException expected) { checks++; }
        System.out.println(checks + " assertions passed; " + vectors.length + " real-engine typing cases plus lifecycle cases");
    }
}
