// JNI adapter for the pinned GPL-3.0 Vikey engine + zero-lock build-time Vietnamese lookup.
// Unity-include Engine.cpp so AutoSwitchData.h static tables exist once inside libvikey.so (~100 KB saved).
// suggestNative and nextWordsNative read ONLY immutable .rodata tables from vn_tables_gen.h:
// 0 mutexes, 0 heap index, 0 cold startup cost, 0% chance of mutating live Vikey typing state.
#include "Engine.cpp"
#include "Driver.h"
#include "vn_tables_gen.h"
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

int vLanguage=1, vSwitchKeyStatus=0, vCheckSpelling=1, vUseModernOrthography=1,
    vRestoreIfWrongSpelling=1, vFixRecommendBrowser=1, vUseSmartSwitchKey=1,
    vOtherLanguage=1, vAutoSwitchByTyping=1;
static std::unique_ptr<VikeyDriver> driver;
static std::mutex engineMutex;

// ---- Zero-lock immutable table helpers ----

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
        case 0x0111: return 'd';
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

static char16_t stripToneVi(char16_t c) {
    c = toLowerVi(c);
    switch (c) {
        case 0x00E0: case 0x00E1: case 0x00E3: case 0x1EA1: case 0x1EA3: return u'a';
        case 0x1EA5: case 0x1EA7: case 0x1EA9: case 0x1EAB: case 0x1EAD: return 0x00E2;
        case 0x1EAF: case 0x1EB1: case 0x1EB3: case 0x1EB5: case 0x1EB7: return 0x0103;
        case 0x00E8: case 0x00E9: case 0x1EB9: case 0x1EBB: case 0x1EBD: return u'e';
        case 0x1EBF: case 0x1EC1: case 0x1EC3: case 0x1EC5: case 0x1EC7: return 0x00EA;
        case 0x00EC: case 0x00ED: case 0x0129: case 0x1EC9: case 0x1ECB: return u'i';
        case 0x00F2: case 0x00F3: case 0x00F5: case 0x1ECD: case 0x1ECF: return u'o';
        case 0x1ED1: case 0x1ED3: case 0x1ED5: case 0x1ED7: case 0x1ED9: return 0x00F4;
        case 0x1EDB: case 0x1EDD: case 0x1EDF: case 0x1EE1: case 0x1EE3: return 0x01A1;
        case 0x00F9: case 0x00FA: case 0x0169: case 0x1EE5: case 0x1EE7: return u'u';
        case 0x1EE9: case 0x1EEB: case 0x1EED: case 0x1EEF: case 0x1EF1: return 0x01B0;
        case 0x00FD: case 0x1EF3: case 0x1EF5: case 0x1EF7: case 0x1EF9: return u'y';
        default: return c;
    }
}

static uint8_t toneOfCharVi(char16_t c) {
    c = toLowerVi(c);
    switch (c) {
        case 0x00E1: case 0x1EA5: case 0x1EAF: case 0x00E9: case 0x1EBF:
        case 0x00ED: case 0x00F3: case 0x1ED1: case 0x1EDB: case 0x00FA:
        case 0x1EE9: case 0x00FD:
            return 1;
        case 0x00E0: case 0x1EA7: case 0x1EB1: case 0x00E8: case 0x1EC1:
        case 0x00EC: case 0x00F2: case 0x1ED3: case 0x1EDD: case 0x00F9:
        case 0x1EEB: case 0x1EF3:
            return 2;
        case 0x1EA3: case 0x1EA9: case 0x1EB3: case 0x1EBB: case 0x1EC3:
        case 0x1EC9: case 0x1ECF: case 0x1ED5: case 0x1EDF: case 0x1EE7:
        case 0x1EED: case 0x1EF7:
            return 3;
        case 0x00E3: case 0x1EAB: case 0x1EB5: case 0x1EBD: case 0x1EC5:
        case 0x0129: case 0x00F5: case 0x1ED7: case 0x1EE1: case 0x0169:
        case 0x1EEF: case 0x1EF9:
            return 4;
        case 0x1EA1: case 0x1EAD: case 0x1EB7: case 0x1EB9: case 0x1EC7:
        case 0x1ECB: case 0x1ECD: case 0x1ED9: case 0x1EE3: case 0x1EE5:
        case 0x1EF1: case 0x1EF5:
            return 5;
        default:
            return 0;
    }
}

static uint8_t toneOfWordVi(const char16_t* s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        uint8_t t = toneOfCharVi(s[i]);
        if (t != 0) return t;
    }
    return 0;
}

static bool hasExplicitShapeChar(char16_t c) {
    char16_t s = stripToneVi(c);
    return s == 0x0111 || s == 0x00E2 || s == 0x0103 || s == 0x00EA
        || s == 0x00F4 || s == 0x01A1 || s == 0x01B0;
}

static bool hasAnyExplicitShape(const char16_t* s, size_t len) {
    for (size_t i = 0; i < len; i++) {
        if (hasExplicitShapeChar(s[i])) return true;
    }
    return false;
}

static uint8_t telexToneOfChar(char c) {
    switch (c) {
        case 's': return 1;
        case 'f': return 2;
        case 'r': return 3;
        case 'x': return 4;
        case 'j': return 5;
        default: return 0;
    }
}

static bool foldWord(const char16_t* s, size_t len, std::string& out) {
    out.clear();
    out.reserve(len);
    for (size_t i = 0; i < len; i++) {
        char b = foldBaseChar(s[i]);
        if (!b) return false;
        out.push_back(b);
    }
    return !out.empty();
}

static inline int compareSlice(const char* a, size_t aLen, const char* b, size_t bLen) {
    size_t minLen = aLen < bLen ? aLen : bLen;
    int c = minLen > 0 ? std::memcmp(a, b, minLen) : 0;
    if (c != 0) return c;
    return aLen < bLen ? -1 : (aLen > bLen ? 1 : 0);
}

static int lowerBoundBase(const char* key, size_t keyLen) {
    int lo = 0, hi = static_cast<int>(kVnBaseCount);
    while (lo < hi) {
        int mid = (lo + hi) >> 1;
        const char* p = kVnBaseChars + kVnBaseCharOff[mid];
        size_t len = kVnBaseCharOff[mid + 1] - kVnBaseCharOff[mid];
        if (compareSlice(p, len, key, keyLen) < 0) lo = mid + 1;
        else hi = mid;
    }
    return lo;
}

static int findExactBase(const char* key, size_t keyLen) {
    int idx = lowerBoundBase(key, keyLen);
    if (idx >= static_cast<int>(kVnBaseCount)) return -1;
    const char* p = kVnBaseChars + kVnBaseCharOff[idx];
    size_t len = kVnBaseCharOff[idx + 1] - kVnBaseCharOff[idx];
    return (len == keyLen && std::memcmp(p, key, keyLen) == 0) ? idx : -1;
}

static int findBaseOfWord(uint16_t wordId) {
    int lo = 0, hi = static_cast<int>(kVnBaseCount) - 1;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        if (wordId < kVnBaseWordOff[mid]) hi = mid - 1;
        else if (wordId >= kVnBaseWordOff[mid + 1]) lo = mid + 1;
        else return mid;
    }
    return -1;
}

static int findTelexAlias(const char* key, size_t keyLen) {
    int lo = 0, hi = static_cast<int>(kVnAliasCount) - 1;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        const char* p = kVnAliasChars + kVnAliasCharOff[mid];
        size_t len = kVnAliasCharOff[mid + 1] - kVnAliasCharOff[mid];
        int cmp = compareSlice(p, len, key, keyLen);
        if (cmp == 0) return static_cast<int>(kVnAliasWordId[mid]);
        if (cmp < 0) lo = mid + 1;
        else hi = mid - 1;
    }
    return -1;
}

static inline const uint8_t* wordBytes(int baseIdx, uint16_t wordId, size_t& outLen) {
    outLen = static_cast<size_t>(kVnBaseCharOff[baseIdx + 1] - kVnBaseCharOff[baseIdx]);
    size_t off = static_cast<size_t>(kVnBaseWordCharOff[baseIdx])
        + static_cast<size_t>(wordId - kVnBaseWordOff[baseIdx]) * outLen;
    return kVnWordChars + off;
}

static bool wordEquals16(const uint8_t* wb, size_t wLen, const char16_t* q, size_t qLen) {
    if (wLen != qLen) return false;
    for (size_t i = 0; i < wLen; i++) {
        if (kVnPalette[wb[i]] != q[i]) return false;
    }
    return true;
}

static bool wordStartsWith16(const uint8_t* wb, size_t wLen, const char16_t* q, size_t qLen) {
    if (wLen < qLen) return false;
    for (size_t i = 0; i < qLen; i++) {
        if (kVnPalette[wb[i]] != q[i]) return false;
    }
    return true;
}

static bool wordExplicitShapeCompat(const uint8_t* wb, size_t wLen, const char16_t* q, size_t qLen) {
    if (wLen < qLen) return false;
    for (size_t i = 0; i < qLen; i++) {
        char16_t qs = stripToneVi(q[i]);
        if (hasExplicitShapeChar(qs) && kVnPaletteNoTone[wb[i]] != qs) return false;
    }
    return true;
}

static bool wordSameShapePrefix(const uint8_t* wb, size_t wLen, const char16_t* q, size_t qLen) {
    if (wLen < qLen) return false;
    for (size_t i = 0; i < qLen; i++) {
        if (kVnPaletteNoTone[wb[i]] != stripToneVi(q[i])) return false;
    }
    return true;
}

static void appendWord16(std::u16string& dst, int baseIdx, uint16_t wordId) {
    size_t wLen = 0;
    const uint8_t* wb = wordBytes(baseIdx, wordId, wLen);
    for (size_t i = 0; i < wLen; i++) {
        dst.push_back(kVnPalette[wb[i]]);
    }
}

struct ScoredCandidate {
    uint16_t wordId;
    uint16_t baseId;
    int rank;
};

static void insertScored(ScoredCandidate* best, int& count, int limit, uint16_t wordId, uint16_t baseId, int rank) {
    for (int i = 0; i < count; i++) {
        if (best[i].wordId == wordId) {
            if (rank > best[i].rank) {
                best[i].rank = rank;
                while (i > 0 && best[i].rank > best[i - 1].rank) {
                    std::swap(best[i], best[i - 1]);
                    i--;
                }
            }
            return;
        }
    }
    if (count == limit && rank <= best[count - 1].rank) return;
    int pos = count < limit ? count++ : limit - 1;
    best[pos] = ScoredCandidate{wordId, baseId, rank};
    while (pos > 0 && best[pos].rank > best[pos - 1].rank) {
        std::swap(best[pos], best[pos - 1]);
        pos--;
    }
}

// Strict 5-tier scoring for exact-folded-base matches.
// Tier 1 (5000+): Credible exact accented words (score >= 0) on direct queries (NEVER displaced!).
// Tier 2 (4000-4400): Exact base forms preserving explicit shape & typed tone (score >= 0 gated for tone boost).
// Unaccented exact base (3800-3950): frequency-ranked accented variants for ASCII queries.
static int scoreExactBaseCandidate(
    int baseIdx,
    uint16_t wordId,
    const char16_t* query,
    size_t queryLen,
    bool hasAccent,
    bool hasExplicitShape,
    uint8_t targetTone,
    bool allowExactTier1
) {
    int score = static_cast<int>(kVnWordScore[wordId]);
    uint8_t wTone = kVnWordTone[wordId];
    size_t wLen = 0;
    const uint8_t* wb = wordBytes(baseIdx, wordId, wLen);

    if (wordEquals16(wb, wLen, query, queryLen)) {
        if (hasAccent && score >= 0) {
            return (allowExactTier1 ? 5000 : 4400) + score;
        }
        if (!hasAccent) {
            return 3820 + score;
        }
        // Low-credibility exact match (score < 0, e.g. tiêng = -9 on recovery) falls through below Tier 2.
        return 3900 + score;
    }

    bool credible = score >= 0;
    bool toneMatches = targetTone != 0 && wTone == targetTone;
    if (hasExplicitShape) {
        bool compat = wordExplicitShapeCompat(wb, wLen, query, queryLen);
        int rank = (compat ? 4200 : 3600) + score;
        if (compat && wTone != targetTone) rank = 4000 + score;
        if (toneMatches && credible) rank += 90;
        else if (targetTone != 0 && wTone == 0 && !compat) rank -= 10;
        return rank;
    }
    if (hasAccent) {
        // Tone-bearing plain vowel (e.g. viẹt, tiéng, duọc, nguòi, khòng, chuyén, muón, biẹt, truòng, thùc).
        int rank = 4100 + score;
        if (toneMatches && credible) {
            rank += 65;
            if (wordSameShapePrefix(wb, wLen, query, queryLen)) rank += 12;
        }
        return rank;
    }
    // Plain ASCII exact base (e.g. viet, duoc, khong, ban, muon, nguoi).
    int rank = 3850 + score;
    if (toneMatches && credible) rank += 65;
    return rank;
}

static void collectExactBaseMatches(
    const std::string& targetBase,
    const char16_t* targetLower,
    size_t targetLen,
    uint8_t targetTone,
    int tierOffset,
    bool allowExactTier1,
    ScoredCandidate* best,
    int& count,
    int limit
) {
    int b = findExactBase(targetBase.data(), targetBase.size());
    if (b < 0) return;
    bool hasAccent = false;
    for (size_t i = 0; i < targetLen && i < targetBase.size(); i++) {
        if (targetLower[i] != static_cast<char16_t>(targetBase[i])) { hasAccent = true; break; }
    }
    bool hasExpShape = hasAccent && hasAnyExplicitShape(targetLower, targetLen);
    uint16_t wEnd = kVnBaseWordOff[b + 1];
    for (uint16_t w = kVnBaseWordOff[b]; w < wEnd; w++) {
        int rank = scoreExactBaseCandidate(b, w, targetLower, targetLen, hasAccent, hasExpShape,
                                           targetTone, allowExactTier1) + tierOffset;
        insertScored(best, count, limit, w, static_cast<uint16_t>(b), rank);
    }
}

// Stateless pure Telex decoder fallback (zero locks, zero Vikey state).
// Only triggers when at least one explicit Telex modifier is consumed, so ordinary
// prefixes like "muo", "truo", "nhie", "chie" are NEVER altered.
static bool decodePureTelex(
    const std::string& raw,
    std::string& outBase,
    std::u16string& outShape,
    uint8_t& outTone
) {
    outBase.clear();
    outShape.clear();
    outTone = 0;
    bool consumed = false;
    bool sawVowel = false;

    auto isVowelChar = [](char c) {
        return c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y';
    };

    for (size_t i = 0; i < raw.size(); i++) {
        char c = raw[i];
        // Leading or delayed dd -> đ
        if (c == 'd' && !outBase.empty() && outBase[0] == 'd' && outShape[0] == u'd') {
            outShape[0] = 0x0111;
            consumed = true;
            continue;
        }
        // Tone keys (s/f/r/x/j) after a vowel (none of s/f/r/x/j are valid Vietnamese codas)
        if (sawVowel) {
            uint8_t t = telexToneOfChar(c);
            if (t != 0) {
                if (outTone == 0) {
                    outTone = t;
                    consumed = true;
                    continue;
                }
                return false;
            }
            if (c == 'z') {
                consumed = true;
                continue;
            }
        }
        // Horn / breve 'w'
        if (c == 'w') {
            bool applied = false;
            // Check uo -> ươ
            if (outBase.size() >= 2 && outBase[outBase.size() - 2] == 'u' && outBase.back() == 'o') {
                outShape[outShape.size() - 2] = 0x01B0;
                outShape.back() = 0x01A1;
                applied = true;
            } else {
                // Modify most recent a/o/u vowel (even across consonant coda)
                for (int j = static_cast<int>(outBase.size()) - 1; j >= 0; j--) {
                    char bc = outBase[j];
                    if (bc == 'a' && outShape[j] == u'a') { outShape[j] = 0x0103; applied = true; break; }
                    if (bc == 'o' && outShape[j] == u'o') {
                        outShape[j] = 0x01A1;
                        if (j > 0 && outBase[j - 1] == 'u' && outShape[j - 1] == u'u') {
                            outShape[j - 1] = 0x01B0;
                        }
                        applied = true;
                        break;
                    }
                    if (bc == 'u' && outShape[j] == u'u') { outShape[j] = 0x01B0; applied = true; break; }
                }
            }
            if (!applied) {
                // Shorthand 'w' -> 'ư' (e.g. bwosng -> bướng)
                outBase.push_back('u');
                outShape.push_back(0x01B0);
                sawVowel = true;
            }
            consumed = true;
            continue;
        }
        // Circumflex doubled vowels aa/ee/oo (adjacent or delayed after coda)
        if ((c == 'a' || c == 'e' || c == 'o') && sawVowel) {
            bool applied = false;
            for (int j = static_cast<int>(outBase.size()) - 1; j >= 0; j--) {
                if (outBase[j] == c && outShape[j] == static_cast<char16_t>(c)) {
                    // Only combine if adjacent or separated by coda consonant (not another vowel)
                    bool validGap = (j == static_cast<int>(outBase.size()) - 1);
                    if (!validGap) {
                        validGap = true;
                        for (size_t k = static_cast<size_t>(j) + 1; k < outBase.size(); k++) {
                            if (isVowelChar(outBase[k])) { validGap = false; break; }
                        }
                    }
                    if (validGap) {
                        outShape[j] = (c == 'a') ? 0x00E2 : (c == 'e' ? 0x00EA : 0x00F4);
                        applied = true;
                        break;
                    }
                }
            }
            if (applied) {
                consumed = true;
                continue;
            }
        }
        // 'o' immediately after 'ư' becomes 'ơ' (e.g. b + w -> bư + o -> bươ)
        if (c == 'o' && !outShape.empty() && outShape.back() == 0x01B0) {
            outBase.push_back('o');
            outShape.push_back(0x01A1);
            sawVowel = true;
            continue;
        }
        outBase.push_back(c);
        outShape.push_back(static_cast<char16_t>(c));
        if (isVowelChar(c)) sawVowel = true;
    }
    return consumed && !outBase.empty();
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
    for (int idx=0;idx<10;idx++) if(c==shiftedDigits[idx]) {key=digits[idx];shift=true;return true;}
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
    char16_t lowerBuf[MAX_BUFF];
    size_t qLen = static_cast<size_t>(len);
    for (size_t idx = 0; idx < qLen; idx++) lowerBuf[idx] = toLowerVi(static_cast<char16_t>(chars[idx]));
    env->ReleaseStringChars(currentWord, chars);

    std::string base;
    if (!foldWord(lowerBuf, qLen, base)) return env->NewString(nullptr, 0);

    int limit = maxResults > 16 ? 16 : static_cast<int>(maxResults);
    ScoredCandidate best[16];
    int count = 0;

    bool hasAccent = false;
    for (size_t idx = 0; idx < qLen; idx++) {
        if (lowerBuf[idx] != static_cast<char16_t>(base[idx])) { hasAccent = true; break; }
    }
    bool hasExplicitShape = hasAccent && hasAnyExplicitShape(lowerBuf, qLen);
    uint8_t typedTone = hasAccent ? toneOfWordVi(lowerBuf, qLen) : 0;

    // Tiers 1, 2, 3: Exact-base matches and forward folded-prefix completions over immutable kVnBases.
    int startBase = lowerBoundBase(base.data(), base.size());
    bool hasExactBase = false;
    for (int b = startBase; b < static_cast<int>(kVnBaseCount); b++) {
        const char* bp = kVnBaseChars + kVnBaseCharOff[b];
        size_t bLen = kVnBaseCharOff[b + 1] - kVnBaseCharOff[b];
        if (bLen < base.size() || std::memcmp(bp, base.data(), base.size()) != 0) break;

        bool exactBase = (bLen == base.size());
        if (exactBase) hasExactBase = true;
        int extra = static_cast<int>(bLen - base.size());
        uint16_t wEnd = kVnBaseWordOff[b + 1];
        for (uint16_t w = kVnBaseWordOff[b]; w < wEnd; w++) {
            int rank;
            if (exactBase) {
                rank = scoreExactBaseCandidate(b, w, lowerBuf, qLen, hasAccent, hasExplicitShape,
                                               typedTone, /*allowExactTier1=*/true);
            } else {
                int score = static_cast<int>(kVnWordScore[w]);
                uint8_t wTone = kVnWordTone[w];
                size_t wLen = 0;
                const uint8_t* wb = wordBytes(b, w, wLen);
                bool accentedPrefix = hasAccent && wordStartsWith16(wb, wLen, lowerBuf, qLen);
                bool explicitCompat = hasExplicitShape && wordExplicitShapeCompat(wb, wLen, lowerBuf, qLen);
                bool toneMatches = typedTone != 0 && wTone == typedTone && score >= 0;
                if (accentedPrefix) {
                    // Tier 2: Literal accented-prefix completions (e.g. đư -> được, đường, đưa).
                    rank = 4050 + score - extra * 3;
                } else if (hasExplicitShape && explicitCompat) {
                    // Tier 2: Explicit vowel/đ shape-compatible completions (e.g. đứ -> đứng).
                    rank = 3900 + score - extra * 3 + (toneMatches ? 60 : 0);
                } else if (!hasAccent) {
                    // Tier 3: Ordinary folded-prefix completions (muo -> muốn, truo -> trước, nhie -> nhiều, chie -> chiến/chiều).
                    rank = 3000 + score - extra * 4;
                } else if (!hasExplicitShape) {
                    // Tier 2.5: Tone-bearing plain-vowel prefix (e.g. tié -> tiếng).
                    rank = 3500 + score - extra * 4 + (toneMatches ? 60 : -15);
                } else {
                    rank = 2500 + score - extra * 3;
                }
            }
            insertScored(best, count, limit, w, static_cast<uint16_t>(b), rank);
        }
    }

    // Tier 4: Canonical Telex alias table lookup + stateless pure Telex decode + positive-evidence
    // 1-key stray Telex tone/shape strip (ONLY when no exact base matched; never alters ordinary prefixes!).
    if (!hasExactBase && qLen >= 2 && qLen <= 14) {
        if (!hasAccent) {
            int aliasWordId = findTelexAlias(base.data(), base.size());
            if (aliasWordId >= 0) {
                int ab = findBaseOfWord(static_cast<uint16_t>(aliasWordId));
                if (ab >= 0) {
                    int score = static_cast<int>(kVnWordScore[aliasWordId]);
                    insertScored(best, count, limit, static_cast<uint16_t>(aliasWordId),
                                 static_cast<uint16_t>(ab), 4300 + score);
                }
            }
            // Stateless pure Telex fallback for any non-aliased raw Telex spelling (e.g. mid-word tones).
            std::string decBase;
            std::u16string decShape;
            uint8_t decTone = 0;
            if (decodePureTelex(base, decBase, decShape, decTone)) {
                collectExactBaseMatches(decBase, decShape.data(), decShape.size(), decTone,
                                        /*tierOffset=*/-1600, /*allowExactTier1=*/false,
                                        best, count, limit);
            }
        }

        // Positive-evidence 1-key stray Telex tone/shape/duplicate strip ONLY on miss (count == 0).
        if (count == 0) {
            std::string strippedBase;
            char16_t strippedLower[MAX_BUFF];
            strippedBase.reserve(base.size());
            for (size_t idx = 0; idx < base.size(); idx++) {
                char removed = base[idx];
                bool isPlainAscii = lowerBuf[idx] == static_cast<char16_t>(removed);
                if (!isPlainAscii) continue;
                uint8_t remTone = (idx >= 1 && typedTone == 0) ? telexToneOfChar(removed) : 0;
                bool isStrayW = (removed == 'w');
                bool isAdjDup = (idx > 0 && base[idx - 1] == removed);
                if (remTone == 0 && !isStrayW && !isAdjDup) continue;

                strippedBase.assign(base, 0, idx);
                strippedBase.append(base, idx + 1, std::string::npos);
                if (strippedBase.empty()) continue;
                for (size_t k = 0; k < idx; k++) strippedLower[k] = lowerBuf[k];
                for (size_t k = idx + 1; k < qLen; k++) strippedLower[k - 1] = lowerBuf[k];

                uint8_t inferredTone = remTone != 0 ? remTone : typedTone;
                int offset = remTone != 0 ? -1700 : -1750;
                collectExactBaseMatches(strippedBase, strippedLower, qLen - 1, inferredTone,
                                        offset, /*allowExactTier1=*/false, best, count, limit);
            }
        }
    }

    // Tier 5: General 1-edit transposition / deletion / substitution ONLY on total miss (count == 0).
    if (count == 0 && qLen >= 2 && qLen <= 14) {
        // 5a. Adjacent transposition (e.g. khôgn -> không, tiêgn -> tiếng, khnog -> không, veit -> viết/việt).
        std::string swappedBase = base;
        char16_t swappedLower[MAX_BUFF];
        std::memcpy(swappedLower, lowerBuf, qLen * sizeof(char16_t));
        for (size_t idx = 0; idx + 1 < qLen; idx++) {
            if (base[idx] == base[idx + 1]) continue;
            std::swap(swappedBase[idx], swappedBase[idx + 1]);
            std::swap(swappedLower[idx], swappedLower[idx + 1]);
            collectExactBaseMatches(swappedBase, swappedLower, qLen, typedTone,
                                    /*tierOffset=*/-2000, /*allowExactTier1=*/false, best, count, limit);
            std::swap(swappedBase[idx], swappedBase[idx + 1]);
            std::swap(swappedLower[idx], swappedLower[idx + 1]);
        }

        // 5b. General 1-char deletion (e.g. thuoeng -> thương).
        std::string delBase;
        char16_t delLower[MAX_BUFF];
        delBase.reserve(base.size());
        for (size_t idx = 0; idx < qLen; idx++) {
            delBase.assign(base, 0, idx);
            delBase.append(base, idx + 1, std::string::npos);
            if (delBase.empty()) continue;
            for (size_t k = 0; k < idx; k++) delLower[k] = lowerBuf[k];
            for (size_t k = idx + 1; k < qLen; k++) delLower[k - 1] = lowerBuf[k];
            uint8_t delTone = toneOfWordVi(delLower, qLen - 1);
            collectExactBaseMatches(delBase, delLower, qLen - 1, delTone,
                                    /*tierOffset=*/-2400, /*allowExactTier1=*/false, best, count, limit);
        }

        // 5c. 1-char substitution over same-length bases (ONLY if still miss, e.g. khomg -> không).
        if (count == 0 && qLen >= 3) {
            for (int b = 0; b < static_cast<int>(kVnBaseCount); b++) {
                size_t bLen = kVnBaseCharOff[b + 1] - kVnBaseCharOff[b];
                if (bLen != base.size()) continue;
                const char* bp = kVnBaseChars + kVnBaseCharOff[b];
                int diffs = 0;
                for (size_t k = 0; k < bLen; k++) {
                    if (bp[k] != base[k] && ++diffs > 1) break;
                }
                if (diffs != 1) continue;
                uint16_t wEnd = kVnBaseWordOff[b + 1];
                for (uint16_t w = kVnBaseWordOff[b]; w < wEnd; w++) {
                    int score = static_cast<int>(kVnWordScore[w]);
                    if (score < 0) continue;
                    int rank = 1500 + score + ((typedTone != 0 && kVnWordTone[w] == typedTone) ? 45 : 0);
                    insertScored(best, count, limit, w, static_cast<uint16_t>(b), rank);
                }
            }
        }
    }

    std::u16string joined;
    joined.reserve(static_cast<size_t>(count) * 8);
    for (int idx = 0; idx < count; idx++) {
        if (idx > 0) joined.push_back(u'\n');
        appendWord16(joined, best[idx].baseId, best[idx].wordId);
    }
    return env->NewString(reinterpret_cast<const jchar*>(joined.data()), static_cast<jsize>(joined.size()));
}

extern "C" JNIEXPORT jstring JNICALL Java_com_ez_gboardw_engine_NativeEngine_nextWordsNative(
    JNIEnv* env, jclass, jstring prevWord, jint maxResults) {
    if (!prevWord || maxResults <= 0) return env->NewString(nullptr, 0);
    jsize len = env->GetStringLength(prevWord);
    if (len <= 0 || len >= MAX_BUFF) return env->NewString(nullptr, 0);
    const jchar* chars = env->GetStringChars(prevWord, nullptr);
    if (!chars) return env->NewString(nullptr, 0);
    char16_t lowerBuf[MAX_BUFF];
    size_t qLen = static_cast<size_t>(len);
    for (size_t idx = 0; idx < qLen; idx++) lowerBuf[idx] = toLowerVi(static_cast<char16_t>(chars[idx]));
    env->ReleaseStringChars(prevWord, chars);

    std::string base;
    if (!foldWord(lowerBuf, qLen, base)) return env->NewString(nullptr, 0);

    int b = findExactBase(base.data(), base.size());
    if (b < 0) return env->NewString(nullptr, 0);

    int prevWordId = -1;
    uint16_t wEnd = kVnBaseWordOff[b + 1];
    for (uint16_t w = kVnBaseWordOff[b]; w < wEnd; w++) {
        size_t wLen = 0;
        const uint8_t* wb = wordBytes(b, w, wLen);
        if (wordEquals16(wb, wLen, lowerBuf, qLen)) {
            prevWordId = static_cast<int>(w);
            break;
        }
    }
    if (prevWordId < 0) return env->NewString(nullptr, 0);

    // Binary search kVnBigramPrevId for prevWordId.
    int lo = 0, hi = static_cast<int>(kVnBigramPrevCount) - 1;
    int bgIdx = -1;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        int cur = static_cast<int>(kVnBigramPrevId[mid]);
        if (cur == prevWordId) { bgIdx = mid; break; }
        if (cur < prevWordId) lo = mid + 1;
        else hi = mid - 1;
    }
    if (bgIdx < 0) return env->NewString(nullptr, 0);

    uint16_t eStart = kVnBigramEdgeOff[bgIdx];
    uint16_t eEnd = kVnBigramEdgeOff[bgIdx + 1];
    int limit = maxResults > 8 ? 8 : static_cast<int>(maxResults);

    std::u16string joined;
    int emitted = 0;
    for (uint16_t e = eStart; e < eEnd && emitted < limit; e++) {
        uint16_t nid = kVnBigramNextId[e];
        int nb = findBaseOfWord(nid);
        if (nb < 0) continue;
        if (emitted > 0) joined.push_back(u'\n');
        appendWord16(joined, nb, nid);
        emitted++;
    }
    return env->NewString(reinterpret_cast<const jchar*>(joined.data()), static_cast<jsize>(joined.size()));
}
