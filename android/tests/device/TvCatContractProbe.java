package com.pilipala.marcomovie;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Static contract metadata only; never exports bundle code, URLs, cookies or message arguments. */
public final class TvCatContractProbe extends TvHistorySourceProbe {
    String shape(String text) {
        StringBuilder out=new StringBuilder();
        Set<String> allowed=new HashSet<>(Arrays.asList("sniff","openInternalWebview","queryProfile","saveProfile","danmuPush","getPlayInfo","toast"));
        for(int i=0;i<text.length();){
            char quote=text.charAt(i);
            if(quote=='\''||quote=='"'||quote=='`'){
                int end=i+1;boolean escape=false;
                while(end<text.length()){char c=text.charAt(end++);if(escape){escape=false;continue;}if(c=='\\'){escape=true;continue;}if(c==quote)break;}
                String literal=text.substring(i+1,Math.max(i+1,end-1));int next=end;while(next<text.length()&&Character.isWhitespace(text.charAt(next)))next++;
                boolean field=next<text.length()&&text.charAt(next)==':'&&literal.matches("[A-Za-z_][A-Za-z0-9_]{0,48}");
                out.append('"').append(field||allowed.contains(literal)?literal:"[STRING]").append('"');i=end;
            }else{out.append(quote);i++;}
        }
        return out.toString().replaceAll("[0-9]{5,}","[NUMBER]");
    }
    @Override public void onCreate(android.os.Bundle args) {
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);
        super.onCreate(args);
    }
    @Override void history() throws Exception {
        report.put("history_source_records",ui(() -> activity.watchHistoryRecords().size()));
    }
    @Override void sourceCase() throws Exception {
        Map<String,Integer> bundles=new LinkedHashMap<>();
        for(Cms.Site s:ui(() -> new ArrayList<>(activity.config.sites)))
            if(s.api!=null&&s.api.startsWith("catpaw://")){
                String hash=new URI(s.api).getHost();if(hash!=null&&hash.matches("[a-f0-9]{64}"))bundles.put(hash,bundles.getOrDefault(hash,0)+1);
            }
        JSONArray rows=new JSONArray();
        for(Map.Entry<String,Integer> entry:bundles.entrySet()){
            File f=new File(getTargetContext().getFilesDir(),"catpaw/"+entry.getKey()+"/index.cjs");
            if(!f.isFile()||f.length()>16*1024*1024)continue;
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(InputStream in=new FileInputStream(f)){byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1)bytes.write(buf,0,n);}
            String code=new String(bytes.toByteArray(),"UTF-8");Set<String> actions=new TreeSet<>();int occurrences=0;
            JSONArray shapes=new JSONArray();
            Matcher calls=Pattern.compile("(?:messageToDart|catDartServerPort)").matcher(code);
            while(calls.find()&&occurrences<128){
                occurrences++;
                String window=code.substring(calls.end(),Math.min(code.length(),calls.end()+700));
                Matcher names=Pattern.compile("(?:action|method|type)\\s*:\\s*[\"']([A-Za-z][A-Za-z0-9_.-]{0,48})[\"']").matcher(window);
                while(names.find())actions.add(names.group(1));
                if(shapes.length()<12&&window.matches("(?s).*(?:openInternalWebview|queryProfile|saveProfile|danmuPush|getPlayInfo|toast|sniff).*"))
                    shapes.put(shape(window));
            }
            JSONArray routes=new JSONArray();
            for(String name:new String[]{"action","live","liveContent","sniff","support"}){
                Pattern route=Pattern.compile("\\.(?:post|get)\\(\\s*[\"']/"+name+"[\"']");
                if(route.matcher(code).find())routes.put(name);
            }
            rows.put(new JSONObject().put("source_count",entry.getValue()).put("bundle_bytes",f.length())
                    .put("bridge_reference_count",occurrences).put("nearby_action_literal_candidates",new JSONArray(actions))
                    .put("literal_routes",routes).put("sanitized_call_shapes",shapes));
        }
        report.put("bundles",rows).put("static_candidates_not_runtime_calls",true).put("code_or_credentials_exported",false);
        check(rows.length()>0,"installed_catpaw_contract_metadata_inspected");
    }
}
