package com.ez.gboardw.engine;

/** Checks a bounded editor suffix at an absolute cursor before every edit. Never logs text. */
public final class GuardedHost implements WordComposer.Host {
    public record Snapshot(Object connection, int start, int end, String before, String after) {}
    public interface Editor {
        Snapshot read();
        void begin();
        void compose(String value);
        void commit(String value);
        /** Host-owned replacement updates its caches and performs its own batch edit. */
        void replace(int before, String value);
    }
    private final Editor editor;
    private String status = "idle";
    public String status() { return status; }
    private WordComposer.Result result(WordComposer.Result value, String reason) { status = reason; return value; }
    private Object connection;
    private int anchor = -1;
    private String left = "", right = "";
    public GuardedHost(Editor editor) { this.editor = editor; }
    public void forget() { connection = null; anchor = -1; left = right = ""; }

    private boolean matches(Snapshot s, String owned) {
        return s != null && s.connection() == connection && s.start() == s.end()
            && s.start() == anchor + owned.length() && s.before().endsWith(left + owned)
            && s.after().equals(right);
    }
    public WordComposer.Result apply(String committed, String preedit, String nextCommitted, String nextPreedit) {
        boolean wrote = false;
        try {
            Snapshot initial = editor.read();
            if (anchor < 0) {
                if (!committed.isEmpty() || !preedit.isEmpty() || initial == null || initial.connection() == null
                    || initial.start() < 0 || initial.start() != initial.end()) return result(WordComposer.Result.REJECTED, "snapshot_unavailable");
                connection = initial.connection(); anchor = initial.start();
                left = initial.before().substring(Math.max(0, initial.before().length() - 32)); right = initial.after();
            }
            if (!matches(initial, committed + preedit)) return result(WordComposer.Result.REJECTED, "context_mismatch");
            if ((committed + preedit).isEmpty()) { wrote = true; editor.begin(); }
            if (committed.equals(nextCommitted)) {
                if (!preedit.equals(nextPreedit)) { wrote = true; editor.compose(nextPreedit); }
            } else {
                int common = 0;
                while (common < committed.length() && common < nextCommitted.length()
                        && committed.charAt(common) == nextCommitted.charAt(common)) common++;
                // End preedit before replacing any committed text. Its content is in nextCommitted/nextPreedit.
                if (!preedit.isEmpty()) { wrote = true; editor.commit(""); }
                String insertion = nextCommitted.substring(common);
                int deletion = committed.length() - common;
                wrote = true;
                if (deletion == 0) editor.commit(insertion);
                else editor.replace(deletion, insertion);
                if (!nextPreedit.isEmpty()) editor.compose(nextPreedit);
            }
            if (!matches(editor.read(), nextCommitted + nextPreedit)) return result(WordComposer.Result.FAILED, "readback_mismatch");
            return result(WordComposer.Result.APPLIED, "applied");
        } catch (RuntimeException error) {
            return result(wrote ? WordComposer.Result.FAILED : WordComposer.Result.REJECTED, wrote ? "write_failed" : "read_failed");
        }
    }
}
