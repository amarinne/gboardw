// Host-only build-time generator for GboardW's immutable Vietnamese suggestion
// and compact top-3 bigram tables. Reads pinned Vikey AutoSwitchData.h and
// BigramData.h via Engine.cpp at BUILD TIME ONLY; runtime engine_jni.cpp
// includes only the compact generated header so BigramData.h stays GC'd out
// of libvikey.so.
#include "Engine.cpp"
#include "Driver.h"
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <set>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

int vLanguage = 1, vSwitchKeyStatus = 0, vCheckSpelling = 1, vUseModernOrthography = 1,
    vRestoreIfWrongSpelling = 1, vFixRecommendBrowser = 1, vUseSmartSwitchKey = 1,
    vOtherLanguage = 1, vAutoSwitchByTyping = 1;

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

static uint8_t toneOfWordVi(const std::u16string& s) {
    for (char16_t c : s) {
        uint8_t t = toneOfCharVi(c);
        if (t != 0) return t;
    }
    return 0;
}

static bool hasExplicitShapeChar(char16_t c) {
    char16_t s = stripToneVi(c);
    return s == 0x0111 || s == 0x00E2 || s == 0x0103 || s == 0x00EA
        || s == 0x00F4 || s == 0x01A1 || s == 0x01B0;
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

static bool hasVowelAscii(const std::string& base) {
    for (char c : base) {
        if (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y') return true;
    }
    return false;
}

static bool hasCheckedCodaAscii(const std::string& base) {
    size_t n = base.size();
    if (n < 2) return false;
    char last = base[n - 1];
    if (last == 'c' || last == 'p' || last == 't') return true;
    return n >= 3 && base[n - 2] == 'c' && last == 'h';
}

static bool hasTripleRepeat(const std::string& s) {
    for (size_t i = 2; i < s.size(); i++) {
        if (s[i] == s[i - 1] && s[i] == s[i - 2]) return true;
    }
    return false;
}

static bool utf8ToU16Lower(const char* s, size_t len, std::u16string& out) {
    out.clear();
    size_t i = 0;
    while (i < len) {
        unsigned char b = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0;
        if (b < 0x80) {
            cp = b;
            i += 1;
        } else if ((b & 0xE0) == 0xC0 && i + 1 < len) {
            cp = ((b & 0x1Fu) << 6) | (static_cast<unsigned char>(s[i + 1]) & 0x3Fu);
            i += 2;
        } else if ((b & 0xF0) == 0xE0 && i + 2 < len) {
            cp = ((b & 0x0Fu) << 12)
                | ((static_cast<unsigned char>(s[i + 1]) & 0x3Fu) << 6)
                | (static_cast<unsigned char>(s[i + 2]) & 0x3Fu);
            i += 3;
        } else {
            return false;
        }
        if (cp > 0xFFFF) return false;
        out.push_back(toLowerVi(static_cast<char16_t>(cp)));
    }
    return !out.empty();
}

static char toneKeyFor(uint8_t tone) {
    switch (tone) {
        case 1: return 's';
        case 2: return 'f';
        case 3: return 'r';
        case 4: return 'x';
        case 5: return 'j';
        default: return 0;
    }
}

struct WordRec {
    std::string base;
    std::u16string word;
    int score;
    uint8_t tone;
};

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "Usage: %s <output_header_path>\n", argv[0]);
        return 2;
    }
    const char* outPath = argv[1];

    VikeyDriver driver;
    driver.autoSwitch = true;
    driver.pauseAfterManual = 0;
    vRestoreIfWrongSpelling = 1;
    vLanguage = 1;
    vSetCheckSpelling();
    driver.resetContext();

    // 1. Extract & filter Vietnamese words from pinned AutoSwitchData.h.
    std::vector<WordRec> rawWords;
    rawWords.reserve(kAutoSwitchVnCount);
    std::vector<std::pair<std::string, std::u16string>> rawAliases;
    rawAliases.reserve(kAutoSwitchVnCount);

    Uint16 rendered[MAX_BUFF];
    int renderedLen = 0;
    for (int idx = 0; idx < kAutoSwitchVnCount; idx++) {
        const char* telex = kAutoSwitchVnWords + kAutoSwitchVnOffsets[idx];
        int score = kAutoSwitchVnScores[idx];
        int s = vAutoSwitchWordScore(1, telex, rendered, &renderedLen);
        if (s <= AS_MISSING || renderedLen <= 0) continue;
        if (!vAutoSwitchIsVietnameseSpelling(telex)) continue;

        std::u16string word;
        word.reserve(static_cast<size_t>(renderedLen));
        for (int m = 0; m < renderedLen; m++) {
            word.push_back(toLowerVi(static_cast<char16_t>(rendered[m])));
        }
        std::string base;
        if (!foldWord(word, base) || !hasVowelAscii(base) || hasTripleRepeat(base)) continue;
        uint8_t tone = toneOfWordVi(word);
        if (hasCheckedCodaAscii(base) && tone != 1 && tone != 5) continue;
        rawWords.push_back(WordRec{base, word, score, tone});
        std::string telexStr(telex);
        if (telexStr != base) {
            rawAliases.emplace_back(std::move(telexStr), word);
        }
    }

    // Deduplicate rendered words keeping highest frequency score.
    std::sort(rawWords.begin(), rawWords.end(), [](const WordRec& a, const WordRec& b) {
        if (a.base != b.base) return a.base < b.base;
        if (a.word != b.word) return a.word < b.word;
        return a.score > b.score;
    });

    std::vector<WordRec> words;
    words.reserve(rawWords.size());
    for (auto& w : rawWords) {
        if (!words.empty() && words.back().base == w.base && words.back().word == w.word) continue;
        words.push_back(std::move(w));
    }

    // Sort within each base by (score DESC, word ASC).
    std::sort(words.begin(), words.end(), [](const WordRec& a, const WordRec& b) {
        if (a.base != b.base) return a.base < b.base;
        if (a.score != b.score) return a.score > b.score;
        return a.word < b.word;
    });

    if (words.size() > 65535) {
        std::fprintf(stderr, "Word table exceeds uint16_t\n");
        return 1;
    }

    // Sorted palette of unique rendered char16_t values (~89 chars).
    std::set<char16_t> paletteSet;
    for (const auto& w : words) {
        for (char16_t c : w.word) paletteSet.insert(c);
    }
    std::vector<char16_t> palette(paletteSet.begin(), paletteSet.end());
    if (palette.size() > 255) {
        std::fprintf(stderr, "Palette exceeds uint8_t (%zu)\n", palette.size());
        return 1;
    }
    std::unordered_map<char16_t, uint8_t> charToPal;
    for (size_t i = 0; i < palette.size(); i++) {
        charToPal[palette[i]] = static_cast<uint8_t>(i);
    }

    // Build sorted folded base table + word->id map + per-base word char offset.
    std::vector<std::string> bases;
    std::vector<uint16_t> baseWordOff;
    std::vector<uint16_t> baseWordCharOff;
    std::vector<uint8_t> wordChars;
    std::map<std::u16string, uint16_t> wordToId;

    wordChars.reserve(words.size() * 4);
    for (size_t i = 0; i < words.size(); i++) {
        wordToId[words[i].word] = static_cast<uint16_t>(i);
        if (bases.empty() || bases.back() != words[i].base) {
            bases.push_back(words[i].base);
            baseWordOff.push_back(static_cast<uint16_t>(i));
            baseWordCharOff.push_back(static_cast<uint16_t>(wordChars.size()));
        }
        for (char16_t c : words[i].word) {
            wordChars.push_back(charToPal[c]);
        }
    }
    baseWordOff.push_back(static_cast<uint16_t>(words.size()));
    baseWordCharOff.push_back(static_cast<uint16_t>(wordChars.size()));
    if (wordChars.size() > 65535) {
        std::fprintf(stderr, "Packed wordChars exceeds uint16_t (%zu)\n", wordChars.size());
        return 1;
    }

    std::string baseChars;
    std::vector<uint16_t> baseCharOff;
    baseCharOff.reserve(bases.size() + 1);
    for (const auto& b : bases) {
        baseCharOff.push_back(static_cast<uint16_t>(baseChars.size()));
    if (baseChars.size() > 65535) {
        std::fprintf(stderr, "Packed baseChars exceeds uint16_t (%zu)\n", baseChars.size());
        return 1;
    }
        baseChars += b;
    }
    baseCharOff.push_back(static_cast<uint16_t>(baseChars.size()));
    if (baseChars.size() > 65535) {
        std::fprintf(stderr, "Packed baseChars exceeds uint16_t (%zu)\n", baseChars.size());
        return 1;
    }

    // 2. Build Canonical Telex Alias Table (~16-18 KB):
    //    Maps raw multi-key / shorthand Telex ASCII forms directly to wordId.
    std::set<std::string> baseSet(bases.begin(), bases.end());
    std::map<std::string, std::pair<uint16_t, int>> aliasMap;
    auto addAlias = [&](const std::string& telex, uint16_t wid) {
        if (telex.size() < 2 || telex.size() > 14) return;
        if (baseSet.count(telex)) return;
        int sc = words[wid].score;
        auto it = aliasMap.find(telex);
        if (it == aliasMap.end() || sc > it->second.second ||
            (sc == it->second.second && wid < it->second.first)) {
            aliasMap[telex] = {wid, sc};
        }
    };

    for (const auto& ra : rawAliases) {
        auto wit = wordToId.find(ra.second);
        if (wit == wordToId.end()) continue;
        uint16_t wid = wit->second;
        const auto& wr = words[wid];
        bool isSimpleSingleTone = (ra.first.size() == wr.base.size() + 1)
            && (ra.first.compare(0, wr.base.size(), wr.base) == 0)
            && toneKeyFor(wr.tone) == ra.first.back();
        if (isSimpleSingleTone) continue;
        if (wr.score >= 5 || ra.first.size() >= wr.base.size() + 2) {
            addAlias(ra.first, wid);
        }
    }

    // Synthesize shorthand Telex aliases for 'ươ' words (e.g. "bwosng" -> "bướng", "dduowcj" -> "được").
    for (size_t wid = 0; wid < words.size(); wid++) {
        const auto& w = words[wid];
        if (w.score < 2) continue;
        size_t uoPos = std::u16string::npos;
        for (size_t i = 0; i + 1 < w.word.size(); i++) {
            if (stripToneVi(w.word[i]) == 0x01B0 && stripToneVi(w.word[i + 1]) == 0x01A1) {
                uoPos = i;
                break;
            }
        }
        if (uoPos != std::u16string::npos) {
            std::string onset = w.base.substr(0, uoPos);
            if (!w.word.empty() && w.word[0] == 0x0111) {
                onset = "dd" + onset.substr(1);
            }
            std::string coda = w.base.substr(uoPos + 2);
            char tk = toneKeyFor(w.tone);
            std::string uowEnd = onset + "uow" + coda;
            if (tk) uowEnd.push_back(tk);
            addAlias(uowEnd, static_cast<uint16_t>(wid));
            if (!onset.empty() && tk) {
                addAlias(onset + "wo" + tk + coda, static_cast<uint16_t>(wid));
            }
            if (!onset.empty()) {
                std::string wEnd = onset + "wo" + coda;
                if (tk) wEnd.push_back(tk);
                addAlias(wEnd, static_cast<uint16_t>(wid));
            }
        }
    }

    std::vector<std::pair<std::string, uint16_t>> aliases;
    aliases.reserve(aliasMap.size());
    for (const auto& kv : aliasMap) {
        aliases.emplace_back(kv.first, kv.second.first);
    }
    auto aliasBytes = [&]() {
        size_t chars = 0;
        for (const auto& a : aliases) chars += a.first.size();
        return chars + (aliases.size() + 1) * 2 + aliases.size() * 2;
    };
    if (aliasBytes() > 18000) {
        std::vector<std::pair<std::string, uint16_t>> filtered;
        filtered.reserve(aliases.size());
        for (const auto& a : aliases) {
            int sc = words[a.second].score;
            bool isSpecial = a.first.find("wo") != std::string::npos
                || a.first.find("uow") != std::string::npos
                || a.first.find("uwow") != std::string::npos;
            if (sc >= 7 || (isSpecial && sc >= 2)) {
                filtered.push_back(a);
            }
        }
        aliases.swap(filtered);
    }
    std::sort(aliases.begin(), aliases.end(), [](const auto& a, const auto& b) {
        return a.first < b.first;
    });

    std::string aliasChars;
    std::vector<uint16_t> aliasCharOff;
    std::vector<uint16_t> aliasWordId;
    aliasCharOff.reserve(aliases.size() + 1);
    aliasWordId.reserve(aliases.size());
    for (const auto& a : aliases) {
        aliasCharOff.push_back(static_cast<uint16_t>(aliasChars.size()));
    if (aliasChars.size() > 65535) {
        std::fprintf(stderr, "Packed aliasChars exceeds uint16_t (%zu)\n", aliasChars.size());
        return 1;
    }
        aliasChars += a.first;
        aliasWordId.push_back(a.second);
    }
    aliasCharOff.push_back(static_cast<uint16_t>(aliasChars.size()));
    if (aliasChars.size() > 65535) {
        std::fprintf(stderr, "Packed aliasChars exceeds uint16_t (%zu)\n", aliasChars.size());
        return 1;
    }

    // 3. Extract Compact Top-3 Vietnamese->Vietnamese Bigram Table from pinned BigramData.h.
    std::map<uint16_t, std::vector<std::pair<uint8_t, uint16_t>>> bigramEdges;
    std::u16string uPrev, uNext;
    for (int i = 0; i < kBigramCount; i++) {
        const char* entry = kBigramKeys + kBigramOffsets[i];
        const char* tab = std::strchr(entry, '\t');
        if (!tab) continue;
        size_t prevLen = static_cast<size_t>(tab - entry);
        const char* nextStr = tab + 1;
        size_t nextLen = std::strlen(nextStr);
        if (prevLen == 0 || nextLen == 0) continue;
        if (!utf8ToU16Lower(entry, prevLen, uPrev)) continue;
        auto pit = wordToId.find(uPrev);
        if (pit == wordToId.end()) continue;
        if (!utf8ToU16Lower(nextStr, nextLen, uNext)) continue;
        auto nit = wordToId.find(uNext);
        if (nit == wordToId.end()) continue;
        if (uPrev.size() == 1 && uNext.size() == 1) continue;
        bigramEdges[pit->second].emplace_back(kBigramLogCounts[i], nit->second);
    }

    std::vector<uint16_t> bgPrevIds;
    std::vector<uint16_t> bgEdgeOff;
    std::vector<uint16_t> bgNextIds;
    bgPrevIds.reserve(bigramEdges.size());
    bgEdgeOff.reserve(bigramEdges.size() + 1);

    for (auto& kv : bigramEdges) {
        auto& vec = kv.second;
        std::sort(vec.begin(), vec.end(), [&](const auto& a, const auto& b) {
            if (a.first != b.first) return a.first > b.first;
            if (words[a.second].score != words[b.second].score)
                return words[a.second].score > words[b.second].score;
            return a.second < b.second;
        });
        std::vector<uint16_t> top;
        top.reserve(3);
        for (const auto& e : vec) {
            bool dup = false;
            for (uint16_t existing : top) {
                if (existing == e.second) { dup = true; break; }
            }
            if (dup) continue;
            top.push_back(e.second);
            if (top.size() == 3) break;
        }
        if (top.empty()) continue;
        bgPrevIds.push_back(kv.first);
        bgEdgeOff.push_back(static_cast<uint16_t>(bgNextIds.size()));
    if (bgNextIds.size() > 65535) {
        std::fprintf(stderr, "Packed bgNextIds exceeds uint16_t (%zu)\n", bgNextIds.size());
        return 1;
    }
        for (uint16_t nid : top) {
            bgNextIds.push_back(nid);
        }
    }
    bgEdgeOff.push_back(static_cast<uint16_t>(bgNextIds.size()));
    if (bgNextIds.size() > 65535) {
        std::fprintf(stderr, "Packed bgNextIds exceeds uint16_t (%zu)\n", bgNextIds.size());
        return 1;
    }

    // Emit deterministic header.
    std::ofstream out(outPath, std::ios::binary | std::ios::trunc);
    if (!out) {
        std::fprintf(stderr, "Failed to open output header: %s\n", outPath);
        return 1;
    }

    out << "// Auto-generated at build time by gen_vn_tables.cpp from pinned Vikey data. Do not edit.\n";
    out << "#ifndef GBOARDW_VN_TABLES_GEN_H\n";
    out << "#define GBOARDW_VN_TABLES_GEN_H\n";
    out << "#include <cstdint>\n\n";

    // Palette + per-palette stripTone & explicitShape lookup tables (tiny: ~450 bytes).
    out << "static constexpr uint16_t kVnPaletteCount = " << palette.size() << ";\n";
    out << "static const char16_t kVnPalette[" << palette.size() << "] = {\n    ";
    for (size_t i = 0; i < palette.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 16 == 0) out << "\n    ";
        out << "0x" << std::hex << std::uppercase << std::setw(4) << std::setfill('0')
            << static_cast<unsigned>(palette[i]) << std::dec;
    }
    out << "\n};\n";
    out << "static const char16_t kVnPaletteNoTone[" << palette.size() << "] = {\n    ";
    for (size_t i = 0; i < palette.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 16 == 0) out << "\n    ";
        out << "0x" << std::hex << std::uppercase << std::setw(4) << std::setfill('0')
            << static_cast<unsigned>(stripToneVi(palette[i])) << std::dec;
    }
    out << "\n};\n\n";

    // Folded bases
    out << "static constexpr uint16_t kVnBaseCount = " << bases.size() << ";\n";
    out << "static const char kVnBaseChars[" << (baseChars.size() + 1) << "] =\n";
    for (size_t i = 0; i < baseChars.size(); i += 120) {
        out << "    \"" << baseChars.substr(i, std::min<size_t>(120, baseChars.size() - i)) << "\"\n";
    }
    out << ";\n";
    out << "static const uint16_t kVnBaseCharOff[" << baseCharOff.size() << "] = {\n    ";
    for (size_t i = 0; i < baseCharOff.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << baseCharOff[i];
    }
    out << "\n};\n";
    out << "static const uint16_t kVnBaseWordOff[" << baseWordOff.size() << "] = {\n    ";
    for (size_t i = 0; i < baseWordOff.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << baseWordOff[i];
    }
    out << "\n};\n";
    out << "static const uint16_t kVnBaseWordCharOff[" << baseWordCharOff.size() << "] = {\n    ";
    for (size_t i = 0; i < baseWordCharOff.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << baseWordCharOff[i];
    }
    out << "\n};\n\n";

    // Words (each word in base b has length = kVnBaseCharOff[b+1] - kVnBaseCharOff[b])
    out << "static constexpr uint16_t kVnWordCount = " << words.size() << ";\n";
    out << "static const uint8_t kVnWordChars[" << wordChars.size() << "] = {\n    ";
    for (size_t i = 0; i < wordChars.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 24 == 0) out << "\n    ";
        out << static_cast<unsigned>(wordChars[i]);
    }
    out << "\n};\n";
    out << "static const int8_t kVnWordScore[" << words.size() << "] = {\n    ";
    for (size_t i = 0; i < words.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 24 == 0) out << "\n    ";
        out << words[i].score;
    }
    out << "\n};\n";
    out << "static const uint8_t kVnWordTone[" << words.size() << "] = {\n    ";
    for (size_t i = 0; i < words.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 32 == 0) out << "\n    ";
        out << static_cast<unsigned>(words[i].tone);
    }
    out << "\n};\n\n";

    // Canonical Telex Alias Table
    out << "static constexpr uint16_t kVnAliasCount = " << aliases.size() << ";\n";
    out << "static const char kVnAliasChars[" << (aliasChars.size() + 1) << "] =\n";
    if (aliasChars.empty()) {
        out << "    \"\"\n";
    } else {
        for (size_t i = 0; i < aliasChars.size(); i += 120) {
            out << "    \"" << aliasChars.substr(i, std::min<size_t>(120, aliasChars.size() - i)) << "\"\n";
        }
    }
    out << ";\n";
    out << "static const uint16_t kVnAliasCharOff[" << aliasCharOff.size() << "] = {\n    ";
    for (size_t i = 0; i < aliasCharOff.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << aliasCharOff[i];
    }
    out << "\n};\n";
    out << "static const uint16_t kVnAliasWordId[" << (aliasWordId.empty() ? 1 : aliasWordId.size()) << "] = {\n    ";
    if (aliasWordId.empty()) {
        out << "0";
    } else {
        for (size_t i = 0; i < aliasWordId.size(); i++) {
            if (i > 0) out << ",";
            if (i > 0 && i % 20 == 0) out << "\n    ";
            out << aliasWordId[i];
        }
    }
    out << "\n};\n\n";

    // Compact Top-3 Vietnamese Bigram Table (edges sorted descending by corpus frequency)
    out << "static constexpr uint16_t kVnBigramPrevCount = " << bgPrevIds.size() << ";\n";
    out << "static const uint16_t kVnBigramPrevId[" << bgPrevIds.size() << "] = {\n    ";
    for (size_t i = 0; i < bgPrevIds.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << bgPrevIds[i];
    }
    out << "\n};\n";
    out << "static const uint16_t kVnBigramEdgeOff[" << bgEdgeOff.size() << "] = {\n    ";
    for (size_t i = 0; i < bgEdgeOff.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << bgEdgeOff[i];
    }
    out << "\n};\n";
    out << "static const uint16_t kVnBigramNextId[" << bgNextIds.size() << "] = {\n    ";
    for (size_t i = 0; i < bgNextIds.size(); i++) {
        if (i > 0) out << ",";
        if (i > 0 && i % 20 == 0) out << "\n    ";
        out << bgNextIds[i];
    }
    out << "\n};\n\n";

    out << "#endif // GBOARDW_VN_TABLES_GEN_H\n";
    out.close();

    size_t wordBytes = palette.size() * 4 + baseChars.size() + baseCharOff.size() * 2 + baseWordOff.size() * 2
        + baseWordCharOff.size() * 2 + wordChars.size() + words.size() * 2;
    size_t aliasTotalBytes = aliasChars.size() + aliasCharOff.size() * 2 + aliasWordId.size() * 2;
    size_t bgBytes = bgPrevIds.size() * 2 + bgEdgeOff.size() * 2 + bgNextIds.size() * 2;

    std::fprintf(stderr,
        "gen_vn_tables: palette=%zu bases=%zu words=%zu (%zu B) | aliases=%zu (%zu B) | bigrams=%zu prevs, %zu edges (%zu B) | total=%zu B\n",
        palette.size(), bases.size(), words.size(), wordBytes,
        aliases.size(), aliasTotalBytes,
        bgPrevIds.size(), bgNextIds.size(), bgBytes,
        wordBytes + aliasTotalBytes + bgBytes);
    return 0;
}
