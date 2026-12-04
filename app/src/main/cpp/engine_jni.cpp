// JNI adapter for the pinned GPL-3.0 Vikey engine + Laban-style Vietnamese candidate lookup.
#include "AutoSwitchData.h"
#include "Driver.h"
#include <algorithm>
#include <atomic>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

int vLanguage=1, vSwitchKeyStatus=0, vCheckSpelling=1, vUseModernOrthography=1,
    vRestoreIfWrongSpelling=1, vFixRecommendBrowser=1, vUseSmartSwitchKey=1,
    vOtherLanguage=1, vAutoSwitchByTyping=1;
static std::unique_ptr<VikeyDriver> driver;

// ---- Vietnamese candidate index built lazily from pinned AutoSwitchData.h (8,143 syllables) ----

struct VnEntry {
    std::string base;      // accent-folded lowercase ASCII (e.g. "tieng", "duoc")
    std::u16string word;   // rendered lowercase Unicode NFC (e.g. u"tiếng", u"được")
    int score;
};

static std::vector<VnEntry> vnIndex;
static std::atomic<bool> vnIndexBuilt{false};
static std::mutex engineMutex;

static char16_t toLowerVi(char16_t c) {
    if (c >= u'A' && c <= u'Z') return static_cast<char16_t>(c + 32);
    if (c == 0x0110) return 0x0111; // Đ -> đ
    if (c >= 0x00C0 && c <= 0x00DE && c != 0x00D7) return static_cast<char16_t>(c + 32);
    if (c == 0x0102) return 0x0103; // Ă -> ă
    if (c == 0x0128) return 0x0129; // Ĩ -> ĩ
    if (c == 0x0168) return 0x0169; // Ũ -> ũ
    if (c == 0x01A0) return 0x01A1; // Ơ -> ơ
    if (c == 0x01AF) return 0x01B0; // Ư -> ư
    if (c >= 0x1EA0 && c <= 0x1EF8 && (c & 1) == 0) return static_cast<char16_t>(c + 1);
    return c;
}

static char foldBaseChar(char16_t c) {
    c = toLowerVi(c);
    if (c >= u'a' && c <= u'z') return static_cast<char>(c);
    switch (c) {
        case 0x0111: return 'd'; // đ
        case 0x00E0: case 0x00E1: case 0x00E2: case 0x00E3: case 0x0103:
        case 0x1EA1: case 0x1EA3: case 0x1EA5: case 0x1EA7: case 0x1EA9: case 0x1EAB: case 0x1EAD:
        case 0x1EAF: case 0x1EB1: case 0x1EB3: case 0x1EB5: case 0x1EB7:
            return 'a';
        case 0x00E8: case 0x00E9: case 0x00EA:
        case 0x1EB9: case 0x1EBB: case 0x1EBD: case 0x1EBF: case 0x1EC1: case 0x1EC3: case 0x1EC5: case 0x1EC7:
            return 'e';
        case 0x00EC: case 0x00ED: case 0x0129: case 0x1EC9: case 0x1ECB:
            return 'i';
        case 0x00F2: case 0x00F3: case 0x00F4: case 0x00F5: case 0x01A1:
        case 0x1ECD: case 0x1ECF: case 0x1ED1: case 0x1ED3: case 0x1ED5: case 0x1ED7: case 0x1ED9:
        case 0x1EDB: case 0x1EDD: case 0x1EDF: case 0x1EE1: case 0x1EE3:
            return 'o';
        case 0x00F9: case 0x00FA: case 0x0169: case 0x01B0:
        case 0x1EE5: case 0x1EE7: case 0x1EE9: case 0x1EEB: case 0x1EED: case 0x1EEF: case 0x1EF1:
            return 'u';
        case 0x00FD: case 0x1EF3: case 0x1EF5: case 0x1EF7: case 0x1EF9:
            return 'y';
        default: return 0;
    }
}

static bool foldWord(const std::u16string& s, std::string& out) {
    out.clear();
    out.reserve(s.size());
    for (char16_t c : s) {
        char b = foldBaseChar(c);
        if (!b) return false;
        out.push_back(b);
    }
    return !out.empty();
}

static bool hasTripleRepeat(const std::string& s) {
    for (size_t i = 2; i < s.size(); i++) {
        if (s[i] == s[i - 1] && s[i] == s[i - 2]) return true;
    }
    return false;
}

static void ensureVnIndex() {
    if (vnIndexBuilt.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(engineMutex);
    if (vnIndexBuilt.load(std::memory_order_relaxed)) return;
    if (!driver) driver = std::make_unique<VikeyDriver>();
    vnIndex.reserve(kAutoSwitchVnCount);
    Uint16 rendered[MAX_BUFF];
    int renderedLen = 0;
    for (int i = 0; i < kAutoSwitchVnCount; i++) {
        const char* telex = kAutoSwitchVnWords + kAutoSwitchVnOffsets[i];
        int score = kAutoSwitchVnScores[i];
        int s = vAutoSwitchWordScore(1, telex, rendered, &renderedLen);
        if (s == -128 || renderedLen <= 0) continue;
        std::u16string word;
        word.reserve(renderedLen);
        for (int k = 0; k < renderedLen; k++) word.push_back(toLowerVi(static_cast<char16_t>(rendered[k])));
        std::string base;
        if (!foldWord(word, base) || hasTripleRepeat(base)) continue;
        vnIndex.push_back(VnEntry{std::move(base), std::move(word), score});
    }
    std::sort(vnIndex.begin(), vnIndex.end(), [](const VnEntry& a, const VnEntry& b) {
        if (a.base != b.base) return a.base < b.base;
        if (a.word != b.word) return a.word < b.word;
        return a.score > b.score;
    });
    // Deduplicate identical rendered forms keeping the highest frequency score.
    std::vector<VnEntry> dedup;
    dedup.reserve(vnIndex.size());
    for (auto& e : vnIndex) {
        if (!dedup.empty() && dedup.back().base == e.base && dedup.back().word == e.word) continue;
        dedup.push_back(std::move(e));
    }
    vnIndex.swap(dedup);
    vnIndexBuilt.store(true, std::memory_order_release);
}

static char16_t stripToneVi(char16_t c) {
    c = toLowerVi(c);
    switch (c) {
        case 0x00E0: case 0x00E1: case 0x00E3: case 0x1EA1: case 0x1EA3: return u'a';
        case 0x1EA5: case 0x1EA7: case 0x1EA9: case 0x1EAB: case 0x1EAD: return 0x00E2; // â
        case 0x1EAF: case 0x1EB1: case 0x1EB3: case 0x1EB5: case 0x1EB7: return 0x0103; // ă
        case 0x00E8: case 0x00E9: case 0x1EB9: case 0x1EBB: case 0x1EBD: return u'e';
        case 0x1EBF: case 0x1EC1: case 0x1EC3: case 0x1EC5: case 0x1EC7: return 0x00EA; // ê
        case 0x00EC: case 0x00ED: case 0x0129: case 0x1EC9: case 0x1ECB: return u'i';
        case 0x00F2: case 0x00F3: case 0x00F5: case 0x1ECD: case 0x1ECF: return u'o';
        case 0x1ED1: case 0x1ED3: case 0x1ED5: case 0x1ED7: case 0x1ED9: return 0x00F4; // ô
        case 0x1EDB: case 0x1EDD: case 0x1EDF: case 0x1EE1: case 0x1EE3: return 0x01A1; // ơ
        case 0x00F9: case 0x00FA: case 0x0169: case 0x1EE5: case 0x1EE7: return u'u';
        case 0x1EE9: case 0x1EEB: case 0x1EED: case 0x1EEF: case 0x1EF1: return 0x01B0; // ư
        case 0x00FD: case 0x1EF3: case 0x1EF5: case 0x1EF7: case 0x1EF9: return u'y';
        default: return c;
    }
}

static bool sameShapePrefix(const std::u16string& word, const std::u16string& prefix) {
    if (word.size() < prefix.size()) return false;
    for (size_t i = 0; i < prefix.size(); i++) {
        if (stripToneVi(word[i]) != stripToneVi(prefix[i])) return false;
    }
    return true;
}

static bool startsWith(const std::string& value, const std::string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

static bool startsWith16(const std::u16string& value, const std::u16string& prefix) {
    return value.size() >= prefix.size() && value.compare(0, prefix.size(), prefix) == 0;
}

static bool keyFor(jchar c, Uint16& key, bool& shift) {
    static const Uint16 letters[]={KEY_A,KEY_B,KEY_C,KEY_D,KEY_E,KEY_F,KEY_G,KEY_H,KEY_I,KEY_J,KEY_K,KEY_L,KEY_M,KEY_N,KEY_O,KEY_P,KEY_Q,KEY_R,KEY_S,KEY_T,KEY_U,KEY_V,KEY_W,KEY_X,KEY_Y,KEY_Z};
    shift=c>='A'&&c<='Z';
    if (shift) c+=32;
    if (c>='a'&&c<='z') { key=letters[c-'a']; return true; }
    static const Uint16 digits[]={KEY_0,KEY_1,KEY_2,KEY_3,KEY_4,KEY_5,KEY_6,KEY_7,KEY_8,KEY_9};
    if (c>='0'&&c<='9') { key=digits[c-'0'];return true; }
    switch(c) {
        case ' ':key=KEY_SPACE;return true;
        case '\n':key=KEY_RETURN;return true;
        case '\b':key=KEY_DELETE;return true;
        case '.':key=KEY_DOT;return true;
        case ',':key=KEY_COMMA;return true;
    }
    // Map US punctuation to its physical key and shift flag. Payload characters are authoritative.
    switch(c) {
        case '`':case '~':key=KEY_BACKQUOTE;shift=c=='~';return true;
        case '-':case '_':key=KEY_MINUS;shift=c=='_';return true;
        case '=':case '+':key=KEY_EQUALS;shift=c=='+';return true;
        case '[':case '{':key=KEY_LEFT_BRACKET;shift=c=='{';return true;
        case ']':case '}':key=KEY_RIGHT_BRACKET;shift=c=='}';return true;
        case '\\':case '|':key=KEY_BACK_SLASH;shift=c=='|';return true;
        case ';':case ':':key=KEY_SEMICOLON;shift=c==':';return true;
        case '\'':case '"':key=KEY_QUOTE;shift=c=='"';return true;
        case '/':case '?':key=KEY_SLASH;shift=c=='?';return true;
        case '<':key=KEY_COMMA;shift=true;return true;
        case '>':key=KEY_DOT;shift=true;return true;
    }
    static const char shiftedDigits[]= ")!@#$%^&*(";
    for (int i=0;i<10;i++) if(c==shiftedDigits[i]) {key=digits[i];shift=true;return true;}
    return false;
}

extern "C" JNIEXPORT void JNICALL Java_com_ez_gboardw_engine_NativeEngine_resetNative(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> lock(engineMutex);
    if (!driver) driver=std::make_unique<VikeyDriver>();
    driver->autoSwitch=true;
    driver->pauseAfterManual=0;
    vRestoreIfWrongSpelling=1;
    vLanguage=1;
    vSetCheckSpelling();
    driver->resetContext();
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_ez_gboardw_engine_NativeEngine_importWordNative(JNIEnv* env, jclass, jstring word) {
    std::lock_guard<std::mutex> lock(engineMutex);
    if (!driver) driver = std::make_unique<VikeyDriver>();
    if (!word) return JNI_FALSE;
    jsize len = env->GetStringLength(word);
    if (len <= 0 || len >= MAX_BUFF) return JNI_FALSE;
    const jchar* chars = env->GetStringChars(word, nullptr);
    if (!chars) return JNI_FALSE;
    bool ok = vImportVisibleWord(reinterpret_cast<const Uint16*>(chars), static_cast<int>(len));
    env->ReleaseStringChars(word, chars);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ez_gboardw_engine_NativeEngine_pressNative(JNIEnv* env,jclass,jchar c) {
    std::lock_guard<std::mutex> lock(engineMutex);
    Uint16 key; bool shift;
    if (!driver || !keyFor(c,key,shift)) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Unsupported engine input");
        return nullptr;
    }
    VKEdit edit=driver->press(key,shift,0);
    if (edit.deleteCount<0 || edit.deleteCount>65535) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Invalid native delete count");
        return nullptr;
    }
    std::u16string packed;
    packed.push_back(static_cast<char16_t>(edit.deleteCount));
    packed+=edit.text;
    return env->NewString(reinterpret_cast<const jchar*>(packed.data()),static_cast<jsize>(packed.size()));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ez_gboardw_engine_NativeEngine_suggestNative(
    JNIEnv* env, jclass, jstring currentWord, jint maxResults) {
    if (!currentWord || maxResults <= 0) return env->NewString(nullptr, 0);
    jsize len = env->GetStringLength(currentWord);
    if (len <= 0 || len >= MAX_BUFF) return env->NewString(nullptr, 0);
    const jchar* chars = env->GetStringChars(currentWord, nullptr);
    if (!chars) return env->NewString(nullptr, 0);
    std::u16string lower;
    lower.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; i++) lower.push_back(toLowerVi(static_cast<char16_t>(chars[i])));
    env->ReleaseStringChars(currentWord, chars);

    std::string base;
    if (!foldWord(lower, base)) return env->NewString(nullptr, 0);

    ensureVnIndex();
    auto it = std::lower_bound(vnIndex.begin(), vnIndex.end(), base,
        [](const VnEntry& e, const std::string& p) { return e.base < p; });

    int limit = maxResults > 16 ? 16 : static_cast<int>(maxResults);
    struct Scored { const VnEntry* entry; int rank; };
    std::vector<Scored> best;
    best.reserve(static_cast<size_t>(limit) + 1);

    bool hasAccent = false;
    for (size_t i = 0; i < lower.size(); i++) {
        if (lower[i] != static_cast<char16_t>(base[i])) { hasAccent = true; break; }
    }

    for (; it != vnIndex.end() && startsWith(it->base, base); ++it) {
        int rank = it->score;
        bool exactBase = it->base.size() == base.size();
        bool exactWord = exactBase && it->word == lower;
        bool accentedPrefix = hasAccent && startsWith16(it->word, lower);
        bool shapeMatch = hasAccent && sameShapePrefix(it->word, lower);
        if (exactWord) {
            // Keep exact typed valid Vietnamese word in the list, slightly behind stronger diacritic variants if unaccented.
            rank += hasAccent ? 200 : 120;
        } else if (accentedPrefix) {
            // Completions preserving accents the user explicitly typed (e.g. đư -> được, đường, đưa).
            rank += 165;
        } else if (exactBase && (!hasAccent || shapeMatch)) {
            // Diacritic/tone variants (e.g. viet -> việt, viết; bàn -> bạn, bản, bán).
            rank += 150;
        } else if (exactBase) {
            // Exact base length with different vowel/consonant shape (e.g. bàn -> bận, bắn).
            rank += 95;
        } else if (!hasAccent) {
            // Unaccented prefix completions (e.g. ch -> cho, chỉ, chưa; nguo -> người, nguồn).
            int extra = static_cast<int>(it->base.size() - base.size());
            rank += 40 - extra * 3;
        } else if (shapeMatch) {
            // Longer completion matching vowel/đ shape (e.g. đứ -> đứng).
            rank += 110;
        } else {
            // User typed explicit accents that disagree with this longer completion: deprioritize.
            rank -= 30;
        }

        if (static_cast<int>(best.size()) == limit && rank <= best.back().rank) continue;
        Scored cand{&(*it), rank};
        auto pos = std::upper_bound(best.begin(), best.end(), cand,
            [](const Scored& a, const Scored& b) { return a.rank > b.rank; });
        best.insert(pos, cand);
        if (static_cast<int>(best.size()) > limit) best.pop_back();
    }

    std::u16string joined;
    for (size_t i = 0; i < best.size(); i++) {
        if (i > 0) joined.push_back(u'\n');
        joined += best[i].entry->word;
    }
    return env->NewString(reinterpret_cast<const jchar*>(joined.data()), static_cast<jsize>(joined.size()));
}
