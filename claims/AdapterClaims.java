package com.ez.gboardw.engine;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** Uses the deployed adapter unchanged, with an editor that applies composition and original-event handoff. */
public final class AdapterClaims {
    static String quote(String s) { return "\""+s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r").replace("\t","\\t")+"\""; }
    static final class Editor implements GuardedHost.Editor {
        String text=""; int start=-1,end=-1,cursor=0;
        final Object connection=new Object();
        public GuardedHost.Snapshot read() { return new GuardedHost.Snapshot(connection,cursor,cursor,
            text.substring(Math.max(0,cursor-544),cursor),text.substring(cursor,Math.min(text.length(),cursor+32))); }
        public void replace(int before,String value) {
            text=text.substring(0,cursor-before)+value+text.substring(cursor);cursor+=value.length()-before;start=end=-1;
        }
        public void begin() {}
        public void compose(String value) { replace(value,false); }
        public void commit(String value) { replace(value,true); }
        void replace(String value,boolean commit) {
            int from=start<0?cursor:start,to=end<0?cursor:end;
            text=text.substring(0,from)+value+text.substring(to);cursor=from+value.length();
            start=commit||value.isEmpty()?-1:from;end=start<0?-1:cursor;
        }
        boolean key(WordComposer composer,char c) {
            if(c=='^') {start=end=-1;composer.externalContextChanged();return false;}
            char key=c=='<'?'\b':c=='|'?'\n':c;
            boolean handled=composer.type(key);
            if(!handled) {
                if(key=='\b') { if(cursor>0) {int before=text.offsetByCodePoints(cursor,-1);text=text.substring(0,before)+text.substring(cursor);cursor=before;} }
                else replace(String.valueOf(key),true);
            }
            return handled;
        }
    }
    public static void main(String[] args)throws Exception {
        try(BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            String keys;while((keys=in.readLine())!=null) {
                Editor editor=new Editor();WordComposer composer=new WordComposer(new GuardedHost(editor));StringBuilder trace=new StringBuilder("[");
                for(char c:keys.toCharArray()) {boolean handled=editor.key(composer,c);if(trace.length()>1)trace.append(',');trace.append("{\"key\":").append(quote(String.valueOf(c))).append(",\"text\":").append(quote(editor.text)).append(",\"preedit\":").append(quote(editor.start<0?"":editor.text.substring(editor.start,editor.end))).append(",\"handled\":").append(handled).append('}');}
                String beforeClose=editor.text;composer.close();
                System.out.println("{\"text\":"+quote(editor.text)+",\"before_close\":"+quote(beforeClose)+",\"trace\":"+trace+"]}");
            }
        }
    }
}
