package com.ez.gboardw.engine;

import java.text.BreakIterator;
import java.util.Locale;
import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Verification suite for the zero-config, transparent Telex contract:
 *  - Tone replacement on checked finals without engine failure
 *  - Explicit 'z' 3-step peel (tone -> vowel shape -> đ -> literal)
 *  - Whole-character Backspace (no mark peel, no auto-release undo-swap)
 *  - Pure structural legality release (release illegal; keep rare valid VN)
 *  - Momentum Backspace & surrounding-text / mid-word editing
 *  - Randomized 5,000-sequence fuzz invariant check
 */
public final class TransparentTelexTest {

    private static final class Editor implements GuardedHost.Editor {
        String text = "";
        int cursor = 0;
        final Object connection = new Object();

        @Override
        public GuardedHost.Snapshot read() {
            return new GuardedHost.Snapshot(
                connection, cursor, cursor,
                text.substring(Math.max(0, cursor - GuardedHost.BEFORE_LENGTH), cursor),
                text.substring(cursor, Math.min(text.length(), cursor + GuardedHost.CONTEXT_LENGTH))
            );
        }

        @Override
        public void begin() {}

        @Override
        public void replace(int before, String value) {
            text = text.substring(0, cursor - before) + value + text.substring(cursor);
            cursor += value.length() - before;
        }

        void key(WordComposer composer, char k) {
            if (composer.type(k)) return;
            if (k == '\b') {
                if (cursor > 0) {
                    int prev = previousGraphemeStart(text, cursor);
                    text = text.substring(0, prev) + text.substring(cursor);
                    cursor = prev;
                }
            } else {
                replace(0, String.valueOf(k));
            }
        }

        void keys(WordComposer composer, String seq) {
            for (int i = 0; i < seq.length(); i++) key(composer, seq.charAt(i));
        }

        void move(WordComposer composer, int pos) {
            cursor = pos;
            composer.externalContextChanged();
        }
    }

    private static int previousGraphemeStart(String text, int cursor) {
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(text);
        int prev = it.preceding(cursor);
        return prev == BreakIterator.DONE ? 0 : prev;
    }

    private static int graphemeCount(String s) {
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(s);
        int count = 0;
        while (it.next() != BreakIterator.DONE) count++;
        return count;
    }

    private static String run(String keys) {
        Editor e = new Editor();
        WordComposer c = new WordComposer(new GuardedHost(e));
        e.keys(c, keys);
        String beforeClose = e.text;
        c.close();
        assertEquals("close() must preserve visible text for: " + keys, beforeClose, e.text);
        assertEquals("No NUL characters allowed for: " + keys, -1, e.text.indexOf('\0'));
        return e.text;
    }

    private static void assertTrace(String keys, String... expectedSteps) {
        assertEquals("keys and expectedSteps length must match", keys.length(), expectedSteps.length);
        Editor e = new Editor();
        WordComposer c = new WordComposer(new GuardedHost(e));
        for (int i = 0; i < keys.length(); i++) {
            e.key(c, keys.charAt(i));
            assertEquals("Step " + i + " ('" + keys.charAt(i) + "') of \"" + keys + "\"",
                expectedSteps[i], e.text);
            assertEquals(-1, e.text.indexOf('\0'));
        }
        c.close();
    }

    @Test
    public void toneReplacementAndCheckedFinalsPerKey() {
        assertTrace("capsfsfsf ",
            "c", "ca", "cap", "cáp", "càp", "cáp", "càp", "cáp", "càp", "càp ");
        assertTrace("catsfsf ",
            "c", "ca", "cat", "cát", "càt", "cát", "càt", "càt ");
        assertTrace("casfsf ",
            "c", "ca", "cá", "cà", "cá", "cà", "cà ");

        // First tone on checked finals (c, ch, p, t) permits only sắc or nặng.
        assertEquals("bacf ", run("bacf "));
        assertEquals("bapf ", run("bapf "));
        assertEquals("bachr ", run("bachr "));
        assertEquals("batx ", run("batx "));
        assertEquals("caft ", run("caft "));
        assertEquals("lift ", run("lift "));
        assertEquals("lifts ", run("lifts "));

        // Once a valid first tone exists on a checked final, replacing it succeeds and stays protected.
        assertEquals("càp ", run("capsf "));
        assertEquals("cảp ", run("capjr "));
        assertEquals("bãc ", run("bacjx "));
        assertEquals("bàch ", run("bachsf "));
    }

    @Test
    public void explicitZThreeStepPeelLiveAndAdopted() {
        // Tone -> vowel shape -> đ -> literal z
        assertTrace("dduowcjzzzz",
            "d", "đ", "đu", "đuo", "đươ", "đươc", "được", "đươc", "đuoc", "duoc", "duocz");
        assertTrace("tieengszzz",
            "t", "ti", "tie", "tiê", "tiên", "tiêng", "tiếng", "tiêng", "tieng", "tiengz");
        assertTrace("aaszzz",
            "a", "â", "ấ", "â", "a", "az");

        assertEquals("ban ", run("bansz "));
        assertEquals("a ", run("aaz "));
        assertEquals("a ", run("awz "));
        assertEquals("o ", run("owz "));
        assertEquals("u ", run("uwz "));
        assertEquals("d ", run("ddz "));
        assertEquals("e ", run("eez "));
        assertEquals("o ", run("ooz "));
        assertEquals("D ", run("DDz "));
        assertEquals("A ", run("AAz "));
        assertEquals("U ", run("UWz "));
        assertEquals("O ", run("OWz "));

        // z bypasses spelling blocks and protects against boundary restore.
        assertEquals("cat ", run("caftz "));
        assertEquals("caz ", run("caszz "));

        // Literal z when no tone/shape/đ exists.
        assertEquals("zalo ", run("zalo "));
        assertEquals("zero ", run("zero "));
        assertEquals("jazz ", run("jazz "));
        assertEquals("hoaz ", run("hoaz "));

        // Adopted/re-entered word with illegal coda still peels on z.
        Editor e = new Editor();
        e.text = "cầb";
        e.cursor = e.text.length();
        WordComposer c = new WordComposer(new GuardedHost(e));
        e.key(c, 'z'); assertEquals("câb", e.text);
        e.key(c, 'z'); assertEquals("cab", e.text);
        e.key(c, 'z'); assertEquals("cabz", e.text);
        c.close();
    }

    @Test
    public void mixedWordReleaseIllegalKeepRareValid() {
        // Illegal or incomplete Vietnamese spellings release exact raw keys at boundary.
        String[] released = {
            "raw ", "safe ", "world ", "email ", "server ", "coffee ", "deploy ",
            "office ", "source ", "slack ", "makes ", "yeus ", "nguyens ",
            "gradle ", "kubectl ", "cheese ", "seemed ", "deepseek ",
            "TestFlight ", "testflight ", "bestfriend ",
            "assess ", "mississippi ", "offer ", "asus ", "Asus ", "ASUS "
        };
        for (String w : released) {
            assertEquals("Illegal VN word must release raw: " + w, w, run(w));
        }

        // Open short ă/â releases raw ("raw " -> "raw "), while closed rime composes ("rawn " -> "răn ").
        assertEquals("răn ", run("rawn "));

        // Mixed sentence: verify live Vietnamese composition before boundary too.
        assertEquals("Tôi gửi email rồi gõ tiếp ", run("Tooi guwir email roofi gox tieesp "));
        assertEquals("Tôi gửi email rồi", run("Tooi guwir email roofi"));

        // Valid Vietnamese and rare valid Vietnamese stay Vietnamese.
        String[][] kept = {
            {"this ", "thí "}, {"is ", "í "}, {"bans ", "bán "}, {"cos ", "có "},
            {"sex ", "sẽ "}, {"char ", "chả "}, {"var ", "vả "}, {"tar ", "tả "},
            {"more ", "moẻ "}, {"does ", "doé "}, {"moef ", "moè "}, {"moer ", "moẻ "},
            {"rieetj ", "riệt "}, {"chitj ", "chịt "}, {"or ", "ỏ "}, {"bur ", "bủ "}, {"er ", "ẻ "}
        };
        for (String[] pair : kept) {
            assertEquals("Valid VN must stay: " + pair[0], pair[1], run(pair[0]));
        }

        // Deterministic ưo completion & escapes.
        assertEquals("ướ ", run("wos "));
        assertEquals("bướ ", run("bwos "));
        assertEquals("bướ ", run("buwos "));
        assertEquals("bướ ", run("buows "));
        assertEquals("bướng ", run("buwosng "));
        assertEquals("this ", run("thiss "));
        assertEquals("does ", run("doess "));
        assertEquals("ăs ", run("awss "));
        assertEquals("ưs ", run("uwss "));
        assertEquals("ươs ", run("uowss "));
        assertEquals("w ", run("ww "));

        // Zero autocorrect: unaccented words stay literal.
        for (String literal : new String[] {"tieng ", "viec ", "tiep ", "viet ", "nguoi ", "Nguyen "}) {
            assertEquals(literal, run(literal));
        }

        // Zero Backspace undo-swap on released words.
        assertEquals("safe", run("safe \b"));
        assertEquals("raw", run("raw \b"));
        assertEquals("email", run("email \b"));
    }

    @Test
    public void telexClustersUndoDelayedDAbbreviationsCapsAndEnglishRecovery() {
        // ươu completion (never after q) and oao modern tone placement.
        assertEquals("rượu ", run("ruwouj "));
        assertEquals("hươu ", run("huwou "));
        assertEquals("bươu ", run("buwou "));
        assertEquals("thưởu ", run("thuowur "));
        assertEquals("ngoáo ", run("ngoaos "));
        assertEquals("khoào ", run("khoaof "));

        // Open uơ only on huơ/khuơ/thuở; coda completes ươ; repeat w undoes cleanly.
        assertEquals("huơ ", run("huow "));
        assertEquals("khuơ ", run("khuow "));
        assertEquals("thuở ", run("thuowr "));
        assertEquals("hương ", run("huowng "));
        assertEquals("khương ", run("khuowng "));
        assertEquals("thương ", run("thuowng "));
        assertEquals("thuow", run("thuoww"));
        assertEquals("huow", run("huoww"));

        // Horn undo on ưu / oă / standalone w, and ươ -> uô swap.
        assertEquals("huuw", run("huwuw"));
        assertEquals("hoanw", run("hoawnw"));
        assertEquals("hoangw", run("hoawngw"));
        assertEquals("wawa ", run("wawa "));
        assertEquals("wow ", run("wow "));
        assertEquals("luôn ", run("luwowno "));
        assertEquals("tiêuw", run("tieeuw"));

        // Delayed đ and delayed đ undo across all rimes.
        assertEquals("đoạt ", run("doatjd "));
        assertEquals("đượm ", run("duwowmjd "));
        assertEquals("điếng ", run("dieengsd "));
        assertEquals("diud", run("ddiud"));
        assertEquals("dyd", run("ddyd"));
        assertEquals("doaid", run("ddoaid"));
        assertEquals("dươmd", run("dduwowmd"));
        assertEquals("daddy ", run("daddy "));

        // Vietnamese vowel-less đ abbreviations and ALL-CAPS Telex syllables.
        assertEquals("đc ", run("ddc "));
        assertEquals("đt ", run("ddt "));
        assertEquals("SĐT ", run("SDDT "));
        assertEquals("HĐND ", run("HDDND "));
        assertEquals("VĐV ", run("VDDV "));
        assertEquals("BĐS ", run("BDDS "));
        assertEquals("BƯƠNG ", run("BUWOWNG "));
        assertEquals("KHUÂNG ", run("KHUAANG "));
        assertEquals("CHUỆCH ", run("CHUEECHJ "));
        assertEquals("KHUỲNH ", run("KHUYNHF "));
        assertEquals("NGUỶU ", run("NGUYUR "));

        // English words and tech acronyms recover all consumed/peeled/doubled keys.
        String[] english = {
            "amazing ", "customized ", "martinez ", "lopez ", "career ", "chorus ",
            "dessert ", "warring ", "cosmos ", "data ", "deep ", "tween ", "sweets ",
            "gems ", "ghost ", "susan ", "bosch ", "afar ", "ajar ", "ajax ", "aws ",
            "disc ", "mics ", "pics ", "tics ", "vics ", "poems ", "tryst ",
            "zest ", "zoo ", "zaps ", "AWS ", "ASL ", "ASUS ", "SATA ", "NGINX ", "SAAS "
        };
        for (String w : english) {
            assertEquals("English/acronym must stay raw: " + w, w, run(w));
        }

        // Real Vietnamese and non-English teencode remain intact.
        assertEquals("buýt ", run("buyst "));
        assertEquals("zui zẻ ", run("zui zer "));
        assertEquals("â ", run("aa "));
        assertEquals("ă ", run("aw "));
    }

    @Test
    public void momentumBackspaceAndSurroundingTextReediting() {
        // Whole-character Backspace (no peel).
        assertTrace("ddawcs\b\b\b", "d", "đ", "đa", "đă", "đăc", "đắc", "đắ", "đ", "");
        assertEquals("", run("aas\b"));
        assertEquals("mộ", run("mootj\b"));

        // No raw-key resurrection, wiped words, or stuck English after Backspace.
        assertEquals("đắc", run("ddawcsz \bs"));
        assertEquals("tiếnk ", run("tieengs\bk "));
        assertEquals("cà", run("cass\bf"));
        assertEquals("à", run("ass\b\bf"));
        assertEquals("bàn", run("bans hangf \b\b\b\b\b\bf"));

        // Mid-word edits preserve suffix and caret position.
        assertMidWord("hoa", "ng", 'f', "hoà", "ng");
        assertMidWord("ba", "n", 's', "bá", "n");
        assertMidWord("thuo", "ng", 'w', "thươ", "ng");
        assertMidWord("hoá", "n", 'z', "hoa", "n");
        assertMidWord("b", "an", 's', "bs", "an");
        assertMidWord("cà", "after", 's', "cá", "after");

        // Repeating a mark key mid-word undoes the mark and types the key at the caret.
        assertMidWord("hoá", "ng", 's', "hoas", "ng");
        assertMidWord("hoà", "ng", 'f', "hoaf", "ng");
        assertMidWord("cả", "m", 'r', "car", "m");
        assertMidWord("hoã", "ng", 'x', "hoax", "ng");
        assertMidWord("hoạ", "ng", 'j', "hoaj", "ng");
        assertMidWord("HOÁ", "NG", 'S', "HOAS", "NG");
        assertMidWord("tiế", "ng", 's', "tiês", "ng");
        assertMidWord("đ", "a", 'd', "dd", "a");
        assertMidWord("Đ", "A", 'D', "DD", "A");
        assertMidWord("đ", "ang", 'd', "dd", "ang");
        assertMidWord("đa", "ng", 'd', "dad", "ng");
        assertMidWord("thâ", "n", 'a', "thaa", "n");
        assertMidWord("khuyê", "n", 'e', "khuyee", "n");
        assertMidWord("cô", "ng", 'o', "coo", "ng");
        assertMidWord("că", "n", 'w', "caw", "n");
        assertMidWord("thươ", "ng", 'w', "thuow", "ng");
        // The mark right of the caret stays: only text left of the caret may change.
        assertMidWord("b", "án", 's', "bs", "án");
        assertMidWord("thư", "ơng", 'w', "thưw", "ơng");
        assertMidWord("ho", "áng", 'z', "hoz", "áng");

        // Re-entry at word end.
        assertMidWord("hoà", "", 's', "hoá", "");
        assertMidWord("thuỷ", "", 's', "thuý", "");

        // Emoji and NFD safety.
        Editor e = new Editor();
        e.text = "🙂cà";
        e.cursor = e.text.length();
        WordComposer c = new WordComposer(new GuardedHost(e));
        e.key(c, '\b'); assertEquals("🙂c", e.text);
        e.key(c, '\b'); assertEquals("🙂", e.text);
        c.close();

        e = new Editor();
        e.text = "ca\u0300";
        e.cursor = e.text.length();
        c = new WordComposer(new GuardedHost(e));
        e.key(c, 's');
        assertEquals("cá", e.text);
        c.close();
    }

    private static void assertMidWord(String before, String after, char key, String expBefore, String expAfter) {
        Editor e = new Editor();
        e.text = before + after;
        e.cursor = before.length();
        WordComposer c = new WordComposer(new GuardedHost(e));
        e.key(c, key);
        assertEquals("Text mismatch for " + before + "|" + after + " + " + key, expBefore + expAfter, e.text);
        assertEquals("Caret mismatch for " + before + "|" + after + " + " + key, expBefore.length(), e.cursor);
        c.close();
    }

    @Test
    public void randomizedMomentumFuzzInvariants() {
        final char[] alphabet = (
            "abcdeghiklmnopqrstuvxyz" +
            "aeiouysfrxjwzdd" +
            "AEIOU" +
            "   .,"
        ).toCharArray();
        final String prefix = "🙂 ";
        final String suffix = " 🎉";
        Random rng = new Random(20261130L);

        for (int seq = 0; seq < 5000; seq++) {
            Editor e = new Editor();
            e.text = prefix + suffix;
            e.cursor = prefix.length();
            WordComposer c = new WordComposer(new GuardedHost(e));
            int steps = 8 + rng.nextInt(24);
            for (int step = 0; step < steps; step++) {
                int roll = rng.nextInt(100);
                if (roll < 18) {
                    // Backspace burst (only inside editable region, never eating prefix)
                    if (e.cursor > prefix.length()) {
                        int beforeGraphemes = graphemeCount(e.text);
                        e.key(c, '\b');
                        int afterGraphemes = graphemeCount(e.text);
                        assertTrue("Backspace must decrease grapheme count by 1 (seq=" + seq + " step=" + step + ")",
                            afterGraphemes == beforeGraphemes - 1);
                    }
                } else if (roll < 24) {
                    // Random caret jump inside editable region
                    int lo = prefix.length();
                    int hi = e.text.length() - suffix.length();
                    if (hi > lo) {
                        int pos = lo + rng.nextInt(hi - lo + 1);
                        // Avoid splitting a surrogate pair
                        if (pos < e.text.length() && Character.isLowSurrogate(e.text.charAt(pos))) pos--;
                        e.move(c, Math.max(lo, pos));
                    }
                } else if (roll < 28) {
                    // Session restart
                    c.close();
                    c = new WordComposer(new GuardedHost(e));
                } else {
                    char ch = alphabet[rng.nextInt(alphabet.length)];
                    e.key(c, ch);
                }

                assertTrue("Prefix corrupted (seq=" + seq + "): " + e.text, e.text.startsWith(prefix));
                assertTrue("Suffix corrupted (seq=" + seq + "): " + e.text, e.text.endsWith(suffix));
                assertEquals("NUL character in editor (seq=" + seq + ")", -1, e.text.indexOf('\0'));
                assertTrue("Cursor out of bounds (seq=" + seq + ")",
                    e.cursor >= prefix.length() && e.cursor <= e.text.length() - suffix.length());
            }
            c.close();
        }
    }
}
