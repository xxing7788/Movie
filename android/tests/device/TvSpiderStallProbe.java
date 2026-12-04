package com.pilipala.marcomovie;

import android.os.SystemClock;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.DecoderCounters;
import java.lang.reflect.Field;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.*;
import org.json.*;

/** Exact user-title repro, not a substitute movie. No synthetic data or saved parameter changes. */
public final class TvSpiderStallProbe extends TvGoldDanmuContinuityProbe {
    String requested(){return args.getString("target_title","蜘蛛侠崭新之日");}
    static String normalized(String text){return text==null?"":text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}：，。·！、（）【】《》－—]","");}
    boolean titleMatches(String title){return normalized(title).contains(normalized(requested()));}
    Cms.Site siteFor(WatchHistory.Entry entry)throws Exception{
        for(Cms.Site site:ui(()->new ArrayList<>(activity.config.sites)))if(site.key.equals(entry.site))return site;return null;
    }
    WatchHistory.Entry matchingHistory()throws Exception{
        check(!normalized(requested()).isEmpty(),"exact_user_movie_title_is_required");
        WatchHistory.Entry selected=null;JSONArray matches=new JSONArray();
        for(WatchHistory.Entry entry:records)if(titleMatches(entry.title)){
            Cms.Site site=siteFor(entry);matches.put(new JSONObject().put("title",entry.title).put("year",entry.year)
                    .put("source",site==null?"not_configured":site.name).put("line",safe(entry.line)).put("position_ms",entry.position).put("updated_ms",entry.updated));
            if(site!=null&&(selected==null||entry.updated>selected.updated))selected=entry;
        }
        report.put("requested_title",requested()).put("matching_history",matches);return selected;
    }
    @Override Target target(boolean ignored)throws Exception{
        WatchHistory.Entry recent=matchingHistory();Cms.Site site=recent==null?selectedSite(true):siteFor(recent);
        SourceEngine engine=source(()->activity.engine(site));String id=recent==null?null:recent.id;
        if(id==null||id.isEmpty()){
            Cms.Listing search=Cms.listing(source(()->engine.search(requested(),1)));Map<String,Cms.Video> candidates=new LinkedHashMap<>();
            for(Cms.Video video:search.videos)if(titleMatches(video.title))candidates.put(video.id,video);
            JSONArray titles=new JSONArray();for(Cms.Video candidate:candidates.values())titles.put(candidate.title);report.put("matching_search_titles",titles);
            check(candidates.size()==1,"requested_spider_title_must_resolve_uniquely_no_substitute_movie");id=candidates.keySet().iterator().next();
        }
        final String identity=id;Cms.Listing detail=Cms.listing(source(()->engine.detail(identity)));check(!detail.videos.isEmpty(),"exact_spider_detail_loaded");
        Target value=new Target();value.site=site;value.video=detail.videos.get(0);check(titleMatches(value.video.title),"actual_detail_title_matches_user_spider_movie");
        for(Cms.Line line:value.video.lines)if(!line.episodes.isEmpty()&&(value.line==null||recent!=null&&line.name.equals(recent.line)))value.line=line;
        check(value.line!=null,"exact_spider_has_episode_on_requested_or_recent_line");
        int index=recent==null?0:Math.max(0,Math.min(recent.index,value.line.episodes.size()-1));value.episode=value.line.episodes.get(index);
        value.resume=recent==null?0:Math.max(0,recent.position-20000);
        String explicit=args.getString("resume_ms","");if(!explicit.isEmpty())value.resume=Math.max(0,Integer.parseInt(explicit));
        report.put("tested_source",site.name).put("tested_video",value.video.title).put("tested_year",value.video.year)
                .put("tested_line",safe(value.line.name)).put("episode_index",index).put("resume_ms",value.resume)
                .put("uses_same_source_and_line_as_latest_matching_history",recent!=null&&value.line.name.equals(recent.line));
        return value;
    }
    static final class Segment {String local,remote;Map<String,String> headers;long startUs,durationUs;}
    byte[] small(String address,Map<String,String> headers)throws Exception{
        HttpURLConnection connection=(HttpURLConnection)new URL(address).openConnection(Proxy.NO_PROXY);connection.setConnectTimeout(8000);connection.setReadTimeout(15000);
        for(Map.Entry<String,String> entry:headers.entrySet())connection.setRequestProperty(entry.getKey(),entry.getValue());
        try(InputStream in=connection.getInputStream()){ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int count;while((count=in.read(b))!=-1){if(out.size()+count>8*1024*1024)throw new IOException("bounded_manifest_limit");out.write(b,0,count);}return out.toByteArray();}
        finally{connection.disconnect();}
    }
    List<Segment> transportSegments(Target value)throws Exception{
        SourceEngine engine=source(()->activity.engine(value.site));
        Cms.Episode media=MediaOptions.episode(value.site,value.episode,new JSONObject(source(()->engine.player(value.line.name,value.episode.url))));
        check(HlsStreamProxy.looksLikeHls(media.url,MediaOptions.mime(media.media)),"same_spider_transport_is_hls");
        String address=ui(()->{SourceController.ensureProxy(activity,activity.config);return HlsStreamProxy.register(media.url,media.headers,activity.prefs.getBoolean(Prefs.HLS_AD_STRIP,false));});
        androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist playlist=null;
        for(int depth=0;depth<3;depth++){
            final String current=address;byte[] bytes=source(()->small(current,Collections.emptyMap()));
            Object parsed=new androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(android.net.Uri.parse(address),new ByteArrayInputStream(bytes));
            if(parsed instanceof androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist){playlist=(androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist)parsed;break;}
            androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist multi=(androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist)parsed;
            check(!multi.variants.isEmpty(),"spider_master_has_variant");address=multi.variants.get(0).url.toString();
            for(androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Variant variant:multi.variants)if(variant.format.height==1080){address=variant.url.toString();break;}
        }
        check(playlist!=null,"same_spider_media_playlist_loaded");
        Field sessions=HlsStreamProxy.class.getDeclaredField("SESSIONS");sessions.setAccessible(true);Map<?,?> registry=(Map<?,?>)sessions.get(null);
        List<Segment> result=new ArrayList<>();
        for(androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist.Segment entry:playlist.segments){
            if(entry.relativeStartTimeUs<49000000L)continue;if(result.size()>=3)break;
            Segment segment=new Segment();segment.local=entry.url;segment.startUs=entry.relativeStartTimeUs;segment.durationUs=entry.durationUs;
            Map<String,String> query=new HashMap<>();for(String pair:new URI(segment.local).getRawQuery().split("&")){String[] part=pair.split("=",2);if(part.length==2)query.put(URLDecoder.decode(part[0],"UTF-8"),URLDecoder.decode(part[1],"UTF-8"));}
            HlsStreamProxy.Session session=(HlsStreamProxy.Session)registry.get(query.get("sid"));check(session!=null,"transport_target_belongs_to_active_hls_session");
            segment.remote=session.resolveId(Integer.parseInt(query.get("t")));segment.headers=PlaybackRequestHeaders.forAddress(segment.remote,session.headers);result.add(segment);
        }
        check(result.size()==3,"three_exact_spider_segments_selected_without_exporting_urls");return result;
    }
    JSONObject transfer(Segment segment,boolean local)throws Exception{
        long start=SystemClock.elapsedRealtime(),first=-1,total=0;HttpURLConnection connection=(HttpURLConnection)new URL(local?segment.local:segment.remote).openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(8000);connection.setReadTimeout(15000);
        if(!local)for(Map.Entry<String,String> header:segment.headers.entrySet())if(!"Host".equalsIgnoreCase(header.getKey()))connection.setRequestProperty(header.getKey(),header.getValue());
        try{
            int code=connection.getResponseCode();if(code!=200&&code!=206)throw new IOException("transport_http_"+code);
            try(InputStream in=connection.getInputStream()){byte[] bytes=new byte[32768];int n;while((n=in.read(bytes))!=-1){if(n==0)continue;if(first<0)first=SystemClock.elapsedRealtime();total+=n;if(total>8*1024*1024)throw new IOException("bounded_segment_limit");}}
            long elapsed=SystemClock.elapsedRealtime()-start;
            return new JSONObject().put("start_us",segment.startUs).put("media_duration_us",segment.durationUs).put("bytes",total).put("wall_ms",elapsed).put("first_byte_ms",first-start).put("kib_per_second",total*1000.0/Math.max(1,elapsed)/1024).put("http",code);
        }finally{connection.disconnect();}
    }
    JSONObject media3Transfer(Segment segment,boolean local)throws Exception{
        androidx.media3.datasource.DataSource data=new MoviePlayer.ChunkedProxyDataSource(
            new androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(MoviePlayer.mediaHttpClient())
                .setDefaultRequestProperties(local?Collections.emptyMap():segment.headers).createDataSource());
        long start=SystemClock.elapsedRealtime(),total=0,first=-1;
        try{
            data.open(new androidx.media3.datasource.DataSpec.Builder().setUri(local?segment.local:segment.remote).build());
            byte[] bytes=new byte[9400];int n;while((n=data.read(bytes,0,bytes.length))!=-1){if(n==0)continue;
                if(first<0)first=SystemClock.elapsedRealtime();total+=n;if(total>8*1024*1024)throw new IOException("bounded_segment_limit");}
            long elapsed=SystemClock.elapsedRealtime()-start;
            return new JSONObject().put("start_us",segment.startUs).put("bytes",total).put("wall_ms",elapsed).put("first_byte_ms",first-start);
        }finally{data.close();}
    }
    void clientTransport()throws Exception{
        Target value=target(true);List<Segment> segments=transportSegments(value);JSONObject groups=new JSONObject();report.put("client_transport_groups",groups);
        for(boolean local:new boolean[]{false,true}){
            long start=SystemClock.elapsedRealtime();JSONArray rows=new JSONArray();for(Segment segment:segments)rows.put(source(()->media3Transfer(segment,local)));
            groups.put(local?"media3_app_proxy":"media3_direct",new JSONObject().put("wall_ms",SystemClock.elapsedRealtime()-start).put("segments",rows));
            check(true,local?"actual_media3_proxy_reader_finished":"actual_media3_direct_reader_finished");
        }
        report.put("real_provider_urls_or_credentials_exported",false).put("playback_started_for_transport_test",false);
    }
    void transport()throws Exception{
        Target value=target(true);List<Segment> segments=transportSegments(value);JSONObject groups=new JSONObject();report.put("transport_groups",groups);
        for(boolean local:new boolean[]{false,true}){
            long start=SystemClock.elapsedRealtime();JSONArray rows=new JSONArray();for(Segment segment:segments)rows.put(source(()->transfer(segment,local)));
            groups.put(local?"sequential_app_proxy":"sequential_direct",new JSONObject().put("wall_ms",SystemClock.elapsedRealtime()-start).put("segments",rows));
            check(true,local?"same_spider_sequential_proxy_measurement_finished":"same_spider_sequential_direct_measurement_finished");
        }
        ExecutorService pool=Executors.newFixedThreadPool(3);try{
            long start=SystemClock.elapsedRealtime();List<Future<JSONObject>> futures=new ArrayList<>();for(Segment segment:segments)futures.add(pool.submit(()->transfer(segment,false)));
            JSONArray rows=new JSONArray();for(Future<JSONObject> future:futures)rows.put(future.get(30,TimeUnit.SECONDS));
            groups.put("parallel_direct_three",new JSONObject().put("wall_ms",SystemClock.elapsedRealtime()-start).put("segments",rows));
            check(true,"bounded_three_connection_spider_transport_measurement_finished");
        }finally{pool.shutdownNow();}
        report.put("real_provider_urls_or_credentials_exported",false).put("transport_max_parallel_connections",3).put("playback_started_for_transport_test",false);
    }
    JSONObject prefetchState()throws Exception{
        return ui(()->{
            JSONObject result=new JSONObject().put("enabled",false);
            if(activity.player==null)return result;
            Field address=MoviePlayer.class.getDeclaredField("uri");address.setAccessible(true);android.net.Uri uri=(android.net.Uri)address.get(activity.player);
            if(uri==null||!HlsStreamProxy.isListenerHlsRoute(uri.toString()))return result;
            Field registry=HlsStreamProxy.class.getDeclaredField("SESSIONS");registry.setAccessible(true);Object session=((Map<?,?>)registry.get(null)).get(uri.getQueryParameter("sid"));
            if(session==null)return result;
            try{
                Field f=session.getClass().getDeclaredField("prefetch");f.setAccessible(true);Object prefetch=f.get(session);if(prefetch==null)return result;
                result.put("enabled",true);
                for(String key:new String[]{"started","hits","misses"}){Field stat=prefetch.getClass().getDeclaredField(key);stat.setAccessible(true);result.put(key,stat.getInt(prefetch));}
            }catch(NoSuchFieldException oldBaseline){result.put("available_in_installed_build",false);}
            return result;
        });
    }
    void runSpider()throws Exception{
        Target target=target(true);open(target);observeLoads();final MoviePlayer owner=ui(()->activity.player);
        Field field=MoviePlayer.class.getDeclaredField("exo");field.setAccessible(true);final ExoPlayer exo=ui(()->(ExoPlayer)field.get(owner));
        report.put("startup_runtime",playerState());
        ui(()->{
            Field addressField=MoviePlayer.class.getDeclaredField("uri");addressField.setAccessible(true);android.net.Uri uri=(android.net.Uri)addressField.get(owner);
            if(uri!=null&&HlsStreamProxy.isListenerHlsRoute(uri.toString())){
                Field sf=HlsStreamProxy.class.getDeclaredField("SESSIONS");sf.setAccessible(true);HlsStreamProxy.Session session=(HlsStreamProxy.Session)((Map<?,?>)sf.get(null)).get(uri.getQueryParameter("sid"));
                if(session!=null){Set<String> origins=new TreeSet<>();for(String remote:session.idToUrl.values()){
                    URI parsed=new URI(remote);String origin=parsed.getScheme()+"://"+parsed.getHost()+":"+parsed.getPort();
                    byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest(origin.getBytes("UTF-8"));StringBuilder hex=new StringBuilder();for(byte b:hash)hex.append(String.format("%02x",b&255));origins.add(hex.toString());}
                    report.put("media_origin_sha256",new JSONArray(origins));}
            }return null;
        });
        ui(()->{
            android.app.ActivityManager manager=(android.app.ActivityManager)activity.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            Runtime runtime=Runtime.getRuntime();report.put("device_memory_class_mb",manager.getMemoryClass()).put("low_ram_device",manager.isLowRamDevice())
                    .put("max_java_heap_bytes",runtime.maxMemory()).put("java_heap_used_at_start",runtime.totalMemory()-runtime.freeMemory())
                    .put("saved_buffer_seconds",activity.prefs.getInt(Prefs.BUFFER_SECONDS,30));
            androidx.media3.common.Format video=exo.getVideoFormat(),audio=exo.getAudioFormat();
            if(video!=null)report.put("video_average_bitrate",video.averageBitrate).put("video_peak_bitrate",video.peakBitrate);
            if(audio!=null)report.put("audio_sample_rate",audio.sampleRate).put("audio_average_bitrate",audio.averageBitrate);return null;
        });
        final Map<String,Integer> stackCounts=new TreeMap<>();
        final long cpuStart=android.os.Process.getElapsedCpuTime();
        report.put("playback_speed",ui(()->exo.getPlaybackParameters().speed));
        JSONArray rows=new JSONArray();report.put("sample_fields",new JSONArray(Arrays.asList("elapsed_ms","position_ms","video_rendered","audio_rendered","state","playing","buffered_ms","video_dropped","java_used_bytes","ui_roundtrip_ms")));
        report.put("samples",rows);long start=SystemClock.elapsedRealtime(),last=0,flat=0,maxFlat=0;long[] previous=null;int simultaneousStops=0;boolean replaced=false;
        long budget=Math.max(90000,Math.min(900000,Long.parseLong(args.getString("observe_ms","180000"))));
        while(SystemClock.elapsedRealtime()-start<budget){
            long before=SystemClock.elapsedRealtime();long[] value=ui(()->{
                if(activity.player!=owner||owner.getLastError().length()>0)return null;
                DecoderCounters video=exo.getVideoDecoderCounters(),audio=exo.getAudioDecoderCounters();if(video!=null)video.ensureUpdated();if(audio!=null)audio.ensureUpdated();
                Runtime runtime=Runtime.getRuntime();return new long[]{SystemClock.elapsedRealtime(),owner.getCurrentPosition(),video==null?-1:video.renderedOutputBufferCount,
                    audio==null?-1:audio.renderedOutputBufferCount,exo.getPlaybackState(),exo.isPlaying()?1:0,exo.getTotalBufferedDuration(),video==null?-1:video.droppedBufferCount,
                    runtime.totalMemory()-runtime.freeMemory()};
            });long after=SystemClock.elapsedRealtime();
            if(value==null){replaced=true;break;}
            JSONArray row=new JSONArray();row.put(value[0]-start);for(int i=1;i<value.length;i++)row.put(value[i]);row.put(after-before);rows.put(row);
            if(previous!=null){long dt=value[0]-last;boolean stalled=value[1]-previous[1]<Math.max(50,dt/4)&&value[2]-previous[2]<=1&&value[3]-previous[3]<=0;
                if(stalled){long old=flat;flat+=dt;maxFlat=Math.max(maxFlat,flat);if(old<500&&flat>=500)simultaneousStops++;}else flat=0;}
            previous=value;last=value[0];
            if(rows.length()%4==0&&"profile".equals(args.getString("mode"))){
                for(Map.Entry<Thread,StackTraceElement[]> item:Thread.getAllStackTraces().entrySet()){
                    String name=item.getKey().getName();if(!(name.contains("Loader")||name.contains("ExoPlayer")||name.contains("Proxy")||name.contains("proxy")))continue;
                    StringBuilder key=new StringBuilder(name.replaceAll("[0-9]+","#")).append(" ").append(item.getKey().getState());
                    StackTraceElement[] stack=item.getValue();for(int i=0;i<Math.min(8,stack.length);i++)key.append(" | ").append(stack[i].getClassName()).append('.').append(stack[i].getMethodName());
                    String signature=key.toString();if(stackCounts.size()<150||stackCounts.containsKey(signature))stackCounts.put(signature,stackCounts.getOrDefault(signature,0)+1);
                }
            }
            if(rows.length()%60==0)check(true,"exact_spider_sampled_"+((after-start)/1000)+"s");
            SystemClock.sleep(Math.max(1,250-(after-before)));
        }
        report.put("process_cpu_ms",android.os.Process.getElapsedCpuTime()-cpuStart).put("sampled_thread_stack_counts",new JSONObject(stackCounts));
        int exactBuffers=ui(()->{observingContinuity=false;int count=0;for(int i=0;i<transitions.length();i++)if(transitions.getJSONObject(i).optInt("state")==2)count++;return count;});
        int underruns=ui(()->{int count=0;for(int i=0;i<playbackAnomalies.length();i++)if("audio_underrun".equals(playbackAnomalies.getJSONObject(i).optString("kind")))count++;return count;});
        report.put("observation_ms",SystemClock.elapsedRealtime()-start).put("simultaneous_av_stops_at_least_500ms",simultaneousStops)
                .put("max_simultaneous_nonadvancing_ms",maxFlat).put("rebuffer_events",exactBuffers).put("audio_underruns",underruns)
                .put("player_replaced_or_failed",replaced).put("symptom_reproduced",simultaneousStops>0||exactBuffers>0||underruns>0||replaced);
        check(!replaced&&simultaneousStops==0&&exactBuffers==0&&underruns==0,"exact_spider_continuity_without_av_stops_or_audio_underruns");
        report.put("continuous_prefetch",prefetchState());
        if("true".equals(args.getString("seek_reopen"))){
            int seekTo=ui(()->activity.player.getCurrentPosition()+15000);
            ui(()->{activity.playbackControls.recordUserSeek(seekTo);activity.player.seekTo(seekTo);return null;});SystemClock.sleep(6000);
            JSONObject afterSeek=playerState();report.put("after_seek",afterSeek);
            check(afterSeek.optBoolean("is_playing")&&afterSeek.optInt("position_ms")>=seekTo-1000,"same_spider_fifteen_second_seek_advances");
            String priorUri=ui(()->{Field f=MoviePlayer.class.getDeclaredField("uri");f.setAccessible(true);return String.valueOf(f.get(activity.player));});
            ui(()->{activity.leavePlayback();return null;});
            boolean releasedSession=ui(()->{Field f=HlsStreamProxy.class.getDeclaredField("SESSIONS");f.setAccessible(true);return !((Map<?,?>)f.get(null)).containsKey(android.net.Uri.parse(priorUri).getQueryParameter("sid"));});
            report.put("exited_hls_session_released",releasedSession);check(releasedSession,"exit_cancels_and_removes_owned_hls_session");
            target.resume=seekTo;open(target);JSONObject initial=playerState();long startAgain=SystemClock.elapsedRealtime();int buffers=0;
            JSONArray reopened=new JSONArray();
            while(SystemClock.elapsedRealtime()-startAgain<90000){SystemClock.sleep(1000);JSONObject state=playerState();reopened.put(state);
                if(state.optInt("state")==2)buffers++;if(!state.optString("error").isEmpty())throw new AssertionError("same_spider_reopen_playback_error");}
            JSONObject reopenedLast=playerState();report.put("reopen_samples",reopened).put("reopen_observation_ms",SystemClock.elapsedRealtime()-startAgain)
                .put("reopen_sampled_buffer_count",buffers).put("reopen_prefetch",prefetchState());
            check(buffers==0&&reopenedLast.optInt("position_ms")>initial.optInt("position_ms")+85000,"same_spider_reopen_advances_for_ninety_seconds");
        }

    }
    @Override void sourceCase()throws Exception{
        Map<String,Object> settings=danmuPrefs();
        try{
            if("context".equals(args.getString("mode"))){WatchHistory.Entry recent=matchingHistory();report.put("matching_configured_history_found",recent!=null);}
            else if("transport".equals(args.getString("mode")))transport();
            else if("clienttransport".equals(args.getString("mode")))clientTransport();
            else runSpider();
        }finally{report.put("danmu_settings_including_server_and_secret_unchanged",settings.equals(danmuPrefs())).put("hls_prefetch",prefetchState());
            report.put("media_load_events",ui(()->new JSONArray(loads.toString()))).put("playback_state_transitions",ui(()->new JSONArray(transitions.toString())))
                    .put("playback_anomalies",ui(()->new JSONArray(playbackAnomalies.toString())));}
    }
}
