package com.pilipala.marcomovie;
import java.io.*;
import java.net.*;
import java.util.*;
import org.json.*;

/** Read only the user's supplied Jiangsu route, with bounded requests and no body/URL export. */
public final class TvJiangsuManifestProbe extends TvHistorySourceProbe {
    @Override public void onCreate(android.os.Bundle value){
        android.media.AudioManager audio=(android.media.AudioManager)getTargetContext().getSystemService(android.content.Context.AUDIO_SERVICE);
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,android.media.AudioManager.ADJUST_MUTE,0);super.onCreate(value);
    }
    @Override void history()throws Exception{report.put("history_source_records",ui(()->activity.watchHistoryRecords().size()));}
    JSONObject inspect(String address,Map<String,String> original)throws Exception {
        URL next=new URL(address);Map<String,String> headers=new LinkedHashMap<>(original);
        for(int hop=0;hop<4;hop++){
            HttpURLConnection c=(HttpURLConnection)next.openConnection(Proxy.NO_PROXY);
            try {
                RequestScope.attach(c);c.setInstanceFollowRedirects(false);c.setConnectTimeout(5000);c.setReadTimeout(7000);
                for(Map.Entry<String,String> header:headers.entrySet())c.setRequestProperty(header.getKey(),header.getValue());
                c.setRequestProperty("Accept-Encoding","identity");int status=c.getResponseCode();
                if(status==301||status==302||status==303||status==307||status==308){URL target=new URL(next,c.getHeaderField("Location"));headers=Cms.inheritedHeaders(next.toString(),target.toString(),headers);next=target;continue;}
                JSONObject result=new JSONObject().put("http_status",status).put("host",next.getHost()).put("content_type",c.getContentType());
                InputStream in=status>=400?c.getErrorStream():c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream();
                if(in!=null)try(InputStream owned=in){byte[] b=new byte[4096];int n;while(out.size()<=65536&&(n=owned.read(b,0,Math.min(b.length,65537-out.size())))>0)out.write(b,0,n);}
                byte[] bytes=out.toByteArray();String raw=new String(bytes,"UTF-8").trim();boolean hls=raw.startsWith("#EXTM3U");
                result.put("bytes",bytes.length).put("hls_prefix",hls).put("json_prefix",raw.startsWith("{")).put("html_prefix",raw.toLowerCase(Locale.ROOT).matches("(?s)^(?:<!doctype|<html).*"));
                Set<String> tags=new TreeSet<>();for(String line:raw.split("\\r?\\n"))if(line.startsWith("#EXT"))tags.add(line.split(":",2)[0]);result.put("tag_names",new JSONArray(tags));
                if(bytes.length<=65536&&hls)try{
                    Object parsed=new androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(android.net.Uri.parse(next.toString()),new ByteArrayInputStream(bytes));
                    result.put("media3_manifest_parsed",true).put("playlist_class",parsed.getClass().getSimpleName());
                    if(parsed instanceof androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist){
                        androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist media=(androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist)parsed;
                        result.put("segments",media.segments.size()).put("has_end_tag",media.hasEndTag).put("target_duration_us",media.targetDurationUs);
                    }
                }catch(Exception error){result.put("media3_manifest_parsed",false).put("parse_error_type",error.getClass().getSimpleName())
                    .put("parse_error",safe(String.valueOf(error.getMessage())).replaceAll("data:[^\\s]+","[DATA]").substring(0,Math.min(350,safe(String.valueOf(error.getMessage())).replaceAll("data:[^\\s]+","[DATA]").length())));}
                if(raw.startsWith("{"))try{JSONObject object=new JSONObject(raw);result.put("json_keys",new JSONArray(object.names().toString())).put("code",object.opt("code"));}catch(Exception ignored){}
                return result;
            }finally{RequestScope.detach(c);c.disconnect();}
        }
        throw new IOException("redirect_limit");
    }
    @Override void sourceCase()throws Exception {
        final Map<String,?> initial=activity.prefs.getAll();
        try {
        LiveCatalog.Source origin=null;for(LiveCatalog.Source source:ui(()->LiveController.rawSourcesFor(activity)))if(UserTelevisionSource.ADDRESS.equals(source.url)){origin=source;break;}
        check(origin!=null,"original_user_list_found");final LiveCatalog.Source selected=origin;
        LiveCatalog.Catalog catalog=source(()->LiveController.loadCatalog(activity,selected,true));JSONArray rows=new JSONArray();
        for(LiveCatalog.Group group:catalog.groups)for(LiveCatalog.Channel channel:group.channels)if("江苏卫视".equals(LiveQualityPolicy.canonicalChannelName(channel.name))){
            report.put("available_jiangsu_routes",channel.streams.size());
            for(int i=0;i<Math.min(3,channel.streams.size());i++){
                final LiveCatalog.Stream stream=channel.streams.get(i);JSONObject row=new JSONObject().put("route_index",i).put("scheme",new URI(stream.url).getScheme());
                try{row.put("response",source(()->inspect(stream.url,stream.headers)));}catch(Exception error){row.put("failure_type",error.getClass().getSimpleName()).put("failure",safe(String.valueOf(error.getMessage())));}
                rows.put(row);
            }
            final LiveCatalog.Channel chosen=channel;
            JSONArray attempts=new JSONArray();report.put("actual_player_attempts",attempts);
            for(int attempt=0;attempt<2;attempt++){
                JSONObject diagnostic=new JSONObject();attempts.put(diagnostic);
                ui(()->{LiveController.playFromCatalog(activity,selected,catalog,chosen,chosen.streams.get(0),new TvSearchContext(activity.config,activity.privateMode,activity.engineEpoch));return null;});
                long until=android.os.SystemClock.elapsedRealtime()+25000;
                while(android.os.SystemClock.elapsedRealtime()<until){
                    JSONObject state=playerState();diagnostic.put("last_state",state);
                    if(!state.optString("error").isEmpty()){
                        JSONArray chain=ui(()->{
                            JSONArray errors=new JSONArray();
                            if(activity.player!=null&&activity.player.getClass()==MoviePlayer.class){
                                java.lang.reflect.Field field=MoviePlayer.class.getDeclaredField("exo");field.setAccessible(true);
                                androidx.media3.exoplayer.ExoPlayer exo=(androidx.media3.exoplayer.ExoPlayer)field.get(activity.player);
                                Throwable error=exo.getPlayerError();int count=0;
                                while(error!=null&&count++<6){String message=safe(String.valueOf(error.getMessage())).replaceAll("data:[^\\s]+","[DATA]");
                                    errors.put(new JSONObject().put("type",error.getClass().getSimpleName()).put("message",message.substring(0,Math.min(500,message.length()))));error=error.getCause();}
                                if(activity.playbackControls!=null)diagnostic.put("declared_mime",MediaOptions.mime(activity.playbackControls.resolved.media));
                            }
                            return errors;
                        });diagnostic.put("error_chain",chain);break;
                    }
                    JSONObject decoder=state.optJSONObject("decoder");if(decoder!=null&&decoder.optInt("video_rendered")>50){diagnostic.put("decoded_frames_observed",true);break;}
                    android.os.SystemClock.sleep(500);
                }
                ui(()->{activity.leavePlayback();return null;});android.os.SystemClock.sleep(600);
            }
        }
        report.put("route_checks",rows).put("actual_response_body_or_url_exported",false);check(rows.length()>0,"bounded_jiangsu_manifest_diagnostic_completed");
        } finally {
            boolean restored=ui(()->{
                activity.releasePlayer();android.content.SharedPreferences.Editor edit=activity.prefs.edit();
                for(String key:new String[]{Prefs.LIVE_LAST_SOURCE_URL,Prefs.LIVE_STREAM_METRICS}){Object value=initial.get(key);if(value==null)edit.remove(key);else edit.putString(key,(String)value);}
                return edit.commit();
            });report.put("temporary_live_state_restored",restored);
        }
    }
}
