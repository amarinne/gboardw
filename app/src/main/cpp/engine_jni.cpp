// JNI adapter for the pinned GPL-3.0 Vikey engine.
#include "Driver.h"
#include <jni.h>
#include <memory>
#include <string>

int vLanguage=1, vSwitchKeyStatus=0, vCheckSpelling=1, vUseModernOrthography=1,
    vRestoreIfWrongSpelling=1, vFixRecommendBrowser=1, vUseSmartSwitchKey=1,
    vOtherLanguage=1, vAutoSwitchByTyping=1;
static std::unique_ptr<VikeyDriver> driver;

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
    if (!driver) driver=std::make_unique<VikeyDriver>();
    driver->autoSwitch=true;
    driver->pauseAfterManual=0;
    vRestoreIfWrongSpelling=1;
    vLanguage=1;
    vSetCheckSpelling();
    driver->resetContext();
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_ez_gboardw_engine_NativeEngine_importWordNative(JNIEnv* env, jclass, jstring word) {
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
