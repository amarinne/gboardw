// Private behavioral probe. Link unmodified Engine/Driver; retain each edit and intermediate text.
#include "Driver.h"
#include <codecvt>
#include <locale>
#include <iostream>
#include <string>
#include <sstream>
#include <stdexcept>
int vLanguage=1,vSwitchKeyStatus=0,vCheckSpelling=1,vUseModernOrthography=1,vRestoreIfWrongSpelling=1,
    vFixRecommendBrowser=1,vUseSmartSwitchKey=1,vOtherLanguage=1,vAutoSwitchByTyping=1;
static std::string utf8(const std::u16string& s) { return std::wstring_convert<std::codecvt_utf8_utf16<char16_t>,char16_t>().to_bytes(s); }
static std::string quote(const std::string& s) {
    std::string o="\""; for(unsigned char c:s) { if(c=='"'||c=='\\') {o+='\\';o+=c;} else if(c=='\n') o+="\\n";
    else if(c=='\r')o+="\\r";else if(c=='\t')o+="\\t";else if(c<32){char b[8];snprintf(b,sizeof b,"\\u%04x",c);o+=b;}else o+=c; } return o+'"';
}
static Uint16 keyFor(char c,bool& shift) {
    const Uint16 letters[]={KEY_A,KEY_B,KEY_C,KEY_D,KEY_E,KEY_F,KEY_G,KEY_H,KEY_I,KEY_J,KEY_K,KEY_L,KEY_M,KEY_N,KEY_O,KEY_P,KEY_Q,KEY_R,KEY_S,KEY_T,KEY_U,KEY_V,KEY_W,KEY_X,KEY_Y,KEY_Z};
    shift=c>='A'&&c<='Z';if(shift)c+=32;if(c>='a'&&c<='z')return letters[c-'a'];
    const Uint16 digits[]={KEY_0,KEY_1,KEY_2,KEY_3,KEY_4,KEY_5,KEY_6,KEY_7,KEY_8,KEY_9};if(c>='0'&&c<='9')return digits[c-'0'];
    switch(c) {case ' ':return KEY_SPACE;case '<':return KEY_DELETE;case '|':return KEY_RETURN;
    case '.':return KEY_DOT;case ',':return KEY_COMMA;case '/':return KEY_SLASH;case '-':return KEY_MINUS;
    case '_':shift=true;return KEY_MINUS;case '!':shift=true;return KEY_1;case '?':shift=true;return KEY_SLASH;
    case ';':return KEY_SEMICOLON;case ':':shift=true;return KEY_SEMICOLON;case '\'':return KEY_QUOTE;
    case '"':shift=true;return KEY_QUOTE;case '(':shift=true;return KEY_9;case ')':shift=true;return KEY_0;
    case '[':return KEY_LEFT_BRACKET;case ']':return KEY_RIGHT_BRACKET;default:throw std::runtime_error("unsupported key");}
}
int main() {
    std::string line;
    while(std::getline(std::cin,line)) {
        std::istringstream in(line);std::string lang,aut,modern,keys;std::getline(in,lang,'\t');std::getline(in,aut,'\t');std::getline(in,modern,'\t');std::getline(in,keys);
        vLanguage=std::stoi(lang);vUseModernOrthography=std::stoi(modern);vUseSmartSwitchKey=vOtherLanguage=std::stoi(aut);vSetCheckSpelling();
        VikeyDriver driver;driver.autoSwitch=std::stoi(aut);driver.pauseAfterManual=0;driver.resetContext();
        std::u16string text;std::string trace="[";bool first=true;
        for(char c:keys) {
            int del=0;std::u16string insert;
            if(c=='#')driver.manualSwitch();
            else if(c=='^')driver.resetContext();
            else {bool shift;Uint16 key=keyFor(c,shift);VKEdit e=driver.press(key,shift,0);del=e.deleteCount;insert=e.text;
                if(del<0||(size_t)del>text.size())throw std::runtime_error("invalid native deletion");text.resize(text.size()-del);text+=insert;}
            if(!first)trace+=",";first=false;trace+="{\"key\":"+quote(std::string(1,c))+",\"delete\":"+std::to_string(del)+",\"insert\":"+quote(utf8(insert))+",\"text\":"+quote(utf8(text))+",\"language\":"+std::to_string(vLanguage)+"}";
        }
        std::cout<<"{\"text\":"<<quote(utf8(text))<<",\"language\":"<<vLanguage<<",\"switches\":"<<driver.autoSwitches<<",\"undos\":"<<driver.undos<<",\"trace\":"<<trace<<"]}"<<std::endl;
    }
}
