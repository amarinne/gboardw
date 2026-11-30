//
//  Driver.cpp
//  Vikey
//

#include "Driver.h"
#include <cstring>

static Uint16 letterKeys[26] = {KEY_A,KEY_B,KEY_C,KEY_D,KEY_E,KEY_F,KEY_G,KEY_H,KEY_I,KEY_J,KEY_K,KEY_L,KEY_M,KEY_N,
                                KEY_O,KEY_P,KEY_Q,KEY_R,KEY_S,KEY_T,KEY_U,KEY_V,KEY_W,KEY_X,KEY_Y,KEY_Z};
static bool isLetterKey(Uint16 key) { for (Uint16 k : letterKeys) if (k == key) return true; return false; }
static bool isWhitespace(Uint16 key) { return key == KEY_SPACE || key == KEY_RETURN || key == KEY_ENTER || key == KEY_TAB; }
static bool isWordStart(Uint16 key, bool shift) { return isWhitespace(key) || (key == KEY_9 && shift) || key == KEY_LEFT_BRACKET || key == KEY_QUOTE; }
static char16_t charOf(Uint32 d) { return (d & CHAR_CODE_MASK) ? (char16_t)(d & 0xFFFF) : (char16_t)keyCodeToCharacter(d); }
static char16_t typedChar(Uint16 key, bool shift) {
    if (key == KEY_RETURN || key == KEY_ENTER) return u'\n';
    return keyCodeToCharacter(key | (shift ? CAPS_MASK : 0));
}

VikeyDriver::VikeyDriver() { H = (vKeyHookState*)vKeyInit(); }

void VikeyDriver::engineOutput(VKEdit& e, Uint16 key, bool shift) {
    e.deleteCount = H->backspaceCount;
    for (int i = H->newCharCount - 1; i >= 0; i--) e.text.push_back(charOf(H->charData[i]));
    if (H->code == vRestore || H->code == vRestoreAndStartNewSession) { char16_t ch = typedChar(key, shift); if (ch) e.text.push_back(ch); }
    if (H->code == vRestoreAndStartNewSession) startNewSession();
}

void VikeyDriver::rememberFix(int corrected, Uint16 key, bool shift) {
    undoActive = false;
    char16_t brk = typedChar(key, shift);
    if (!brk || brk == u'\n' || vAutoSwitchUndoCount <= 0 || corrected <= 0) return;
    // A fix that also corrected earlier words is undone as one operation too:
    // its undo payload may contain spaces between the restored words.
    undoText.clear();
    for (int x = 0; x < vAutoSwitchUndoCount; x++) undoText.push_back(charOf(vAutoSwitchUndoData[x]));
    //like the Mac: Backspace takes the break key too, the cursor ends up at the end of the original word
    undoKeyCount = 0;
    for (int x = 0; x < vAutoSwitchUndoCount && x < MAX_BUFF; x++) {
        if (vAutoSwitchUndoData[x] & CHAR_CODE_MASK) { undoKeyCount = 0; break; }
        undoKeys[undoKeyCount++] = vAutoSwitchUndoData[x];
    }
    undoRemove = corrected + 1;
    undoLanguage = vLanguage;
    undoActive = true;
}

void VikeyDriver::switchTo(int lang) { vLanguage = lang; startNewSession(); vAutoSwitchForget(); autoSwitches++; }

void VikeyDriver::updatePause(double now) {
    if (paused && now >= pauseUntil) {
        paused = false;
        vAutoSwitchByTyping = autoSwitch ? 1 : 0;
        enCount = 0; enValid = false;      //the word being typed now wasn't followed from its start
    }
    if (!paused) vAutoSwitchByTyping = autoSwitch ? 1 : 0;
}

void VikeyDriver::manualSwitch(double now) {
    undoActive = false; undoneCount = 0;
    enCount = 0; enValid = true; prevN = 0; enAfterDouble = false; vAutoSwitchForget();
    vLanguage = vLanguage ? 0 : 1;
    startNewSession();
    if (pauseAfterManual > 0) { paused = true; pauseUntil = now + pauseAfterManual; vAutoSwitchByTyping = 0; }
}

void VikeyDriver::setLanguage(int language) {
    if (vLanguage == language) return;
    vLanguage = language;
    resetContext();
}

static bool vReturnHomeAfterWord = false;

void VikeyDriver::resetContext() {
    vReturnHomeAfterWord = false;
    vLanguage = 1;   //a new session always starts in the home language
    undoActive = false; undoneCount = 0;
    enCount = 0; enValid = true; prevN = 0; enAfterDouble = false;
    startNewSession();
    vAutoSwitchForget();
}

VKEdit VikeyDriver::press(Uint16 key, bool shift, double now) {
    VKEdit e;
    updatePause(now);
    undoActive = false;
    vLanguage = 1;
    vAutoSwitchRequest = -1;
    vKeyHandleEvent(vKeyEvent::Keyboard, vKeyEventState::KeyDown, key, shift ? 1 : 0, false);
    if (H->code == vDoNothing) {
        if (key == KEY_DELETE) e.deleteCount = 1;
        else { char16_t ch = typedChar(key, shift); if (ch) e.text.push_back(ch); }
    } else {
        engineOutput(e, key, shift);
        if (vAutoSwitchRequest == 0) {
            vAutoSwitchRequest = -1;
            startNewSession();
            vAutoSwitchForget();
        }
    }
    return e;
}
